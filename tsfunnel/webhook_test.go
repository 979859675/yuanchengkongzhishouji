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
	"net/http/httptest"
	"net/netip"
	"strings"
	"sync"
	"testing"
	"time"
	"unicode/utf8"

	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/types/key"
)

type hookCall struct {
	path   string
	header http.Header
	body   []byte
}

// hookRig is an App whose webhooks land on a local receiver. The receiver is
// on loopback, which the sender refuses to dial, so the test stands in for
// DNS and for the network instead of switching the guard off: public names
// resolve to documentation addresses and every permitted dial is rerouted.
type hookRig struct {
	app      *App
	ctl      *httptest.Server
	receiver string

	mu      sync.Mutex
	calls   []hookCall
	direct  []string // addresses dialed over the open internet
	tailnet []string // addresses dialed through the tailnet node
	got     chan hookCall
	respond func(w http.ResponseWriter, r *http.Request)
}

func newHookRig(t *testing.T) *hookRig {
	t.Helper()
	app, clock, _ := newTestApp(t)
	rig := &hookRig{app: app, ctl: newControlServer(t, app), got: make(chan hookCall, 256)}
	receiver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		call := hookCall{path: r.URL.RequestURI(), header: r.Header.Clone(), body: body}
		rig.mu.Lock()
		rig.calls = append(rig.calls, call)
		respond := rig.respond
		rig.mu.Unlock()
		if respond != nil {
			respond(w, r)
		}
		rig.got <- call
	}))
	t.Cleanup(receiver.Close)
	rig.receiver = receiver.Listener.Addr().String()
	app.webhooks.now = clock.now
	app.webhooks.directDial = rig.dialer(&rig.direct)
	app.webhooks.resolve = func(_ context.Context, host string) ([]netip.Addr, error) {
		switch host {
		case "hooks.example":
			return []netip.Addr{netip.MustParseAddr("203.0.113.10")}, nil
		case "rebind.example":
			return []netip.Addr{netip.MustParseAddr("127.0.0.1")}, nil
		case "mixed.example":
			return []netip.Addr{netip.MustParseAddr("203.0.113.10"), netip.MustParseAddr("::1")}, nil
		case "mapped.example":
			return []netip.Addr{netip.MustParseAddr("::ffff:127.0.0.1")}, nil
		case "other.tail9999.ts.net":
			return []netip.Addr{netip.MustParseAddr("198.51.100.20")}, nil
		}
		return nil, &net.DNSError{Err: "no such host", Name: host, IsNotFound: true}
	}
	rig.app.webhooks.client.Transport.(*http.Transport).DisableKeepAlives = true
	return rig
}

// dialer records the address it was asked for in seen and connects to the
// receiver instead.
func (r *hookRig) dialer(seen *[]string) func(context.Context, string, string) (net.Conn, error) {
	return func(ctx context.Context, _, addr string) (net.Conn, error) {
		r.mu.Lock()
		*seen = append(*seen, addr)
		r.mu.Unlock()
		var d net.Dialer
		return d.DialContext(ctx, "tcp", r.receiver)
	}
}

// useTailnet brings the stand-in tailnet node up, with one device on it.
func (r *hookRig) useTailnet() {
	r.app.webhooks.setTailnet(
		r.dialer(&r.tailnet),
		func(_ context.Context, host string) []netip.Addr {
			if host == "my-mac.tail1234.ts.net" || host == "my-mac" {
				return []netip.Addr{netip.MustParseAddr("100.64.0.7")}
			}
			return nil
		},
	)
}

func (r *hookRig) post(t *testing.T, body map[string]any) (int, map[string]any) {
	t.Helper()
	raw, _ := json.Marshal(body)
	return control(t, r.ctl, "secret", "POST", "/control/webhook", string(raw))
}

func (r *hookRig) wait(t *testing.T) hookCall {
	t.Helper()
	select {
	case c := <-r.got:
		return c
	case <-time.After(5 * time.Second):
		t.Fatal("the webhook was not delivered")
		return hookCall{}
	}
}

func (r *hookRig) counts() (calls int, direct, tailnet []string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	return len(r.calls), append([]string(nil), r.direct...), append([]string(nil), r.tailnet...)
}

func wantSignature(secret string, body []byte) string {
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write(body)
	return "sha256=" + hex.EncodeToString(mac.Sum(nil))
}

func sampleNotification() map[string]any {
	return map[string]any{
		"id":        "0|com.example.chat|7|null|10123",
		"package":   "com.example.chat",
		"app":       "Example Chat",
		"title":     "Ada",
		"text":      "Lunch at noon?",
		"timestamp": 1_800_000_123,
		"replyable": true,
		"reply_key": "0|com.example.chat|7|null|10123~1a2b3c4d",
	}
}

func TestSignWebhookKnownVector(t *testing.T) {
	got := signWebhook("key", []byte("The quick brown fox jumps over the lazy dog"))
	want := "sha256=f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8"
	if got != want {
		t.Errorf("signWebhook = %s, want %s", got, want)
	}
}

func TestWebhookTestEventIsSignedAndDelivered(t *testing.T) {
	rig := newHookRig(t)
	status, out := rig.post(t, map[string]any{
		"url": "http://hooks.example/in?source=phone", "secret": "s3cret", "event": "test", "wait": true,
	})
	if status != http.StatusOK || out["ok"] != true || out["delivered"] != true || out["status"] != float64(200) {
		t.Fatalf("test delivery: status %d body %v", status, out)
	}
	call := rig.wait(t)
	if string(call.body) != `{"event":"test","service":"droidpod","timestamp":1800000000}` {
		t.Errorf("test body = %s", call.body)
	}
	if call.path != "/in?source=phone" {
		t.Errorf("path = %q, want the path and query of the configured URL", call.path)
	}
	for name, want := range map[string]string{
		"Content-Type":         "application/json",
		"User-Agent":           "DroidPod/" + serverVersion,
		"X-DroidPod-Event":     "test",
		"X-DroidPod-Signature": wantSignature("s3cret", call.body),
	} {
		if got := call.header.Get(name); got != want {
			t.Errorf("%s = %q, want %q", name, got, want)
		}
	}
	if serverVersion != "0.7.1" {
		t.Errorf("serverVersion = %s, want 0.7.1", serverVersion)
	}
	if _, direct, tailnet := rig.counts(); len(direct) != 1 || direct[0] != "203.0.113.10:80" || len(tailnet) != 0 {
		t.Errorf("dialed direct=%v tailnet=%v, want the resolved public address", direct, tailnet)
	}

	_, st := control(t, rig.ctl, "secret", "GET", "/control/status", "")
	hook, _ := st["webhook"].(map[string]any)
	last, _ := hook["last"].(map[string]any)
	if hook["sent"] != float64(1) || last["event"] != "test" || last["ok"] != true || last["status"] != float64(200) {
		t.Errorf("control status webhook = %v", hook)
	}
}

func TestWebhookNotificationPayload(t *testing.T) {
	rig := newHookRig(t)
	status, out := rig.post(t, map[string]any{
		"url": "http://hooks.example/n", "secret": "k", "event": "notification", "notification": sampleNotification(),
	})
	if status != http.StatusAccepted || out["ok"] != true || out["queued"] != true {
		t.Fatalf("queueing: status %d body %v", status, out)
	}
	call := rig.wait(t)
	want := `{"event":"notification","id":"0|com.example.chat|7|null|10123","package":"com.example.chat",` +
		`"app":"Example Chat","title":"Ada","text":"Lunch at noon?","timestamp":1800000123,` +
		`"replyable":true,"reply_key":"0|com.example.chat|7|null|10123~1a2b3c4d"}`
	if string(call.body) != want {
		t.Errorf("notification body =\n%s\nwant\n%s", call.body, want)
	}
	if got := call.header.Get("X-DroidPod-Event"); got != "notification" {
		t.Errorf("X-DroidPod-Event = %q", got)
	}
	if got := call.header.Get("X-DroidPod-Signature"); got != wantSignature("k", call.body) {
		t.Errorf("X-DroidPod-Signature = %q does not sign the raw body", got)
	}

	// No secret, no signature header. A group chat adds its room; a
	// notification without a reply action carries no reply_key.
	n := sampleNotification()
	n["room"] = "Family"
	n["replyable"] = false
	delete(n, "reply_key")
	rig.post(t, map[string]any{"url": "http://hooks.example/n", "event": "notification", "notification": n})
	call = rig.wait(t)
	if _, signed := call.header["X-Droidpod-Signature"]; signed {
		t.Error("a signature was sent without a signing secret")
	}
	var body map[string]any
	if err := json.Unmarshal(call.body, &body); err != nil {
		t.Fatal(err)
	}
	if body["room"] != "Family" || body["replyable"] != false {
		t.Errorf("body = %v", body)
	}
	if _, has := body["reply_key"]; has {
		t.Errorf("reply_key sent for a notification that cannot be replied to: %v", body)
	}
}

func TestWebhookRejectsBadRequests(t *testing.T) {
	rig := newHookRig(t)
	for name, body := range map[string]map[string]any{
		"unknown event":        {"url": "http://hooks.example/", "event": "screen"},
		"missing event":        {"url": "http://hooks.example/"},
		"missing notification": {"url": "http://hooks.example/", "event": "notification"},
	} {
		if status, out := rig.post(t, body); status != http.StatusBadRequest || out["ok"] != false {
			t.Errorf("%s: status %d body %v, want 400", name, status, out)
		}
	}
	if status, _ := control(t, rig.ctl, "secret", "POST", "/control/webhook", "{not json"); status != http.StatusBadRequest {
		t.Errorf("malformed JSON: status %d, want 400", status)
	}
	if status, _ := control(t, rig.ctl, "secret", "GET", "/control/webhook", ""); status != http.StatusMethodNotAllowed {
		t.Errorf("GET: status %d, want 405", status)
	}
	if calls, direct, _ := rig.counts(); calls != 0 || len(direct) != 0 {
		t.Errorf("a rejected request still went out: calls=%d dials=%v", calls, direct)
	}
}

// The app's RPC server (127.0.0.1:18787) and this process's control API
// (127.0.0.1:18788) must be out of reach however the address is spelled.
func TestWebhookBlocksLoopbackAndNonHTTPSchemes(t *testing.T) {
	rig := newHookRig(t)
	rig.useTailnet()
	for _, target := range []string{
		"",
		"hooks.example/no-scheme",
		"ftp://hooks.example/",
		"file:///etc/passwd",
		"javascript:alert(1)",
		"gopher://hooks.example/",
		"ws://hooks.example/",
		"http://",
		"http:///rpc",
		"http://localhost:18787/rpc",
		"http://LOCALHOST:18787/rpc",
		"http://localhost.:18787/rpc",
		"http://app.localhost/",
		"http://127.0.0.1:18787/rpc",
		"http://127.0.0.1:18788/control/status",
		"https://127.0.0.1/",
		"http://127.9.8.7/",
		"http://[::1]:18788/control/revoke_all",
		"http://[0:0:0:0:0:0:0:1]/",
		"http://[::ffff:127.0.0.1]:18787/rpc",
		"http://0.0.0.0:18787/rpc",
		"http://0.1.2.3/",
		"http://[::]:18787/rpc",
		"http://[fe80::1%25lo0]/",
		"http://224.0.0.1/",
		"http://user:pass@127.0.0.1:18788/",
	} {
		for _, wait := range []bool{true, false} {
			status, out := rig.post(t, map[string]any{"url": target, "event": "test", "wait": wait})
			if status != http.StatusBadRequest || out["ok"] != false || out["error"] == "" {
				t.Errorf("%q (wait=%v): status %d body %v, want 400", target, wait, status, out)
			}
		}
	}

	// A name is only as good as what it resolves to, and one bad address
	// condemns the whole name.
	for _, host := range []string{"rebind.example", "mixed.example", "mapped.example"} {
		status, out := rig.post(t, map[string]any{"url": "http://" + host + ":18787/rpc", "event": "test", "wait": true})
		errText, _ := out["error"].(string)
		if status != http.StatusOK || out["ok"] != false || !strings.Contains(errText, "loopback") {
			t.Errorf("%s: status %d body %v, want a refused delivery", host, status, out)
		}
	}
	// Forms that only some resolvers read as an address never get that far.
	for _, target := range []string{"http://2130706433/", "http://0x7f000001/", "http://nosuchdevice/"} {
		if _, out := rig.post(t, map[string]any{"url": target, "event": "test", "wait": true}); out["ok"] != false {
			t.Errorf("%s: body %v, want a refused delivery", target, out)
		}
	}

	if calls, direct, tailnet := rig.counts(); calls != 0 || len(direct) != 0 || len(tailnet) != 0 {
		t.Errorf("a blocked target was dialed: calls=%d direct=%v tailnet=%v", calls, direct, tailnet)
	}
}

func TestBlockedWebhookIP(t *testing.T) {
	for addr, blocked := range map[string]bool{
		"127.0.0.1":         true,
		"127.255.255.254":   true,
		"::1":               true,
		"::ffff:127.0.0.1":  true,
		"0.0.0.0":           true,
		"0.255.0.1":         true,
		"::":                true,
		"::ffff:0.0.0.0":    true,
		"ff02::1":           true,
		"239.1.1.1":         true,
		"fe80::1%eth0":      true,
		"8.8.8.8":           false,
		"192.168.1.20":      false,
		"10.0.0.5":          false,
		"100.64.0.7":        false,
		"fd7a:115c:a1e0::7": false,
		"2001:db8::1":       false,
	} {
		if got := blockedWebhookIP(netip.MustParseAddr(addr)); got != blocked {
			t.Errorf("blockedWebhookIP(%s) = %v, want %v", addr, got, blocked)
		}
	}
	if !blockedWebhookIP(netip.Addr{}) {
		t.Error("the zero address must be blocked")
	}
}

func TestWebhookRoutesTailnetTargetsThroughTheNode(t *testing.T) {
	rig := newHookRig(t)

	// Until the node is up there is no way to a tailnet address, and it is
	// never tried over the open internet instead.
	_, out := rig.post(t, map[string]any{"url": "http://100.64.0.7:8080/hook", "event": "test", "wait": true})
	if errText, _ := out["error"].(string); out["ok"] != false || !strings.Contains(errText, "Tailscale is not connected") {
		t.Fatalf("tailnet address before the node is up: %v", out)
	}
	if _, out := rig.post(t, map[string]any{"url": "http://my-mac:8080/hook", "event": "test", "wait": true}); out["ok"] != false {
		t.Fatalf("bare name before the node is up: %v", out)
	}
	if calls, direct, _ := rig.counts(); calls != 0 || len(direct) != 0 {
		t.Fatalf("a tailnet target left over the open internet: calls=%d dials=%v", calls, direct)
	}

	rig.useTailnet()
	for target, wantDial := range map[string]string{
		"http://my-mac.tail1234.ts.net:8080/hook":  "100.64.0.7:8080",
		"http://MY-MAC.tail1234.ts.net.:8080/hook": "100.64.0.7:8080",
		"http://my-mac:9000/hook":                  "100.64.0.7:9000",
		"http://100.64.0.7/hook":                   "100.64.0.7:80",
		"http://100.127.255.254:8080/hook":         "100.127.255.254:8080",
		"http://[fd7a:115c:a1e0::7]:8080/hook":     "[fd7a:115c:a1e0::7]:8080",
	} {
		rig.mu.Lock()
		rig.tailnet, rig.direct = nil, nil
		rig.mu.Unlock()
		status, out := rig.post(t, map[string]any{"url": target, "secret": "k", "event": "test", "wait": true})
		if status != http.StatusOK || out["ok"] != true {
			t.Errorf("%s: status %d body %v", target, status, out)
			continue
		}
		call := rig.wait(t)
		if call.header.Get("X-DroidPod-Signature") != wantSignature("k", call.body) {
			t.Errorf("%s: bad signature", target)
		}
		if _, direct, tailnet := rig.counts(); len(direct) != 0 || len(tailnet) != 1 || tailnet[0] != wantDial {
			t.Errorf("%s: dialed direct=%v tailnet=%v, want only %s through the tailnet", target, direct, tailnet, wantDial)
		}
	}

	// A *.ts.net name that is not a device of this tailnet (someone else's
	// Funnel) is an ordinary public host.
	rig.mu.Lock()
	rig.tailnet, rig.direct = nil, nil
	rig.mu.Unlock()
	if _, out := rig.post(t, map[string]any{"url": "http://other.tail9999.ts.net/hook", "event": "test", "wait": true}); out["ok"] != true {
		t.Fatalf("foreign ts.net host: %v", out)
	}
	rig.wait(t)
	if _, direct, tailnet := rig.counts(); len(tailnet) != 0 || len(direct) != 1 || direct[0] != "198.51.100.20:80" {
		t.Errorf("foreign ts.net host dialed direct=%v tailnet=%v", direct, tailnet)
	}
}

func TestTailnetPeerAddrs(t *testing.T) {
	mac := []netip.Addr{netip.MustParseAddr("100.64.0.7"), netip.MustParseAddr("fd7a:115c:a1e0::7")}
	st := &ipnstate.Status{Peer: map[key.NodePublic]*ipnstate.PeerStatus{
		key.NewNode().Public(): {DNSName: "my-mac.tail1234.ts.net.", TailscaleIPs: mac},
		key.NewNode().Public(): {DNSName: "nas.tail1234.ts.net.", TailscaleIPs: []netip.Addr{netip.MustParseAddr("100.64.0.9")}},
		key.NewNode().Public(): {DNSName: ""},
		key.NewNode().Public(): nil,
	}}
	for host, want := range map[string]int{
		"my-mac.tail1234.ts.net":  2,
		"MY-MAC.tail1234.ts.net.": 2,
		"my-mac":                  2,
		"nas":                     1,
		"my-mac.tail9999.ts.net":  0,
		"my":                      0,
		"tail1234.ts.net":         0,
		"":                        0,
	} {
		if got := tailnetPeerAddrs(st, host); len(got) != want {
			t.Errorf("tailnetPeerAddrs(%q) = %v, want %d addresses", host, got, want)
		}
	}
	if got := tailnetPeerAddrs(nil, "my-mac"); got != nil {
		t.Errorf("nil status: %v", got)
	}
}

func TestWebhookFailuresAreReportedWithoutLeaking(t *testing.T) {
	rig := newHookRig(t)
	var logs bytes.Buffer
	var logMu sync.Mutex
	prevLogOut := log.Writer()
	log.SetOutput(writerFunc(func(p []byte) (int, error) {
		logMu.Lock()
		defer logMu.Unlock()
		return logs.Write(p)
	}))
	t.Cleanup(func() { log.SetOutput(prevLogOut) })

	const secretURL = "http://hooks.example/T0KEN-in-path?key=T0KEN-in-query"
	n := sampleNotification()
	n["text"] = "PRIVATE-NOTIFICATION-TEXT"

	// The receiver answers with an error.
	rig.respond = func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusInternalServerError) }
	status, out := rig.post(t, map[string]any{"url": secretURL, "secret": "SIGNING-SECRET", "event": "test", "wait": true})
	if status != http.StatusOK || out["ok"] != false || out["status"] != float64(500) || out["error"] != "HTTP 500 Internal Server Error" {
		t.Errorf("HTTP 500: status %d body %v", status, out)
	}
	rig.wait(t)

	// A redirect is reported, not followed: its target was never checked.
	redirects := 0
	rig.respond = func(w http.ResponseWriter, r *http.Request) {
		redirects++
		http.Redirect(w, r, "http://127.0.0.1:18788/control/revoke_all", http.StatusFound)
	}
	_, out = rig.post(t, map[string]any{"url": secretURL, "event": "test", "wait": true})
	if out["ok"] != false || out["status"] != float64(302) || out["error"] != "HTTP 302 Found" || redirects != 1 {
		t.Errorf("redirect: body %v after %d requests, want one unfollowed 302", out, redirects)
	}
	rig.wait(t)

	// The receiver cannot be reached at all.
	rig.respond = nil
	rig.app.webhooks.directDial = func(context.Context, string, string) (net.Conn, error) {
		return nil, &net.OpError{Op: "dial", Net: "tcp", Err: errors.New("connection refused")}
	}
	_, out = rig.post(t, map[string]any{"url": secretURL, "secret": "SIGNING-SECRET", "event": "test", "wait": true})
	if errText, _ := out["error"].(string); out["ok"] != false || out["status"] != float64(0) || !strings.Contains(errText, "connection refused") {
		t.Errorf("unreachable: body %v", out)
	}

	// The host does not resolve.
	_, out = rig.post(t, map[string]any{"url": "http://nowhere.example/T0KEN-in-path", "event": "test", "wait": true})
	if errText, _ := out["error"].(string); out["ok"] != false || !strings.Contains(errText, "no such host") {
		t.Errorf("unresolvable: body %v", out)
	}

	// The receiver is too slow. A queued notification fails the same quiet way.
	rig.app.webhooks.client.Timeout = 50 * time.Millisecond
	rig.app.webhooks.directDial = func(ctx context.Context, _, _ string) (net.Conn, error) {
		<-ctx.Done()
		return nil, ctx.Err()
	}
	_, out = rig.post(t, map[string]any{"url": secretURL, "event": "test", "wait": true})
	if errText, _ := out["error"].(string); out["ok"] != false || !strings.Contains(errText, "timed out") {
		t.Errorf("timeout: body %v", out)
	}
	if status, _ := rig.post(t, map[string]any{"url": secretURL, "secret": "SIGNING-SECRET", "event": "notification", "notification": n}); status != http.StatusAccepted {
		t.Errorf("queued notification: status %d, want 202", status)
	}
	deadline := time.Now().Add(5 * time.Second)
	for rig.app.webhooks.snapshot().Failed < 6 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}

	st := rig.app.webhooks.snapshot()
	if st.Sent != 0 || st.Failed != 6 || st.Last == nil || st.Last.OK || st.Last.Event != "notification" {
		t.Errorf("status after failures = %+v (last %+v)", st, st.Last)
	}
	_, ctl := control(t, rig.ctl, "secret", "GET", "/control/status", "")
	raw, _ := json.Marshal(ctl)
	logMu.Lock()
	logged := logs.String()
	logMu.Unlock()
	for _, private := range []string{"T0KEN-in-path", "T0KEN-in-query", "SIGNING-SECRET", "PRIVATE-NOTIFICATION-TEXT", "Lunch at noon"} {
		if strings.Contains(logged, private) {
			t.Errorf("the log leaks %q:\n%s", private, logged)
		}
		if strings.Contains(string(raw), private) {
			t.Errorf("control status leaks %q: %s", private, raw)
		}
	}
	if !strings.Contains(logged, "[Webhook] test -> hooks.example failed") {
		t.Errorf("failures should be logged by host:\n%s", logged)
	}
}

type writerFunc func(p []byte) (int, error)

func (f writerFunc) Write(p []byte) (int, error) { return f(p) }

func TestWebhookHoldsNotificationsWhilePaused(t *testing.T) {
	rig := newHookRig(t)
	rig.app.setPaused(true)

	status, out := rig.post(t, map[string]any{"url": "http://hooks.example/n", "event": "notification", "notification": sampleNotification()})
	if status != http.StatusConflict || out["ok"] != false || out["error"] != "paused" {
		t.Fatalf("notification while paused: status %d body %v, want 409 paused", status, out)
	}
	// One that was queued just before the switch is dropped by the worker.
	rig.app.webhooks.enqueue(webhookJob{url: "http://hooks.example/n", event: eventNotification, body: []byte(`{}`)})
	deadline := time.Now().Add(5 * time.Second)
	for rig.app.webhooks.snapshot().Dropped < 2 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if st := rig.app.webhooks.snapshot(); st.Dropped != 2 || st.Sent != 0 || st.Failed != 0 {
		t.Fatalf("status while paused = %+v, want 2 dropped and nothing sent", st)
	}
	if calls, direct, _ := rig.counts(); calls != 0 || len(direct) != 0 {
		t.Fatalf("a notification left the phone while paused: calls=%d dials=%v", calls, direct)
	}

	// The test button is a local action with no phone content; it still works.
	if _, out := rig.post(t, map[string]any{"url": "http://hooks.example/n", "event": "test", "wait": true}); out["ok"] != true {
		t.Errorf("test event while paused: %v", out)
	}
	rig.wait(t)

	rig.app.setPaused(false)
	if status, _ := rig.post(t, map[string]any{"url": "http://hooks.example/n", "event": "notification", "notification": sampleNotification()}); status != http.StatusAccepted {
		t.Fatalf("notification after resume: status %d, want 202", status)
	}
	if call := rig.wait(t); call.header.Get("X-DroidPod-Event") != "notification" {
		t.Errorf("after resume got event %q", call.header.Get("X-DroidPod-Event"))
	}
}

func TestWebhookQueueIsBounded(t *testing.T) {
	rig := newHookRig(t)
	release := make(chan struct{})
	rig.respond = func(http.ResponseWriter, *http.Request) { <-release }

	accepted, refused := 0, 0
	total := webhookQueueSize + webhookWorkers + 20
	for i := 0; i < total; i++ {
		status, out := rig.post(t, map[string]any{"url": "http://hooks.example/n", "event": "notification", "notification": sampleNotification()})
		switch status {
		case http.StatusAccepted:
			accepted++
		case http.StatusTooManyRequests:
			refused++
			if out["error"] != "queue_full" {
				t.Fatalf("refusal body = %v", out)
			}
		default:
			t.Fatalf("post %d: status %d body %v", i, status, out)
		}
	}
	close(release)
	if accepted < webhookQueueSize || accepted > webhookQueueSize+webhookWorkers || refused != total-accepted {
		t.Errorf("accepted %d and refused %d of %d; the queue holds %d with %d workers",
			accepted, refused, total, webhookQueueSize, webhookWorkers)
	}
	if st := rig.app.webhooks.snapshot(); st.Dropped != refused {
		t.Errorf("dropped = %d, want %d", st.Dropped, refused)
	}
	for i := 0; i < accepted; i++ {
		rig.wait(t)
	}
}

func TestParseMode(t *testing.T) {
	for raw, want := range map[string]string{
		"":          modeFunnel,
		"funnel":    modeFunnel,
		"Funnel":    modeFunnel,
		" funnel\n": modeFunnel,
		"tailnet":   modeTailnet,
		"TAILNET":   modeTailnet,
		" tailnet ": modeTailnet,
	} {
		if got, err := parseMode(raw); err != nil || got != want {
			t.Errorf("parseMode(%q) = %q, %v; want %q", raw, got, err, want)
		}
	}
	for _, raw := range []string{"public", "private", "tailnet-only", "funnel,tailnet", "1", "true", "off"} {
		if got, err := parseMode(raw); err == nil {
			t.Errorf("parseMode(%q) = %q, want an error", raw, got)
		} else if !strings.Contains(err.Error(), "TS_MODE") {
			t.Errorf("parseMode(%q) error %q should name TS_MODE", raw, err)
		}
	}
}

func TestClearFunnel(t *testing.T) {
	if clearFunnel(nil) || clearFunnel(&ipn.ServeConfig{}) {
		t.Error("nothing to clear in an empty config")
	}
	sc := &ipn.ServeConfig{
		AllowFunnel: map[ipn.HostPort]bool{"droidpod.tail1234.ts.net:443": true},
		TCP:         map[uint16]*ipn.TCPPortHandler{443: {HTTPS: true}},
	}
	if !clearFunnel(sc) || len(sc.AllowFunnel) != 0 {
		t.Errorf("AllowFunnel = %v, want it cleared", sc.AllowFunnel)
	}
	if len(sc.TCP) != 1 {
		t.Error("clearFunnel must leave the rest of the config alone")
	}
	if clearFunnel(sc) {
		t.Error("a second call has nothing left to clear")
	}
}

func TestClipTextKeepsCharactersWhole(t *testing.T) {
	if got := clipText("short", 160); got != "short" {
		t.Errorf("a short text must come back as it is, got %q", got)
	}
	long := strings.Repeat("가", 100) // 3 bytes each
	got := clipText(long, 160)
	if !utf8.ValidString(got) {
		t.Fatalf("the cut split a character: %q", got)
	}
	if want := strings.Repeat("가", 53) + "…"; got != want {
		t.Errorf("got %d bytes, want the 53 whole characters that fit in 160 bytes", len(got))
	}
	if got := clipText(strings.Repeat("a", 161), 160); got != strings.Repeat("a", 160)+"…" {
		t.Errorf("ASCII is cut at the limit, got %d bytes", len(got))
	}
}
