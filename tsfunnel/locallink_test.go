package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// One message sealed with the secret "test-secret" and a fixed nonce. The
// Android app's tests hold the same values (android-app/test, LinkVector):
// a change to the format has to change both.
const (
	linkVectorAAD    = "v1|req|00112233445566778899aabbccddeeff|ffeeddccbbaa99887766554433221100|1800000000000|POST|/rpc"
	linkVectorPlain  = `{"action":"status","params":{}}`
	linkVectorSealed = "3031323334353637383961627cdfd48c63b63b1574b1c0a15b22ab09b08301c772ca0f2a7c39010f5e05f485657404340e88722b69ecc735844ad2"
)

func TestLocalLinkVector(t *testing.T) {
	sealed, _ := hex.DecodeString(linkVectorSealed)
	out, err := newLocalLink("test-secret").open(linkVectorAAD, sealed)
	if err != nil || string(out) != linkVectorPlain {
		t.Fatalf("the shared vector opened as %q, %v", out, err)
	}
	if _, err := newLocalLink("test-secret").open(linkVectorAAD+"x", sealed); err == nil {
		t.Error("the vector opened under another aad")
	}
	if _, err := newLocalLink("other-secret").open(linkVectorAAD, sealed); err == nil {
		t.Error("the vector opened under another secret")
	}
}

// TestLocalLinkJavaInterop runs this implementation against the Android
// app's (LocalLink.java) in both directions. It needs the compiled Java test
// classes, so android-app/test.sh runs it; plain "go test" skips it.
func TestLocalLinkJavaInterop(t *testing.T) {
	cp := os.Getenv("DROIDPOD_LINK_JAVA_CP")
	if cp == "" {
		t.Skip("DROIDPOD_LINK_JAVA_CP is not set; run android-app/test.sh")
	}
	const peer = "me.hyunseob.droidpod.LocalLinkPeer"

	t.Run("Go calls Java", func(t *testing.T) {
		cmd := exec.Command("java", "-cp", cp, peer, "serve")
		cmd.Env = append(os.Environ(), "LINK_SECRET=interop-secret")
		stdout, err := cmd.StdoutPipe()
		if err != nil {
			t.Fatal(err)
		}
		if err := cmd.Start(); err != nil {
			t.Fatal(err)
		}
		defer func() { _ = cmd.Process.Kill(); _ = cmd.Wait() }()
		port := ""
		sc := bufio.NewScanner(stdout)
		for sc.Scan() {
			if v, ok := strings.CutPrefix(sc.Text(), "PORT="); ok {
				port = v
				break
			}
		}
		if port == "" {
			t.Fatal("the Java peer did not report a port")
		}
		base := "http://127.0.0.1:" + port
		hc := &http.Client{Timeout: 5 * time.Second}

		sender := newLocalLink("interop-secret")
		for i := 0; i < 2; i++ { // the second call reuses the proved instance
			status, out, lerr := sender.call(context.Background(), hc, base+"/rpc", http.MethodPost, []byte(`{"action":"status"}`))
			if lerr != nil || status != 202 || string(out) != `POST /rpc {"action":"status"}` {
				t.Fatalf("call %d: status %d body %q err %v", i, status, out, lerr)
			}
		}
		_, _, lerr := newLocalLink("another-secret").call(context.Background(), hc, base+"/rpc", http.MethodPost, []byte(`{}`))
		if lerr == nil || lerr.sent || !errors.Is(lerr, errLinkUnverified) {
			t.Errorf("with another secret: %v, want an unverified peer and nothing sent", lerr)
		}
	})

	t.Run("Java calls Go", func(t *testing.T) {
		_, srv, ran := echoLink(t, "interop-secret")
		call := func(secret, method, path, body string) (string, error) {
			cmd := exec.Command("java", "-cp", cp, peer, "call", srv.URL, method, path, body)
			cmd.Env = append(os.Environ(), "LINK_SECRET="+secret)
			out, err := cmd.Output()
			lines := strings.Split(strings.TrimSpace(string(out)), "\n")
			return lines[len(lines)-1], err
		}
		if out, err := call("interop-secret", "POST", "/control/pause", `{"paused":true}`); err != nil || out != `202 POST /control/pause {"paused":true}` {
			t.Fatalf("POST: %q %v", out, err)
		}
		if out, err := call("interop-secret", "GET", "/control/status?after=3", ""); err != nil || out != `202 GET /control/status?after=3 ` && out != `202 GET /control/status?after=3` {
			t.Fatalf("GET: %q %v", out, err)
		}
		if out, err := call("another-secret", "POST", "/control/pause", `{"paused":true}`); err == nil || !strings.HasPrefix(out, "LINK_ERROR sent=false") {
			t.Errorf("with another secret: %q %v, want a link error and nothing sent", out, err)
		}
		if ran.Load() != 2 {
			t.Errorf("the Go receiver ran %d requests, want 2", ran.Load())
		}
	})
}

// echoLink serves a receiver that answers every accepted request with its
// method, path and body, and counts how many it ran.
func echoLink(t *testing.T, secret string) (*localLink, *httptest.Server, *atomic.Int64) {
	t.Helper()
	recv := newLocalLink(secret)
	var ran atomic.Int64
	srv := httptest.NewServer(recv.handler(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ran.Add(1)
		body, _ := io.ReadAll(r.Body)
		w.WriteHeader(http.StatusAccepted)
		_, _ = w.Write([]byte(r.Method + " " + r.URL.RequestURI() + " " + string(body)))
	})))
	t.Cleanup(srv.Close)
	return recv, srv, &ran
}

func TestLocalLinkRoundTrip(t *testing.T) {
	_, srv, ran := echoLink(t, "secret")
	sender := newLocalLink("secret")

	status, out, lerr := sender.call(context.Background(), http.DefaultClient, srv.URL+"/control/status?after=7", http.MethodGet, nil)
	if lerr != nil || status != http.StatusAccepted || string(out) != "GET /control/status?after=7 " {
		t.Fatalf("GET: status %d body %q err %v", status, out, lerr)
	}
	status, out, lerr = sender.call(context.Background(), http.DefaultClient, srv.URL+"/rpc", http.MethodPost, []byte(`{"action":"x"}`))
	if lerr != nil || status != http.StatusAccepted || string(out) != `POST /rpc {"action":"x"}` {
		t.Fatalf("POST: status %d body %q err %v", status, out, lerr)
	}
	if ran.Load() != 2 {
		t.Errorf("handler ran %d times, want 2", ran.Load())
	}
}

// The secret, the request and the answer are never readable on the wire.
func TestLocalLinkKeepsSecretAndPayloadOffTheWire(t *testing.T) {
	recv := newLocalLink("s3cr3t-value")
	inner := recv.handler(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("answer-plaintext"))
	}))
	var wire bytes.Buffer
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		_ = r.Header.Write(&wire)
		wire.Write(body)
		rec := httptest.NewRecorder()
		r.Body = io.NopCloser(bytes.NewReader(body))
		inner.ServeHTTP(rec, r)
		_ = rec.Header().Write(&wire)
		wire.Write(rec.Body.Bytes())
		for k, v := range rec.Header() {
			w.Header()[k] = v
		}
		w.WriteHeader(rec.Code)
		_, _ = w.Write(rec.Body.Bytes())
	}))
	defer srv.Close()

	_, out, lerr := newLocalLink("s3cr3t-value").call(context.Background(), http.DefaultClient, srv.URL+"/rpc", http.MethodPost, []byte("request-plaintext"))
	if lerr != nil || string(out) != "answer-plaintext" {
		t.Fatalf("call: %q %v", out, lerr)
	}
	for _, leak := range []string{"s3cr3t-value", "request-plaintext", "answer-plaintext"} {
		if bytes.Contains(wire.Bytes(), []byte(leak)) {
			t.Errorf("%q travelled in the clear", leak)
		}
	}
}

// rawLinkPost sends a request built by hand, as a process that watched or
// guessed at the protocol would.
func rawLinkPost(t *testing.T, url string, headers map[string]string, body []byte) int {
	t.Helper()
	req, _ := http.NewRequest(http.MethodPost, url, bytes.NewReader(body))
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	return resp.StatusCode
}

func TestLocalLinkRejectsForgedAndReplayedRequests(t *testing.T) {
	recv, srv, ran := echoLink(t, "secret")
	good := newLocalLink("secret") // seals the way the real peer would
	now := time.Now()
	ms := func(at time.Time) string { return strconv.FormatInt(at.UnixMilli(), 10) }
	headers := func(id, ts, method string) map[string]string {
		return map[string]string{"X-Link-Id": id, "X-Link-Ts": ts, "X-Link-Method": method}
	}
	payload := []byte(`{"paused":true}`)
	id := func() string { return randomHex(16) }

	// A correct request, kept to replay.
	okID, okTs := id(), ms(now)
	okBody := good.seal(linkReqAAD(recv.instance, okID, okTs, "POST", "/control/pause"), payload)
	if status := rawLinkPost(t, srv.URL+"/control/pause", headers(okID, okTs, "POST"), okBody); status != http.StatusOK {
		t.Fatalf("a correct request: status %d", status)
	}
	if ran.Load() != 1 {
		t.Fatalf("handler ran %d times, want 1", ran.Load())
	}

	wrongKey := newLocalLink("not-the-secret")
	otherInstance := randomHex(16)
	stale := ms(now.Add(-linkClockWindow - time.Minute))
	future := ms(now.Add(linkClockWindow + time.Minute))
	forged := []struct {
		name    string
		path    string
		headers map[string]string
		body    []byte
	}{
		{"the same request again", "/control/pause", headers(okID, okTs, "POST"), okBody},
		{"the same body under a new id", "/control/pause", headers(id(), okTs, "POST"), okBody},
		{"the same body on another path", "/control/revoke_all", headers(okID, okTs, "POST"), okBody},
		{"the same body as another method", "/control/pause", headers(okID, okTs, "GET"), okBody},
		{"the same body with a new timestamp", "/control/pause", headers(okID, ms(now.Add(time.Second)), "POST"), okBody},
		{"no seal at all", "/control/pause", headers(id(), ms(now), "POST"), payload},
		{"no headers", "/control/pause", nil, payload},
		{"the old secret header", "/control/pause", map[string]string{"X-Local-Secret": "secret"}, payload},
		{"sealed with another key", "/control/pause", headers(okID+"00", ms(now), "POST"),
			wrongKey.seal(linkReqAAD(recv.instance, okID+"00", ms(now), "POST", "/control/pause"), payload)},
		{"sealed for another instance", "/control/pause", headers(okID+"01", ms(now), "POST"),
			good.seal(linkReqAAD(otherInstance, okID+"01", ms(now), "POST", "/control/pause"), payload)},
		{"a stale timestamp", "/control/pause", headers(okID+"02", stale, "POST"),
			good.seal(linkReqAAD(recv.instance, okID+"02", stale, "POST", "/control/pause"), payload)},
		{"a timestamp from the future", "/control/pause", headers(okID+"03", future, "POST"),
			good.seal(linkReqAAD(recv.instance, okID+"03", future, "POST", "/control/pause"), payload)},
		{"a truncated body", "/control/pause", headers(okID+"04", ms(now), "POST"), okBody[:8]},
	}
	for _, f := range forged {
		if status := rawLinkPost(t, srv.URL+f.path, f.headers, f.body); status != http.StatusUnauthorized {
			t.Errorf("%s: status %d, want 401", f.name, status)
		}
	}
	if ran.Load() != 1 {
		t.Errorf("a forged request reached the handler: it ran %d times, want 1", ran.Load())
	}

	// A request captured from one run of the receiver is useless against the
	// next one, even with the same secret.
	_, restarted, ranAgain := echoLink(t, "secret")
	if status := rawLinkPost(t, restarted.URL+"/control/pause", headers(okID, okTs, "POST"), okBody); status != http.StatusUnauthorized {
		t.Errorf("replay against a restarted receiver: status %d, want 401", status)
	}
	if ranAgain.Load() != 0 {
		t.Error("a replayed request ran on the restarted receiver")
	}
}

// When the receiver restarts, the sender proves the new instance and retries.
// Nothing ran on the first try, so the retry cannot deliver twice.
func TestLocalLinkFollowsARestartedPeer(t *testing.T) {
	var ran atomic.Int64
	inner := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ran.Add(1)
		_, _ = w.Write([]byte("ok"))
	})
	var current atomic.Pointer[http.Handler]
	first := newLocalLink("secret").handler(inner)
	current.Store(&first)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		(*current.Load()).ServeHTTP(w, r)
	}))
	defer srv.Close()

	sender := newLocalLink("secret")
	if _, _, lerr := sender.call(context.Background(), http.DefaultClient, srv.URL+"/rpc", http.MethodPost, nil); lerr != nil {
		t.Fatal(lerr)
	}
	second := newLocalLink("secret").handler(inner) // same port and secret, new process
	current.Store(&second)
	if _, out, lerr := sender.call(context.Background(), http.DefaultClient, srv.URL+"/rpc", http.MethodPost, nil); lerr != nil || string(out) != "ok" {
		t.Fatalf("after the restart: %q %v", out, lerr)
	}
	if ran.Load() != 2 {
		t.Errorf("handler ran %d times, want 2", ran.Load())
	}

	// A peer that came back holding another secret is not followed.
	third := newLocalLink("another").handler(inner)
	current.Store(&third)
	_, _, lerr := sender.call(context.Background(), http.DefaultClient, srv.URL+"/rpc", http.MethodPost, nil)
	if lerr == nil || lerr.sent || !errors.Is(lerr, errLinkUnverified) {
		t.Fatalf("a peer with another secret: %v", lerr)
	}
	if ran.Load() != 2 {
		t.Error("the request ran on a peer that did not prove the secret")
	}
}

// An answer that was not sealed for this very request is not believed.
func TestLocalLinkRejectsForgedAnswers(t *testing.T) {
	recv := newLocalLink("secret")
	var mode atomic.Int64
	var captured atomic.Pointer[[]byte]
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		q := recv.accept(w, r)
		if q == nil {
			return
		}
		switch mode.Load() {
		case 0: // honest, and remembered
			sealed := recv.seal(linkRespAAD(recv.instance, q.id, 200), []byte(`{"ok":true}`))
			captured.Store(&sealed)
			w.Header().Set("X-Link-Status", "200")
			_, _ = w.Write(sealed)
		case 1: // an earlier answer, replayed
			w.Header().Set("X-Link-Status", "200")
			_, _ = w.Write(*captured.Load())
		case 2: // the right answer under another status
			w.Header().Set("X-Link-Status", "500")
			_, _ = w.Write(recv.seal(linkRespAAD(recv.instance, q.id, 200), []byte(`{"ok":true}`)))
		case 3: // plain JSON
			w.Header().Set("X-Link-Status", "200")
			_, _ = w.Write([]byte(`{"ok":true}`))
		}
	}))
	defer srv.Close()

	sender := newLocalLink("secret")
	if _, _, lerr := sender.call(context.Background(), http.DefaultClient, srv.URL+"/rpc", http.MethodPost, nil); lerr != nil {
		t.Fatal(lerr)
	}
	for m := int64(1); m <= 3; m++ {
		mode.Store(m)
		_, _, lerr := sender.call(context.Background(), http.DefaultClient, srv.URL+"/rpc", http.MethodPost, nil)
		if lerr == nil || !lerr.sent || !errors.Is(lerr, errLinkBadAnswer) {
			t.Errorf("mode %d: got %v, want an unreadable answer", m, lerr)
		}
	}
}

func TestLocalLinkWithoutSecretDoesNothing(t *testing.T) {
	_, srv, ran := echoLink(t, "")
	for _, secret := range []string{"", "secret"} {
		_, _, lerr := newLocalLink(secret).call(context.Background(), http.DefaultClient, srv.URL+"/rpc", http.MethodPost, nil)
		if lerr == nil || lerr.sent {
			t.Errorf("secret %q: got %v, want a refusal before sending", secret, lerr)
		}
	}
	if ran.Load() != 0 {
		t.Error("a receiver without a secret ran a request")
	}
}

func TestLocalLinkForgetsOldIdsButNeverLiveOnes(t *testing.T) {
	l := newLocalLink("secret")
	base := time.Now().UnixMilli()
	for i := 0; i < linkMaxSeen/2; i++ {
		if !l.markSeen("old"+strconv.Itoa(i), base, base) {
			t.Fatal("a fresh id was refused")
		}
	}
	if l.markSeen("old0", base, base) {
		t.Error("an id was accepted twice")
	}
	later := base + 3*linkClockWindow.Milliseconds()
	if !l.markSeen("new", later, later) {
		t.Fatal("a fresh id was refused after the old ones aged out")
	}
	if len(l.seen) != 1 {
		t.Errorf("%d ids remembered, want the old ones dropped", len(l.seen))
	}
	// Ids still inside the window are kept; at the cap the link refuses.
	for i := 0; len(l.seen) < linkMaxSeen; i++ {
		l.seen["live"+strconv.Itoa(i)] = later
	}
	if l.markSeen("one-more", later, later) {
		t.Error("the link forgot a live id to make room")
	}
}
