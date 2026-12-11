package main

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"tailscale.com/ipn/ipnstate"
)

// Outbound notification webhooks. The Android app decides what may leave the
// phone (pause, Sensitive App Guard, package filter) and hands each delivery
// to POST /control/webhook; this process only sends it. It sends from here,
// and not from the app, because this is where the tailnet lives: a webhook
// can point at a public URL or at another device of the user's tailnet, and
// only the embedded tsnet node can reach the latter.

const (
	webhookTimeout     = 8 * time.Second
	webhookQueueSize   = 64
	webhookWorkers     = 2
	webhookMaxRequest  = 256 << 10
	webhookMaxErrorLen = 160

	eventNotification = "notification"
	eventTest         = "test"
)

var (
	tailnetV4 = netip.MustParsePrefix("100.64.0.0/10")
	tailnetV6 = netip.MustParsePrefix("fd7a:115c:a1e0::/48")
	// 0.0.0.0/8 is "this host": connecting to it reaches local listeners.
	thisHostV4 = netip.MustParsePrefix("0.0.0.0/8")
)

var (
	errWebhookTarget   = errors.New("loopback and unspecified addresses are not allowed")
	errTailnetNotReady = errors.New("Tailscale is not connected yet")
)

// webhookNotification is the notification half of a delivery, as the app
// sends it and as the receiver gets it.
type webhookNotification struct {
	ID        string `json:"id"`
	Package   string `json:"package"`
	App       string `json:"app"`
	Title     string `json:"title"`
	Room      string `json:"room,omitempty"`
	Text      string `json:"text"`
	Timestamp int64  `json:"timestamp"`
	Replyable bool   `json:"replyable"`
	ReplyKey  string `json:"reply_key,omitempty"`
}

// webhookRequest is the body of POST /control/webhook.
type webhookRequest struct {
	URL          string               `json:"url"`
	Secret       string               `json:"secret"`
	Event        string               `json:"event"`
	Notification *webhookNotification `json:"notification"`
	// Wait delivers before answering and reports the result (the Send Test
	// button). Without it the delivery is queued and the call returns at once.
	Wait bool `json:"wait"`
}

type webhookJob struct {
	url    string
	secret string
	event  string
	body   []byte
}

// webhookResult is what became of one delivery. It never holds the URL, the
// secret or the payload, so it is safe to log and to show in the app.
type webhookResult struct {
	Event  string `json:"event"`
	OK     bool   `json:"ok"`
	Status int    `json:"status"`
	Error  string `json:"error,omitempty"`
	At     int64  `json:"at"`
}

type webhookStatus struct {
	Last    *webhookResult `json:"last,omitempty"`
	Sent    int            `json:"sent"`
	Failed  int            `json:"failed"`
	Dropped int            `json:"dropped"`
}

type webhookSender struct {
	client *http.Client
	queue  chan webhookJob
	start  sync.Once
	now    func() time.Time
	// paused is asked again right before a queued notification leaves, so one
	// that was accepted just before the kill switch does not slip out after it.
	paused func() bool

	// How a public name is resolved and a public address dialed. Tests
	// replace them; the guard in dialContext stays in front of both.
	resolve    func(ctx context.Context, host string) ([]netip.Addr, error)
	directDial func(ctx context.Context, network, addr string) (net.Conn, error)

	mu sync.Mutex
	// Set once the tsnet node is up; nil until then.
	tailnetDial   func(ctx context.Context, network, addr string) (net.Conn, error)
	tailnetLookup func(ctx context.Context, host string) []netip.Addr
	status        webhookStatus
}

func newWebhookSender(paused func() bool) *webhookSender {
	s := &webhookSender{
		queue:  make(chan webhookJob, webhookQueueSize),
		now:    time.Now,
		paused: paused,
		resolve: func(ctx context.Context, host string) ([]netip.Addr, error) {
			return net.DefaultResolver.LookupNetIP(ctx, "ip", host)
		},
		directDial: (&net.Dialer{Timeout: webhookTimeout}).DialContext,
	}
	s.client = &http.Client{
		Timeout: webhookTimeout,
		Transport: &http.Transport{
			// Every connection, whatever the URL said, goes through the guard.
			DialContext:           s.dialContext,
			Proxy:                 nil,
			ForceAttemptHTTP2:     true,
			MaxIdleConns:          4,
			IdleConnTimeout:       30 * time.Second,
			TLSHandshakeTimeout:   webhookTimeout,
			ResponseHeaderTimeout: webhookTimeout,
		},
		// A redirect could point anywhere, including a scheme or host the URL
		// check never saw. The receiver's answer is reported as it is instead.
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	return s
}

// setTailnet wires in the tsnet node once it is up.
func (s *webhookSender) setTailnet(
	dial func(ctx context.Context, network, addr string) (net.Conn, error),
	lookup func(ctx context.Context, host string) []netip.Addr,
) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.tailnetDial = dial
	s.tailnetLookup = lookup
}

func isTailnetIP(ip netip.Addr) bool {
	return tailnetV4.Contains(ip) || tailnetV6.Contains(ip)
}

// blockedWebhookIP reports addresses a webhook may never be sent to: the
// app's RPC server and this process's control API both listen on loopback.
func blockedWebhookIP(ip netip.Addr) bool {
	ip = ip.Unmap()
	return !ip.IsValid() || ip.IsLoopback() || ip.IsUnspecified() || ip.IsMulticast() ||
		thisHostV4.Contains(ip) || ip.Zone() != ""
}

func isLocalhostName(host string) bool {
	return host == "localhost" || strings.HasSuffix(host, ".localhost")
}

func normalizeHost(host string) string {
	return strings.ToLower(strings.TrimSuffix(strings.TrimSpace(host), "."))
}

// validateWebhookURL is the check on the URL as written. Names that only
// turn out to be loopback once resolved are caught at dial time.
func validateWebhookURL(raw string) (*url.URL, error) {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil {
		return nil, errors.New("the webhook URL is not valid")
	}
	if u.Scheme != "http" && u.Scheme != "https" {
		return nil, errors.New("the webhook URL must start with http:// or https://")
	}
	host := normalizeHost(u.Hostname())
	if host == "" {
		return nil, errors.New("the webhook URL has no host")
	}
	if isLocalhostName(host) {
		return nil, errWebhookTarget
	}
	if ip, err := netip.ParseAddr(host); err == nil && blockedWebhookIP(ip) {
		return nil, errWebhookTarget
	}
	return u, nil
}

// resolveTarget turns the host of a connection into the addresses it may be
// dialed at. If any address a name resolves to is blocked, the whole name is.
func (s *webhookSender) resolveTarget(ctx context.Context, host string) ([]netip.Addr, error) {
	host = normalizeHost(host)
	if host == "" || isLocalhostName(host) {
		return nil, errWebhookTarget
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		if blockedWebhookIP(ip) {
			return nil, errWebhookTarget
		}
		return []netip.Addr{ip.Unmap()}, nil
	}

	var addrs []netip.Addr
	// MagicDNS names are answered by the tailnet itself: public DNS does not
	// know the devices of a tailnet, and the phone has no MagicDNS resolver.
	bare := !strings.Contains(host, ".")
	if bare || strings.HasSuffix(host, ".ts.net") {
		s.mu.Lock()
		lookup := s.tailnetLookup
		s.mu.Unlock()
		if lookup != nil {
			addrs = lookup(ctx, host)
		} else if bare {
			return nil, errTailnetNotReady
		}
		if len(addrs) == 0 && bare {
			return nil, errors.New("no device named " + host + " in this tailnet")
		}
	}
	if len(addrs) == 0 {
		var err error
		if addrs, err = s.resolve(ctx, host); err != nil {
			return nil, err
		}
	}
	if len(addrs) == 0 {
		return nil, errors.New("the webhook host did not resolve to any address")
	}
	out := make([]netip.Addr, 0, len(addrs))
	for _, ip := range addrs {
		if blockedWebhookIP(ip) {
			return nil, errWebhookTarget
		}
		out = append(out, ip.Unmap())
	}
	// IPv4 first: many mobile networks have no IPv6 route, and a dead
	// address would eat the whole timeout.
	sort.SliceStable(out, func(i, j int) bool { return out[i].Is4() && !out[j].Is4() })
	return out, nil
}

// dialContext is the transport's only way out. It dials vetted IP addresses,
// never names, so what was checked is what gets connected to.
func (s *webhookSender) dialContext(ctx context.Context, network, addr string) (net.Conn, error) {
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return nil, err
	}
	addrs, err := s.resolveTarget(ctx, host)
	if err != nil {
		return nil, err
	}
	var firstErr error
	for _, ip := range addrs {
		target := net.JoinHostPort(ip.String(), port)
		dial := s.directDial
		if isTailnetIP(ip) {
			s.mu.Lock()
			dial = s.tailnetDial
			s.mu.Unlock()
			if dial == nil {
				return nil, errTailnetNotReady
			}
		}
		conn, err := dial(ctx, "tcp", target)
		if err == nil {
			return conn, nil
		}
		if firstErr == nil {
			firstErr = err
		}
	}
	return nil, firstErr
}

// tailnetPeerAddrs finds host among the devices of the tailnet, by full
// MagicDNS name or, for a bare name, by its first label.
func tailnetPeerAddrs(st *ipnstate.Status, host string) []netip.Addr {
	if st == nil {
		return nil
	}
	host = normalizeHost(host)
	bare := !strings.Contains(host, ".")
	for _, p := range st.Peer {
		if p == nil {
			continue
		}
		name := normalizeHost(p.DNSName)
		if name == "" {
			continue
		}
		if bare {
			name, _, _ = strings.Cut(name, ".")
		}
		if name == host {
			return p.TailscaleIPs
		}
	}
	return nil
}

func signWebhook(secret string, body []byte) string {
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write(body)
	return "sha256=" + hex.EncodeToString(mac.Sum(nil))
}

// webhookBody builds the JSON a receiver gets. The event name comes first so
// the payload reads the same way in every log.
func webhookBody(req webhookRequest, now time.Time) ([]byte, error) {
	switch req.Event {
	case eventTest:
		return json.Marshal(struct {
			Event     string `json:"event"`
			Service   string `json:"service"`
			Timestamp int64  `json:"timestamp"`
		}{eventTest, "droidpod", now.Unix()})
	case eventNotification:
		if req.Notification == nil {
			return nil, errors.New("notification is required for a notification event")
		}
		return json.Marshal(struct {
			Event string `json:"event"`
			webhookNotification
		}{eventNotification, *req.Notification})
	}
	return nil, errors.New("event must be \"notification\" or \"test\"")
}

// webhookErrText describes a failed delivery without the URL: a webhook URL
// often carries a token in its path or query, and this text is logged.
func webhookErrText(err error) string {
	var ue *url.Error
	if errors.As(err, &ue) {
		if ue.Timeout() {
			return "timed out after " + webhookTimeout.String()
		}
		err = ue.Err
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return "timed out after " + webhookTimeout.String()
	}
	return clipText(err.Error(), webhookMaxErrorLen)
}

// clipText cuts s to at most max bytes without splitting a character, and
// marks the cut.
func clipText(s string, max int) string {
	if len(s) <= max {
		return s
	}
	cut := max
	for cut > 0 && !utf8.RuneStart(s[cut]) {
		cut--
	}
	return s[:cut] + "…"
}

// deliver sends one job and records the result. It never returns an error:
// a webhook that cannot be reached must not disturb anything else.
func (s *webhookSender) deliver(ctx context.Context, job webhookJob) webhookResult {
	res := webhookResult{Event: job.event, At: s.now().Unix()}
	host := ""
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, job.url, bytes.NewReader(job.body))
	if err == nil {
		host = req.URL.Hostname()
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("User-Agent", "DroidPod/"+serverVersion)
		req.Header.Set("X-DroidPod-Event", job.event)
		if job.secret != "" {
			req.Header.Set("X-DroidPod-Signature", signWebhook(job.secret, job.body))
		}
		var resp *http.Response
		if resp, err = s.client.Do(req); err == nil {
			_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10))
			_ = resp.Body.Close()
			res.Status = resp.StatusCode
			res.OK = resp.StatusCode >= 200 && resp.StatusCode < 300
			if !res.OK {
				res.Error = strings.TrimSpace("HTTP " + strconv.Itoa(resp.StatusCode) + " " + http.StatusText(resp.StatusCode))
			}
		}
	}
	if err != nil {
		res.Error = webhookErrText(err)
	}

	s.mu.Lock()
	s.status.Last = &res
	if res.OK {
		s.status.Sent++
	} else {
		s.status.Failed++
	}
	s.mu.Unlock()
	// Host and outcome only: no path, no secret, no notification content.
	if res.OK {
		log.Printf("[Webhook] %s -> %s: %d", job.event, host, res.Status)
	} else {
		log.Printf("[Webhook] %s -> %s failed: status=%d %s", job.event, host, res.Status, res.Error)
	}
	return res
}

func (s *webhookSender) worker() {
	for job := range s.queue {
		if job.event == eventNotification && s.paused != nil && s.paused() {
			s.countDropped()
			continue
		}
		ctx, cancel := context.WithTimeout(context.Background(), webhookTimeout)
		s.deliver(ctx, job)
		cancel()
	}
}

func (s *webhookSender) countDropped() {
	s.mu.Lock()
	s.status.Dropped++
	s.mu.Unlock()
}

// enqueue hands a job to the workers, or reports false when the queue is
// full: a burst of notifications is dropped rather than buffered without end.
func (s *webhookSender) enqueue(job webhookJob) bool {
	s.start.Do(func() {
		for i := 0; i < webhookWorkers; i++ {
			go s.worker()
		}
	})
	select {
	case s.queue <- job:
		return true
	default:
		s.countDropped()
		return false
	}
}

func (s *webhookSender) snapshot() webhookStatus {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.status
	if st.Last != nil {
		last := *st.Last
		st.Last = &last
	}
	return st
}

// handleControlWebhook is POST /control/webhook. Like the rest of the control
// API it is only reachable on loopback with the per-launch secret.
func (a *App) handleControlWebhook(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
		return
	}
	var req webhookRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, webhookMaxRequest)).Decode(&req); err != nil {
		writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "the request is not valid JSON"})
		return
	}
	u, err := validateWebhookURL(req.URL)
	if err != nil {
		writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": err.Error()})
		return
	}
	body, err := webhookBody(req, a.webhooks.now())
	if err != nil {
		writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": err.Error()})
		return
	}
	// The kill switch stops phone content from leaving. A test carries none
	// and is started by the person holding the phone, so it still goes out.
	if req.Event == eventNotification && a.isPaused() {
		a.webhooks.countDropped()
		writeControlJSON(w, http.StatusConflict, map[string]any{"ok": false, "error": "paused"})
		return
	}
	job := webhookJob{url: u.String(), secret: req.Secret, event: req.Event, body: body}

	if req.Wait {
		ctx, cancel := context.WithTimeout(r.Context(), webhookTimeout)
		defer cancel()
		res := a.webhooks.deliver(ctx, job)
		writeControlJSON(w, http.StatusOK, map[string]any{
			"ok": res.OK, "delivered": res.OK, "status": res.Status, "error": res.Error,
		})
		return
	}
	if !a.webhooks.enqueue(job) {
		writeControlJSON(w, http.StatusTooManyRequests, map[string]any{"ok": false, "error": "queue_full"})
		return
	}
	writeControlJSON(w, http.StatusAccepted, map[string]any{"ok": true, "queued": true})
}
