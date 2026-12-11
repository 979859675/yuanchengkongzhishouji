package main

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"sync"
	"time"
)

// The local link is how tsfunnel and the Android app talk over loopback:
// tsfunnel calls the app's RPC server, the app calls tsfunnel's control API.
// A loopback port can be taken by any other app on the phone while its real
// owner is not listening (a restart is enough), so neither side may assume
// that whoever answers on the port is its peer. The link therefore never
// sends the shared secret, and never sends a request to a peer that has not
// first proved it holds it:
//
//	key      = SHA-256("droidpod-local-link-v1\n" + secret), used with AES-256-GCM
//	sealed   = 12-byte nonce || GCM ciphertext and tag
//
//	hello    POST /link/hello with X-Link-Nonce: <random hex>
//	         answer: sealed(aad "v1|hello|<nonce>", the receiver's instance id)
//	request  POST <path> with X-Link-Id, X-Link-Ts (Unix ms) and X-Link-Method
//	         body: sealed(aad "v1|req|<instance>|<id>|<ts>|<method>|<path>", payload)
//	answer   200 with X-Link-Status: <the real status>
//	         body: sealed(aad "v1|resp|<instance>|<id>|<status>", payload)
//
// The instance id is random per process, so a request captured from one run
// of a receiver is useless against the next, and within a run every id is
// accepted once. Anything that fails these checks gets a bare 401.
const (
	linkKeyLabel  = "droidpod-local-link-v1\n"
	linkHelloPath = "/link/hello"
	// linkClockWindow is how far a request's timestamp may be from the
	// receiver's clock. Both ends run on the same phone, so this only has to
	// cover a request that is slow to arrive.
	linkClockWindow = 5 * time.Minute
	// linkMaxSeen caps the remembered request ids. Ids older than the clock
	// window are dropped first; a receiver that is still over the cap refuses
	// new requests rather than forget ids it must not accept twice.
	linkMaxSeen = 1 << 16
	// linkMaxRequest bounds a request: requests are small JSON documents in
	// both directions.
	linkMaxRequest = 1 << 20
	// linkMaxBody bounds an answer: a screenshot is the largest thing that
	// travels, at a few megabytes.
	linkMaxBody = 32 << 20
)

var (
	errLinkNotConfigured = errors.New("local link has no secret")
	errLinkUnverified    = errors.New("the local peer could not prove it holds the link secret")
	errLinkRefused       = errors.New("the local peer refused the request")
	errLinkBadAnswer     = errors.New("the local peer sent an unreadable answer")
)

// linkError says whether a failed call can have reached the peer.
type linkError struct {
	// sent is false when the payload never left: the peer was not reachable,
	// did not prove itself, or refused the request before running it.
	sent bool
	err  error
}

func (e *linkError) Error() string { return e.err.Error() }
func (e *linkError) Unwrap() error { return e.err }

type localLink struct {
	aead     cipher.AEAD // nil without a secret: every call and request is refused
	instance string
	now      func() time.Time

	mu   sync.Mutex
	seen map[string]int64 // request id -> its timestamp (Unix ms)

	peerMu sync.Mutex
	peers  map[string]string // scheme://host -> the instance id it proved
}

func newLocalLink(secret string) *localLink {
	l := &localLink{
		instance: randomHex(16),
		now:      time.Now,
		seen:     map[string]int64{},
		peers:    map[string]string{},
	}
	if secret == "" {
		return l
	}
	key := sha256.Sum256([]byte(linkKeyLabel + secret))
	block, err := aes.NewCipher(key[:])
	if err != nil {
		return l
	}
	if aead, err := cipher.NewGCM(block); err == nil {
		l.aead = aead
	}
	return l
}

func randomHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func (l *localLink) seal(aad string, plaintext []byte) []byte {
	nonce := make([]byte, l.aead.NonceSize())
	_, _ = rand.Read(nonce)
	return l.aead.Seal(nonce, nonce, plaintext, []byte(aad))
}

func (l *localLink) open(aad string, sealed []byte) ([]byte, error) {
	n := l.aead.NonceSize()
	if len(sealed) < n+l.aead.Overhead() {
		return nil, errLinkBadAnswer
	}
	out, err := l.aead.Open(nil, sealed[:n], sealed[n:], []byte(aad))
	if err != nil {
		return nil, errLinkBadAnswer
	}
	if out == nil {
		out = []byte{}
	}
	return out, nil
}

func linkReqAAD(instance, id, ts, method, path string) string {
	return "v1|req|" + instance + "|" + id + "|" + ts + "|" + method + "|" + path
}

func linkRespAAD(instance, id string, status int) string {
	return "v1|resp|" + instance + "|" + id + "|" + strconv.Itoa(status)
}

// ---- receiving ----------------------------------------------------------------

// linkRequest is a request that passed the link's checks.
type linkRequest struct {
	link   *localLink
	id     string
	Method string
	Path   string // path and query, as the sender sealed them
	Body   []byte
}

func isLinkToken(s string) bool {
	if len(s) < 16 || len(s) > 64 {
		return false
	}
	for _, c := range s {
		if !(c >= '0' && c <= '9') && !(c >= 'a' && c <= 'f') {
			return false
		}
	}
	return true
}

// accept answers a hello, or authenticates a sealed request and returns it.
// When it returns nil the response has been written.
func (l *localLink) accept(w http.ResponseWriter, r *http.Request) *linkRequest {
	deny := func() *linkRequest {
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return nil
	}
	if l.aead == nil || r.Method != http.MethodPost {
		return deny()
	}
	if r.URL.Path == linkHelloPath {
		nonce := r.Header.Get("X-Link-Nonce")
		if !isLinkToken(nonce) {
			return deny()
		}
		w.Header().Set("Content-Type", "application/octet-stream")
		_, _ = w.Write(l.seal("v1|hello|"+nonce, []byte(l.instance)))
		return nil
	}

	id, ts, method := r.Header.Get("X-Link-Id"), r.Header.Get("X-Link-Ts"), r.Header.Get("X-Link-Method")
	if !isLinkToken(id) || (method != http.MethodGet && method != http.MethodPost) {
		return deny()
	}
	tsMs, err := strconv.ParseInt(ts, 10, 64)
	if err != nil {
		return deny()
	}
	nowMs := l.now().UnixMilli()
	if d := nowMs - tsMs; d > linkClockWindow.Milliseconds() || d < -linkClockWindow.Milliseconds() {
		return deny()
	}
	sealed, err := io.ReadAll(http.MaxBytesReader(w, r.Body, linkMaxRequest+64))
	if err != nil {
		return deny()
	}
	path := r.URL.RequestURI()
	body, err := l.open(linkReqAAD(l.instance, id, ts, method, path), sealed)
	if err != nil {
		return deny()
	}
	// Only a request that proved the key gets to use up an id.
	if !l.markSeen(id, tsMs, nowMs) {
		return deny()
	}
	return &linkRequest{link: l, id: id, Method: method, Path: path, Body: body}
}

func (l *localLink) markSeen(id string, tsMs, nowMs int64) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	if _, dup := l.seen[id]; dup {
		return false
	}
	if len(l.seen) >= linkMaxSeen/2 {
		// An id whose timestamp has left the window can no longer be replayed:
		// the timestamp is sealed in, and the window check refuses it.
		for k, at := range l.seen {
			if nowMs-at > 2*linkClockWindow.Milliseconds() {
				delete(l.seen, k)
			}
		}
		if len(l.seen) >= linkMaxSeen {
			return false
		}
	}
	l.seen[id] = tsMs
	return true
}

// reply seals an answer to an accepted request.
func (q *linkRequest) reply(w http.ResponseWriter, status int, body []byte) {
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("X-Link-Status", strconv.Itoa(status))
	_, _ = w.Write(q.link.seal(linkRespAAD(q.link.instance, q.id, status), body))
}

// linkRecorder collects what an ordinary handler writes, to be sealed.
type linkRecorder struct {
	header http.Header
	status int
	body   bytes.Buffer
}

func (r *linkRecorder) Header() http.Header { return r.header }
func (r *linkRecorder) WriteHeader(status int) {
	if r.status == 0 {
		r.status = status
	}
}
func (r *linkRecorder) Write(b []byte) (int, error) {
	if r.status == 0 {
		r.status = http.StatusOK
	}
	return r.body.Write(b)
}

// handler serves inner behind the link: inner sees the request the sender
// meant (method, path and body) and its answer is sealed on the way back.
func (l *localLink) handler(inner http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		q := l.accept(w, r)
		if q == nil {
			return
		}
		u, err := url.ParseRequestURI(q.Path)
		if err != nil {
			q.reply(w, http.StatusBadRequest, nil)
			return
		}
		ir := r.Clone(r.Context())
		ir.Method = q.Method
		ir.URL = u
		ir.RequestURI = q.Path
		ir.Body = io.NopCloser(bytes.NewReader(q.Body))
		ir.ContentLength = int64(len(q.Body))
		ir.Header = http.Header{"Content-Type": {"application/json"}}
		rec := &linkRecorder{header: http.Header{}}
		inner.ServeHTTP(rec, ir)
		if rec.status == 0 {
			rec.status = http.StatusOK
		}
		q.reply(w, rec.status, rec.body.Bytes())
	})
}

// ---- sending ------------------------------------------------------------------

// call sends one request to endpoint (a full URL; its path and query are
// what the peer routes on) and returns the peer's status and payload.
func (l *localLink) call(ctx context.Context, hc *http.Client, endpoint, method string, body []byte) (int, []byte, *linkError) {
	if l.aead == nil {
		return 0, nil, &linkError{sent: false, err: errLinkNotConfigured}
	}
	u, err := url.Parse(endpoint)
	if err != nil || u.Host == "" {
		return 0, nil, &linkError{sent: false, err: fmt.Errorf("bad local endpoint %q", endpoint)}
	}
	base := u.Scheme + "://" + u.Host
	path := u.RequestURI()

	for attempt := 0; ; attempt++ {
		l.peerMu.Lock()
		instance := l.peers[base]
		l.peerMu.Unlock()
		fresh := instance == ""
		if fresh {
			var herr error
			if instance, herr = l.hello(ctx, hc, base); herr != nil {
				return 0, nil, &linkError{sent: false, err: herr}
			}
			l.peerMu.Lock()
			l.peers[base] = instance
			l.peerMu.Unlock()
		}

		id := randomHex(16)
		ts := strconv.FormatInt(l.now().UnixMilli(), 10)
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, base+path,
			bytes.NewReader(l.seal(linkReqAAD(instance, id, ts, method, path), body)))
		if err != nil {
			return 0, nil, &linkError{sent: false, err: err}
		}
		req.Header.Set("Content-Type", "application/octet-stream")
		req.Header.Set("X-Link-Id", id)
		req.Header.Set("X-Link-Ts", ts)
		req.Header.Set("X-Link-Method", method)
		resp, err := hc.Do(req)
		if err != nil {
			return 0, nil, &linkError{sent: true, err: err}
		}
		sealed, rerr := io.ReadAll(io.LimitReader(resp.Body, linkMaxBody+1))
		resp.Body.Close()

		if resp.StatusCode == http.StatusUnauthorized {
			// Refused before it ran. The peer may simply have restarted and
			// have a new instance id: prove it again and retry, once.
			l.peerMu.Lock()
			if l.peers[base] == instance {
				delete(l.peers, base)
			}
			l.peerMu.Unlock()
			if !fresh && attempt == 0 {
				continue
			}
			return 0, nil, &linkError{sent: false, err: errLinkRefused}
		}
		if rerr != nil {
			return 0, nil, &linkError{sent: true, err: rerr}
		}
		status, _ := strconv.Atoi(resp.Header.Get("X-Link-Status"))
		if resp.StatusCode != http.StatusOK || status < 100 || len(sealed) > linkMaxBody {
			return 0, nil, &linkError{sent: true, err: errLinkBadAnswer}
		}
		out, oerr := l.open(linkRespAAD(instance, id, status), sealed)
		if oerr != nil {
			return 0, nil, &linkError{sent: true, err: oerr}
		}
		return status, out, nil
	}
}

// hello asks whoever listens at base to prove it holds the link secret and
// returns the instance id it answers with. Nothing of ours is sent.
func (l *localLink) hello(ctx context.Context, hc *http.Client, base string) (string, error) {
	nonce := randomHex(16)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, base+linkHelloPath, nil)
	if err != nil {
		return "", err
	}
	req.Header.Set("X-Link-Nonce", nonce)
	resp, err := hc.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	sealed, err := io.ReadAll(io.LimitReader(resp.Body, 4096))
	if err != nil {
		return "", err
	}
	if resp.StatusCode != http.StatusOK {
		return "", errLinkUnverified
	}
	instance, err := l.open("v1|hello|"+nonce, sealed)
	if err != nil || !isLinkToken(string(instance)) {
		return "", errLinkUnverified
	}
	return string(instance), nil
}
