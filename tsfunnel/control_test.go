package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// newControlServer serves app's control API the way serveControl does.
func newControlServer(t *testing.T, app *App) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(app.controlHandler())
	t.Cleanup(srv.Close)
	return srv
}

// control calls the control API the way the Android app does, over the local
// link keyed with secret. A caller the server does not accept gets 401.
func control(t *testing.T, srv *httptest.Server, secret, method, path, body string) (int, map[string]any) {
	t.Helper()
	status, raw, lerr := newLocalLink(secret).call(context.Background(), http.DefaultClient, srv.URL+path, method, []byte(body))
	if lerr != nil {
		if lerr.sent {
			t.Fatalf("%s %s: %v", method, path, lerr)
		}
		return http.StatusUnauthorized, map[string]any{"ok": false}
	}
	var out map[string]any
	_ = json.Unmarshal(raw, &out)
	return status, out
}

func TestControlRequiresLocalSecret(t *testing.T) {
	app, _, _ := newTestApp(t)
	ctl := newControlServer(t, app)
	calls := [][2]string{
		{"GET", "/control/status"}, {"POST", "/control/revoke"}, {"POST", "/control/revoke_all"},
		{"POST", "/control/pause"}, {"POST", "/control/webhook"}, {"POST", "/control/network"},
	}
	const body = `{"paused":true,"url":"http://hooks.example/","event":"test"}`

	for _, secret := range []string{"", "wrong", "secre", "secretx"} {
		for _, call := range calls {
			status, out := control(t, ctl, secret, call[0], call[1], body)
			if status != http.StatusUnauthorized || out["ok"] != false {
				t.Errorf("%s %s with secret %q: status %d body %v, want 401", call[0], call[1], secret, status, out)
			}
		}
	}
	// A plain request is refused whatever it carries, the secret included:
	// the secret itself is never a credential on the wire.
	for _, call := range calls {
		req, _ := http.NewRequest(call[0], ctl.URL+call[1], strings.NewReader(body))
		req.Header.Set("X-Local-Secret", "secret")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusUnauthorized {
			t.Errorf("plain %s %s: status %d, want 401", call[0], call[1], resp.StatusCode)
		}
	}
	if app.isPaused() {
		t.Error("an unauthenticated request paused the server")
	}
	if st := app.webhooks.snapshot(); st.Last != nil || st.Dropped != 0 {
		t.Errorf("an unauthenticated request reached the webhook sender: %+v", st)
	}
	if status, out := control(t, ctl, "secret", "GET", "/control/status", ""); status != http.StatusOK || out["paused"] != false {
		t.Errorf("the right secret: status %d body %v", status, out)
	}

	// An app started without a secret has no control API at all.
	open := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "")
	if status, _ := control(t, newControlServer(t, open), "", "GET", "/control/status", ""); status != http.StatusUnauthorized {
		t.Errorf("empty secret: status %d, want 401", status)
	}
}

func TestControlIsNotReachableThroughTheFunnel(t *testing.T) {
	_, _, srv := newTestApp(t)
	for _, path := range []string{"/control/status", "/control/revoke", "/control/revoke_all", "/control/pause", "/control/webhook", "/control/network"} {
		req, _ := http.NewRequest("POST", srv.URL+path, strings.NewReader(`{"paused":true,"url":"http://hooks.example/","event":"test"}`))
		req.Header.Set("X-Local-Secret", "secret")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusNotFound {
			t.Errorf("public %s: status %d, want 404", path, resp.StatusCode)
		}
	}
}

func TestControlAddrMustBeLoopback(t *testing.T) {
	for addr, ok := range map[string]bool{
		"127.0.0.1:18788": true,
		"[::1]:18788":     true,
		"0.0.0.0:18788":   false,
		"192.168.1.5:80":  false,
		":18788":          false,
		"localhost:18788": false,
		"127.0.0.1":       false,
	} {
		if err := loopbackAddr(addr); (err == nil) != ok {
			t.Errorf("loopbackAddr(%q) = %v, want ok=%v", addr, err, ok)
		}
	}
}

func TestControlStatusCountsConnectedClients(t *testing.T) {
	app, _, srv := newTestApp(t)
	ctl := newControlServer(t, app)

	status, st := control(t, ctl, "secret", "GET", "/control/status", "")
	if status != http.StatusOK || st["client_count"] != float64(0) || st["token_count"] != float64(0) || st["paused"] != false {
		t.Fatalf("empty status: %d %v", status, st)
	}
	if clients, ok := st["clients"].([]any); !ok || len(clients) != 0 {
		t.Fatalf("clients should be an empty list, got %v", st["clients"])
	}

	// Registering is open to anyone; only a client that paired is connected.
	paired := registerClient(t, srv, testRedirect)
	registerClient(t, srv, testRedirect)
	_, refresh := issueToken(t, srv, paired)
	if code, _ := exchange(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh}}); code != http.StatusOK {
		t.Fatalf("refresh: status %d", code)
	}

	_, st = control(t, ctl, "secret", "GET", "/control/status", "")
	if st["client_count"] != float64(1) || st["token_count"] != float64(2) || st["registered_count"] != float64(2) {
		t.Fatalf("status after pairing: %v", st)
	}
	clients, _ := st["clients"].([]any)
	if len(clients) != 1 {
		t.Fatalf("clients = %v, want the one paired client", clients)
	}
	c, _ := clients[0].(map[string]any)
	if c["client_id"] != paired || c["client_name"] != "Test Client" || c["created_at"] == float64(0) {
		t.Errorf("client entry = %v", c)
	}
}

func TestRevokeAllCutsOffEveryToken(t *testing.T) {
	dir := t.TempDir()
	app := newApp(dir, "http://127.0.0.1:1/rpc", "secret")
	app.pairingCode = func() (string, error) { return testCode, nil }
	srv := httptest.NewServer(app)
	defer srv.Close()
	ctl := newControlServer(t, app)

	first := registerClient(t, srv, testRedirect)
	second := registerClient(t, srv, testRedirect)
	access1, refresh1 := issueToken(t, srv, first)
	access2, _ := issueToken(t, srv, second)
	pendingCode := approve(t, srv, first)
	for _, tok := range []string{access1, access2} {
		if status, _ := postMCP(t, srv, tok); status != http.StatusOK {
			t.Fatalf("/mcp before revoke: status %d, want 200", status)
		}
	}

	status, out := control(t, ctl, "secret", "POST", "/control/revoke_all", "{}")
	if status != http.StatusOK || out["ok"] != true || out["revoked_clients"] != float64(2) || out["revoked_tokens"] != float64(2) {
		t.Fatalf("revoke_all: status %d body %v", status, out)
	}

	for _, tok := range []string{access1, access2} {
		if status, _ := postMCP(t, srv, tok); status != http.StatusUnauthorized {
			t.Errorf("/mcp after revoke: status %d, want 401", status)
		}
		if _, health := getHealth(t, srv, tok); health["phone"] != nil || health["bridgeReady"] != nil {
			t.Errorf("/health after revoke still treats the token as valid: %v", health)
		}
	}
	if code, out := exchange(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh1}}); code != http.StatusBadRequest {
		t.Errorf("refresh after revoke: status %d body %v, want 400", code, out)
	}
	if code, _ := exchange(t, srv, url.Values{
		"grant_type": {"authorization_code"}, "code": {pendingCode}, "code_verifier": {testVerifier}, "client_id": {first},
	}); code != http.StatusBadRequest {
		t.Errorf("pending authorization code after revoke: status %d, want 400", code)
	}
	// The registrations are gone too: the old client has to start over.
	if resp, _ := postAuthorize(t, srv, authorizeForm(first, testCode)); resp.StatusCode != http.StatusBadRequest {
		t.Errorf("authorize with a revoked client: status %d, want 400", resp.StatusCode)
	}

	_, st := control(t, ctl, "secret", "GET", "/control/status", "")
	if st["client_count"] != float64(0) || st["token_count"] != float64(0) || st["registered_count"] != float64(0) {
		t.Errorf("status after revoke: %v", st)
	}

	// It is revoked on disk as well, so a restart cannot bring anything back.
	raw, err := os.ReadFile(filepath.Join(dir, "mcp-state.json"))
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(raw), access1) || strings.Contains(string(raw), refresh1) || strings.Contains(string(raw), first) {
		t.Errorf("state file still holds revoked credentials:\n%s", raw)
	}
	restarted := httptest.NewServer(newApp(dir, "http://127.0.0.1:1/rpc", "secret"))
	defer restarted.Close()
	if status, _ := postMCP(t, restarted, access1); status != http.StatusUnauthorized {
		t.Errorf("/mcp after revoke and restart: status %d, want 401", status)
	}

	// Pairing again works as usual.
	again := registerClient(t, srv, testRedirect)
	access, _ := issueToken(t, srv, again)
	if status, _ := postMCP(t, srv, access); status != http.StatusOK {
		t.Errorf("/mcp with a token issued after revoke: status %d, want 200", status)
	}
}

func TestRevokeSingleClientLeavesOthersIntact(t *testing.T) {
	dir := t.TempDir()
	app := newApp(dir, "http://127.0.0.1:1/rpc", "secret")
	app.pairingCode = func() (string, error) { return testCode, nil }
	srv := httptest.NewServer(app)
	defer srv.Close()
	ctl := newControlServer(t, app)

	first := registerClient(t, srv, testRedirect)
	second := registerClient(t, srv, testRedirect)
	access1, refresh1 := issueToken(t, srv, first)
	access2, refresh2 := issueToken(t, srv, second)
	pending1 := approve(t, srv, first)

	// Bad / missing client_id rejected cleanly.
	if status, _ := control(t, ctl, "secret", "POST", "/control/revoke", `{}`); status != http.StatusBadRequest {
		t.Fatalf("empty client_id: status %d, want 400", status)
	}
	if status, _ := control(t, ctl, "secret", "POST", "/control/revoke", `{"client_id":"client_missing"}`); status != http.StatusNotFound {
		t.Fatalf("unknown client_id: status %d, want 404", status)
	}

	// Give first an active screen lease so we can verify revoking it frees the screen.
	rel, _, conflict := app.lease.acquire(rpcCaller{ClientID: first, ClientName: "First"}, "phone_click", screenControl)
	if conflict != nil {
		t.Fatalf("acquire for first: %+v", conflict)
	}
	rel()
	if app.lease.snapshot("") == nil {
		t.Fatal("expected active lease for first")
	}

	status, out := control(t, ctl, "secret", "POST", "/control/revoke", `{"client_id":"`+first+`"}`)
	if status != http.StatusOK || out["ok"] != true || out["client_id"] != first || out["revoked_tokens"] != float64(1) {
		t.Fatalf("revoke first: status %d body %v", status, out)
	}
	if snap := app.lease.snapshot(""); snap != nil {
		t.Errorf("revoked client's lease was not cleared: %+v", snap)
	}

	// First is completely cut off (access, refresh, pending auth code, re-authorize).
	if status, _ := postMCP(t, srv, access1); status != http.StatusUnauthorized {
		t.Errorf("first /mcp after revoke: status %d, want 401", status)
	}
	if code, _ := exchange(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh1}}); code != http.StatusBadRequest {
		t.Errorf("first refresh after revoke: status %d, want 400", code)
	}
	if code, _ := exchange(t, srv, url.Values{
		"grant_type": {"authorization_code"}, "code": {pending1}, "code_verifier": {testVerifier}, "client_id": {first},
	}); code != http.StatusBadRequest {
		t.Errorf("first pending code after revoke: status %d, want 400", code)
	}
	if resp, _ := postAuthorize(t, srv, authorizeForm(first, testCode)); resp.StatusCode != http.StatusBadRequest {
		t.Errorf("first re-authorize after revoke: status %d, want 400", resp.StatusCode)
	}

	// Second remains intact in memory, status, and across restart.
	if status, _ := postMCP(t, srv, access2); status != http.StatusOK {
		t.Errorf("second /mcp after revoking first: status %d, want 200", status)
	}
	if code, _ := exchange(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh2}}); code != http.StatusOK {
		t.Errorf("second refresh after revoking first: status %d, want 200", code)
	}
	_, st := control(t, ctl, "secret", "GET", "/control/status", "")
	if st["client_count"] != float64(1) {
		t.Errorf("client_count after revoking first = %v, want 1", st["client_count"])
	}

	// Revoking a third client must not clear second's active screen lease.
	third := registerClient(t, srv, testRedirect)
	issueToken(t, srv, third)
	rel2, _, conflict := app.lease.acquire(rpcCaller{ClientID: second, ClientName: "Second"}, "phone_click", screenControl)
	if conflict != nil {
		t.Fatalf("acquire for second: %+v", conflict)
	}
	rel2()
	if status, _ := control(t, ctl, "secret", "POST", "/control/revoke", `{"client_id":"`+third+`"}`); status != http.StatusOK {
		t.Fatalf("revoke third: status %d, want 200", status)
	}
	if snap := app.lease.snapshot(second); snap == nil || snap.Mine == nil || !*snap.Mine {
		t.Errorf("revoking third disturbed second's lease: %+v", snap)
	}

	// Persisted on disk across restart.
	restarted := httptest.NewServer(newApp(dir, "http://127.0.0.1:1/rpc", "secret"))
	defer restarted.Close()
	if status, _ := postMCP(t, restarted, access1); status != http.StatusUnauthorized {
		t.Errorf("first /mcp after restart: status %d, want 401", status)
	}
	if status, _ := postMCP(t, restarted, access2); status != http.StatusOK {
		t.Errorf("second /mcp after restart: status %d, want 200", status)
	}
}

// Older versions kept a static admin token in the state file. It must stop
// working and disappear from disk.
func TestLegacyAdminTokenIsNotAccepted(t *testing.T) {
	dir := t.TempDir()
	const legacy = "0123456789abcdef0123456789abcdef0123456789abcdef"
	state := `{"admin_token":"` + legacy + `","clients":{},"tokens":{}}`
	if err := os.WriteFile(filepath.Join(dir, "mcp-state.json"), []byte(state), 0600); err != nil {
		t.Fatal(err)
	}
	app := newApp(dir, "http://127.0.0.1:1/rpc", "secret")
	srv := httptest.NewServer(app)
	defer srv.Close()

	if status, _ := postMCP(t, srv, legacy); status != http.StatusUnauthorized {
		t.Errorf("/mcp with the legacy admin token: status %d, want 401", status)
	}
	if _, health := getHealth(t, srv, legacy); len(health) != 2 || health["service"] != "droidpod" {
		t.Errorf("/health with the legacy admin token: %v, want the public answer", health)
	}
	raw, _ := os.ReadFile(filepath.Join(dir, "mcp-state.json"))
	if strings.Contains(string(raw), "admin_token") || strings.Contains(string(raw), legacy) {
		t.Errorf("state file still holds the admin token:\n%s", raw)
	}
}

func TestPauseBlocksAccessUntilResumed(t *testing.T) {
	bridgeCalls := 0
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		bridgeCalls++
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "result": map[string]any{"model": "M2102J20SG"}})
	})
	defer bridge.Close()
	app := newApp(t.TempDir(), bridge.URL, "secret")
	app.pairingCode = func() (string, error) { return testCode, nil }
	srv := httptest.NewServer(app)
	defer srv.Close()
	ctl := newControlServer(t, app)

	clientID := registerClient(t, srv, testRedirect)
	access, refresh := issueToken(t, srv, clientID)
	pendingCode := approve(t, srv, clientID)

	if status, out := control(t, ctl, "secret", "POST", "/control/pause", `{}`); status != http.StatusBadRequest || app.isPaused() {
		t.Fatalf("pause without a value: status %d body %v, want 400 and no change", status, out)
	}
	status, out := control(t, ctl, "secret", "POST", "/control/pause", `{"paused":true}`)
	if status != http.StatusOK || out["ok"] != true || out["paused"] != true {
		t.Fatalf("pause: status %d body %v", status, out)
	}
	if _, st := control(t, ctl, "secret", "GET", "/control/status", ""); st["paused"] != true || st["client_count"] != float64(1) {
		t.Fatalf("status while paused: %v", st)
	}

	bridgeCalls = 0
	status, body := postMCP(t, srv, access)
	if status != http.StatusServiceUnavailable || body["error"] != "server_paused" || body["message"] != "DroidPod is paused on the device." {
		t.Errorf("/mcp while paused: status %d body %v, want 503 server_paused", status, body)
	}
	if status, _ := postMCP(t, srv, ""); status != http.StatusUnauthorized {
		t.Errorf("/mcp without a token while paused: status %d, want 401", status)
	}
	if _, health := getHealth(t, srv, access); health["phone"] != nil || health["paused"] != true {
		t.Errorf("authenticated /health while paused: %v", health)
	}
	if _, health := getHealth(t, srv, ""); health["ok"] != true || health["paused"] != nil {
		t.Errorf("public /health while paused: %v", health)
	}
	if bridgeCalls != 0 {
		t.Errorf("%d requests reached the phone bridge while paused", bridgeCalls)
	}

	// No new authorizations, by GET or POST, even with the right code.
	q := authorizeForm(clientID, "")
	q.Del("pairing_code")
	resp, err := http.Get(srv.URL + "/oauth/authorize?" + q.Encode())
	if err != nil {
		t.Fatal(err)
	}
	page, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != http.StatusServiceUnavailable || !strings.Contains(string(page), "DroidPod is currently paused on the phone.") {
		t.Errorf("GET /oauth/authorize while paused: status %d\n%s", resp.StatusCode, page)
	}
	if strings.Contains(string(page), `name="pairing_code"`) {
		t.Error("the paused page must not offer the pairing form")
	}
	presp, pbody := postAuthorize(t, srv, authorizeForm(clientID, testCode))
	if presp.StatusCode != http.StatusServiceUnavailable || presp.Header.Get("Location") != "" ||
		!strings.Contains(pbody, "DroidPod is currently paused on the phone.") {
		t.Errorf("POST /oauth/authorize while paused: status %d, want 503 without a redirect", presp.StatusCode)
	}
	for name, form := range map[string]url.Values{
		"refresh": {"grant_type": {"refresh_token"}, "refresh_token": {refresh}},
		"code":    {"grant_type": {"authorization_code"}, "code": {pendingCode}, "code_verifier": {testVerifier}, "client_id": {clientID}},
	} {
		if code, out := exchange(t, srv, form); code != http.StatusServiceUnavailable || out["error"] != "temporarily_unavailable" {
			t.Errorf("token (%s) while paused: status %d body %v, want 503", name, code, out)
		}
	}

	status, out = control(t, ctl, "secret", "POST", "/control/pause", `{"paused":false}`)
	if status != http.StatusOK || out["paused"] != false {
		t.Fatalf("resume: status %d body %v", status, out)
	}
	if status, _ := postMCP(t, srv, access); status != http.StatusOK {
		t.Errorf("/mcp after resume: status %d, want 200", status)
	}
	// Nothing was consumed while paused: the pending code still redeems.
	if code, _ := exchange(t, srv, url.Values{
		"grant_type": {"authorization_code"}, "code": {pendingCode}, "code_verifier": {testVerifier}, "client_id": {clientID},
	}); code != http.StatusOK {
		t.Errorf("pending code after resume: status %d, want 200", code)
	}
}

// The app can see a pairing lockout and lift it; nothing else can.
func TestPairingLockIsReportedAndCanBeLifted(t *testing.T) {
	app, clock, srv := newTestApp(t)
	ctl := newControlServer(t, app)
	clientID := registerClient(t, srv, testRedirect)

	pairing := func() map[string]any {
		t.Helper()
		status, body := control(t, ctl, "secret", "GET", "/control/status", "")
		if status != http.StatusOK {
			t.Fatalf("status: %d", status)
		}
		p, _ := body["pairing"].(map[string]any)
		if p == nil {
			t.Fatalf("no pairing state in %v", body)
		}
		return p
	}
	if p := pairing(); p["failures"] != float64(0) || p["locked_for_ms"] != float64(0) {
		t.Fatalf("fresh state: %v", p)
	}
	for i := 0; i < pairingFreeAttempts; i++ {
		postAuthorize(t, srv, authorizeForm(clientID, "000000"))
	}
	p := pairing()
	if p["failures"] != float64(pairingFreeAttempts) || p["locked_for_ms"] != float64(pairingBaseLockout.Milliseconds()) {
		t.Fatalf("after %d wrong codes: %v", pairingFreeAttempts, p)
	}
	if resp, _ := postAuthorize(t, srv, authorizeForm(clientID, testCode)); resp.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("right code while locked: status %d, want 429", resp.StatusCode)
	}

	// The unlock is a control call: the public listener has no such route,
	// and the control listener refuses it without the link secret.
	if resp, err := http.Post(srv.URL+"/control/pairing_unlock", "application/json", strings.NewReader("{}")); err != nil {
		t.Fatal(err)
	} else {
		resp.Body.Close()
		if resp.StatusCode != http.StatusNotFound {
			t.Fatalf("unlock on the public listener: status %d, want 404", resp.StatusCode)
		}
	}
	if status, _ := control(t, ctl, "wrong-secret", "POST", "/control/pairing_unlock", "{}"); status != http.StatusUnauthorized {
		t.Fatalf("unlock with another secret: status %d, want 401", status)
	}
	if status, _ := control(t, ctl, "secret", "GET", "/control/pairing_unlock", ""); status != http.StatusMethodNotAllowed {
		t.Fatalf("unlock by GET: status %d, want 405", status)
	}
	if p := pairing(); p["locked_for_ms"] == float64(0) {
		t.Fatal("a refused unlock lifted the lock")
	}

	status, body := control(t, ctl, "secret", "POST", "/control/pairing_unlock", "{}")
	if status != http.StatusOK || body["ok"] != true || body["cleared_failures"] != float64(pairingFreeAttempts) {
		t.Fatalf("unlock: %d %v", status, body)
	}
	if p := pairing(); p["failures"] != float64(0) || p["locked_for_ms"] != float64(0) {
		t.Fatalf("after unlock: %v", p)
	}
	if app.state.Pairing != nil {
		t.Fatalf("the stored lockout was kept: %+v", app.state.Pairing)
	}
	// After the unlock the free attempts are back, and the right code pairs.
	if resp, _ := postAuthorize(t, srv, authorizeForm(clientID, "000000")); resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("wrong code after unlock: status %d, want 401 (not locked)", resp.StatusCode)
	}
	if resp, body := postAuthorize(t, srv, authorizeForm(clientID, testCode)); resp.StatusCode != http.StatusFound {
		t.Fatalf("right code after unlock: status %d %s", resp.StatusCode, body)
	}

	// A count old enough to be reset on the next attempt is not shown.
	postAuthorize(t, srv, authorizeForm(clientID, "000000"))
	clock.t = clock.t.Add(pairingFailureDecay + time.Minute)
	if p := pairing(); p["failures"] != float64(0) {
		t.Fatalf("a decayed count is still reported: %v", p)
	}
}
