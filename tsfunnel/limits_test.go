package main

import (
	"bufio"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestOversizedBodiesAreRefused(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	access, _ := issueToken(t, srv, clientID)

	post := func(path, contentType, token string, size int) int {
		t.Helper()
		req, _ := http.NewRequest("POST", srv.URL+path, io.LimitReader(zeroes{}, int64(size)))
		req.ContentLength = int64(size)
		req.Header.Set("Content-Type", contentType)
		if token != "" {
			req.Header.Set("Authorization", "Bearer "+token)
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("%s: %v", path, err)
		}
		defer resp.Body.Close()
		_, _ = io.Copy(io.Discard, resp.Body)
		return resp.StatusCode
	}

	if got := post("/oauth/token", "application/x-www-form-urlencoded", "", maxTokenBody+1); got != http.StatusRequestEntityTooLarge {
		t.Errorf("/oauth/token with an oversized body: status %d, want 413", got)
	}
	if got := post("/oauth/authorize", "application/x-www-form-urlencoded", "", maxAuthorizeBody+1); got != http.StatusRequestEntityTooLarge {
		t.Errorf("/oauth/authorize with an oversized body: status %d, want 413", got)
	}
	if got := post("/mcp", "application/json", access, maxMCPBody+1); got != http.StatusRequestEntityTooLarge {
		t.Errorf("/mcp with an oversized body: status %d, want 413", got)
	}
	// The size is not looked at before the token is.
	if got := post("/mcp", "application/json", "", maxMCPBody+1); got != http.StatusUnauthorized {
		t.Errorf("/mcp with an oversized body and no token: status %d, want 401", got)
	}
	// A request at the limit is read in full and fails on its content instead.
	if got := post("/mcp", "application/json", access, maxMCPBody); got != http.StatusBadRequest {
		t.Errorf("/mcp with a body at the limit: status %d, want 400 (not JSON)", got)
	}
	if status, _ := postMCP(t, srv, access); status != http.StatusOK {
		t.Errorf("an ordinary request after the refusals: status %d", status)
	}
}

type zeroes struct{}

func (zeroes) Read(p []byte) (int, error) {
	for i := range p {
		p[i] = '0'
	}
	return len(p), nil
}

// A body that trickles in is cut off, and the deadline that does it is gone
// again once a body has arrived: a tool call may take longer than a body may.
func TestSlowBodyIsCutOffButSlowToolCallIsNot(t *testing.T) {
	const bodyTimeout = 150 * time.Millisecond
	app := newBridgeApp(t, func(req bridgeRequest) any {
		time.Sleep(4 * bodyTimeout)
		return map[string]any{"ok": true}
	})
	app.bodyTimeout = bodyTimeout
	app.pairingCode = func() (string, error) { return testCode, nil }
	srv := httptest.NewUnstartedServer(app)
	srv.Config = newPublicServer(app)
	srv.Start()
	t.Cleanup(srv.Close)
	clientID := registerClient(t, srv, testRedirect)
	access, _ := issueToken(t, srv, clientID)

	// Slow body: the headers promise 100 bytes, one arrives.
	conn, err := net.Dial("tcp", strings.TrimPrefix(srv.URL, "http://"))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	fmt.Fprintf(conn, "POST /mcp HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer %s\r\nContent-Type: application/json\r\nContent-Length: 100\r\n\r\n{", access)
	_ = conn.SetReadDeadline(time.Now().Add(10 * time.Second))
	start := time.Now()
	resp, err := http.ReadResponse(bufio.NewReader(conn), nil)
	if err != nil {
		t.Fatalf("no answer to a stalled body: %v", err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusRequestTimeout {
		t.Errorf("stalled body: status %d, want 408", resp.StatusCode)
	}
	if waited := time.Since(start); waited > 5*time.Second {
		t.Errorf("stalled body was held for %s", waited)
	}

	// Slow tool call: the body arrives at once, the phone takes its time.
	req, _ := http.NewRequest("POST", srv.URL+"/mcp", strings.NewReader(
		`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"phone_status","arguments":{}}}`))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+access)
	slow, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("slow tool call: %v", err)
	}
	body, _ := io.ReadAll(slow.Body)
	slow.Body.Close()
	if slow.StatusCode != http.StatusOK || strings.Contains(string(body), `"isError":true`) {
		t.Errorf("slow tool call: status %d body %s", slow.StatusCode, body)
	}
}

func TestPublicServerHasNoStreamKillingTimeouts(t *testing.T) {
	s := newPublicServer(http.NotFoundHandler())
	if s.ReadTimeout != 0 || s.WriteTimeout != 0 {
		t.Errorf("ReadTimeout=%s WriteTimeout=%s: either one ends the GET /mcp stream and long tool calls", s.ReadTimeout, s.WriteTimeout)
	}
	if s.ReadHeaderTimeout <= 0 || s.IdleTimeout <= 0 || s.MaxHeaderBytes <= 0 {
		t.Errorf("header timeout %s, idle timeout %s, header limit %d: all three must be set", s.ReadHeaderTimeout, s.IdleTimeout, s.MaxHeaderBytes)
	}
}

// The event stream outlives every limit of the public server.
func TestEventStreamStaysOpenPastTheBodyTimeout(t *testing.T) {
	app, _, _ := newTestApp(t)
	app.bodyTimeout = 50 * time.Millisecond
	srv := httptest.NewUnstartedServer(app)
	srv.Config = newPublicServer(app)
	srv.Config.ReadHeaderTimeout = 100 * time.Millisecond
	srv.Start()
	t.Cleanup(srv.Close)
	clientID := registerClient(t, srv, testRedirect)
	access, _ := issueToken(t, srv, clientID)

	req, _ := http.NewRequest("GET", srv.URL+"/mcp", nil)
	req.Header.Set("Authorization", "Bearer "+access)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	first := make([]byte, 32)
	if n, err := resp.Body.Read(first); err != nil || !strings.HasPrefix(string(first[:n]), ": connected") {
		t.Fatalf("stream did not open: %q %v", first[:n], err)
	}
	closed := make(chan error, 1)
	go func() {
		_, err := resp.Body.Read(make([]byte, 32))
		closed <- err
	}()
	select {
	case err := <-closed:
		t.Fatalf("the stream ended after the timeouts passed: %v", err)
	case <-time.After(500 * time.Millisecond):
	}
}

func TestLimitListenerCapsOpenConnections(t *testing.T) {
	inner, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ln := limitListener(inner, 2)
	accepted := make(chan net.Conn, 8)
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				close(accepted)
				return
			}
			accepted <- c
		}
	}()
	dial := func() net.Conn {
		t.Helper()
		c, err := net.Dial("tcp", inner.Addr().String())
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { c.Close() })
		return c
	}
	next := func(wait time.Duration) net.Conn {
		select {
		case c := <-accepted:
			return c
		case <-time.After(wait):
			return nil
		}
	}

	dial()
	dial()
	dial()
	first, second := next(2*time.Second), next(2*time.Second)
	if first == nil || second == nil {
		t.Fatal("two connections under the cap were not accepted")
	}
	if third := next(200 * time.Millisecond); third != nil {
		t.Fatal("a third connection was accepted past the cap of two")
	}
	first.Close()
	first.Close() // a second Close must not free a second slot
	third := next(2 * time.Second)
	if third == nil {
		t.Fatal("closing a connection did not free its slot")
	}
	dial()
	if fourth := next(200 * time.Millisecond); fourth != nil {
		t.Fatal("closing one connection twice freed two slots")
	}

	// Close wakes an Accept that is waiting for a slot.
	if err := ln.Close(); err != nil {
		t.Fatal(err)
	}
	select {
	case _, open := <-accepted:
		if open {
			t.Fatal("a connection was accepted after Close")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Accept did not return after Close")
	}
	second.Close()
	third.Close()
}

// The wrong-code count and the lockout survive a restart of tsfunnel.
func TestPairingLockoutSurvivesRestart(t *testing.T) {
	dir := t.TempDir()
	start := func() (*App, *httptest.Server) {
		app := newApp(dir, "http://127.0.0.1:1/rpc", "secret")
		app.pairingCode = func() (string, error) { return testCode, nil }
		srv := httptest.NewServer(app)
		t.Cleanup(srv.Close)
		return app, srv
	}
	app, srv := start()
	clientID := registerClient(t, srv, testRedirect)
	for i := 0; i < pairingFreeAttempts-1; i++ {
		if resp, _ := postAuthorize(t, srv, authorizeForm(clientID, "000000")); resp.StatusCode != http.StatusUnauthorized {
			t.Fatalf("wrong code %d: status %d, want 401", i+1, resp.StatusCode)
		}
	}
	srv.Close()

	// One more wrong code after the restart is the one that locks.
	app, srv = start()
	if app.pairFailures != pairingFreeAttempts-1 {
		t.Fatalf("after restart the count is %d, want %d", app.pairFailures, pairingFreeAttempts-1)
	}
	if resp, _ := postAuthorize(t, srv, authorizeForm(clientID, "000000")); resp.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("the wrong code that uses up the attempts: status %d, want 429", resp.StatusCode)
	}
	srv.Close()

	// And the lock itself holds across another restart, for the right code too.
	app, srv = start()
	if !app.pairLockedUntil.After(time.Now()) {
		t.Fatal("the lockout was lost in the restart")
	}
	if resp, _ := postAuthorize(t, srv, authorizeForm(clientID, testCode)); resp.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("right code during a restored lockout: status %d, want 429", resp.StatusCode)
	}

	// A correct code once the lock has passed clears the stored count.
	app.mu.Lock()
	app.pairLockedUntil = time.Time{}
	app.mu.Unlock()
	if resp, body := postAuthorize(t, srv, authorizeForm(clientID, testCode)); resp.StatusCode != http.StatusFound {
		t.Fatalf("right code after the lock: status %d %s", resp.StatusCode, body)
	}
	srv.Close()
	if app, _ = start(); app.pairFailures != 0 || app.state.Pairing != nil {
		t.Fatalf("a successful pairing left count %d, stored %+v", app.pairFailures, app.state.Pairing)
	}
}

func TestRestoredPairingStateIsBounded(t *testing.T) {
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")
	now := time.Now()
	app.mu.Lock()
	defer app.mu.Unlock()
	app.state.Pairing = &pairingState{
		Failures:      9,
		LastFailureMS: now.Add(48 * time.Hour).UnixMilli(),
		LockedUntilMS: now.Add(365 * 24 * time.Hour).UnixMilli(),
	}
	app.restorePairingLocked()
	if app.pairLockedUntil.After(time.Now().Add(pairingMaxLockout)) {
		t.Errorf("a stored lock far in the future was kept: until %s", app.pairLockedUntil)
	}
	if app.pairLastFailure.After(time.Now()) {
		t.Errorf("a last failure in the future was kept: %s", app.pairLastFailure)
	}
	app.pairFailures, app.pairLockedUntil = 0, time.Time{}
	app.state.Pairing = &pairingState{Failures: -3, LockedUntilMS: now.Add(time.Hour).UnixMilli()}
	app.restorePairingLocked()
	if app.pairFailures != 0 || !app.pairLockedUntil.IsZero() || app.state.Pairing != nil {
		t.Errorf("a stored count below one was restored: %d, until %s", app.pairFailures, app.pairLockedUntil)
	}
}
