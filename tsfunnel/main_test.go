package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

const (
	testCode     = "482913"
	testRedirect = "https://client.example/callback"
	testVerifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
)

type fakeClock struct{ t time.Time }

func (c *fakeClock) now() time.Time { return c.t }

// newTestApp returns an App whose pairing code and clock are under the
// test's control, served over a real HTTP listener.
func newTestApp(t *testing.T) (*App, *fakeClock, *httptest.Server) {
	t.Helper()
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	app.now = clock.now
	app.pairingCode = func() (string, error) { return testCode, nil }
	srv := httptest.NewServer(app)
	t.Cleanup(srv.Close)
	return app, clock, srv
}

// noRedirect lets tests inspect the 302 the authorize endpoint answers with.
var noRedirect = &http.Client{
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

func registerClient(t *testing.T, srv *httptest.Server, redirects ...string) string {
	t.Helper()
	body, _ := json.Marshal(map[string]any{
		"client_name":                "Test Client",
		"redirect_uris":              redirects,
		"token_endpoint_auth_method": "none",
	})
	resp, err := http.Post(srv.URL+"/oauth/register", "application/json", strings.NewReader(string(body)))
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("register: status %d", resp.StatusCode)
	}
	var out struct {
		ClientID string `json:"client_id"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil || out.ClientID == "" {
		t.Fatalf("register: no client_id (err=%v)", err)
	}
	return out.ClientID
}

func authorizeForm(clientID, pairingCode string) url.Values {
	return url.Values{
		"client_id":             {clientID},
		"redirect_uri":          {testRedirect},
		"state":                 {"state-xyz"},
		"code_challenge":        {sha256B64(testVerifier)},
		"code_challenge_method": {"S256"},
		"scope":                 {"phone:read phone:control"},
		"pairing_code":          {pairingCode},
	}
}

func postAuthorize(t *testing.T, srv *httptest.Server, form url.Values) (*http.Response, string) {
	t.Helper()
	resp, err := noRedirect.PostForm(srv.URL+"/oauth/authorize", form)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	return resp, string(body)
}

// approve runs a successful consent and returns the issued authorization code.
func approve(t *testing.T, srv *httptest.Server, clientID string) string {
	t.Helper()
	resp, body := postAuthorize(t, srv, authorizeForm(clientID, testCode))
	if resp.StatusCode != http.StatusFound {
		t.Fatalf("approve: status %d, body %s", resp.StatusCode, body)
	}
	loc, err := url.Parse(resp.Header.Get("Location"))
	if err != nil {
		t.Fatal(err)
	}
	if got := loc.Scheme + "://" + loc.Host + loc.Path; got != testRedirect {
		t.Fatalf("redirected to %q, want %q", got, testRedirect)
	}
	if got := loc.Query().Get("state"); got != "state-xyz" {
		t.Fatalf("state = %q, want it echoed back", got)
	}
	code := loc.Query().Get("code")
	if code == "" {
		t.Fatal("no authorization code in redirect")
	}
	return code
}

func exchange(t *testing.T, srv *httptest.Server, form url.Values) (int, map[string]any) {
	t.Helper()
	resp, err := http.PostForm(srv.URL+"/oauth/token", form)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&out)
	return resp.StatusCode, out
}

func TestAuthorizeGetShowsPairingForm(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)

	q := authorizeForm(clientID, "")
	q.Del("pairing_code")
	q.Set("response_type", "code")
	resp, err := http.Get(srv.URL + "/oauth/authorize?" + q.Encode())
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	page := string(body)

	if resp.StatusCode != http.StatusOK {
		t.Fatalf("status %d", resp.StatusCode)
	}
	for _, want := range []string{`name="pairing_code"`, "Test Client", `value="state-xyz"`, `value="` + sha256B64(testVerifier) + `"`} {
		if !strings.Contains(page, want) {
			t.Errorf("consent page is missing %q", want)
		}
	}
	if strings.Contains(page, testCode) {
		t.Error("consent page must not reveal the pairing code")
	}
}

func TestAuthorizeValidPairingCode(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	approve(t, srv, clientID)

	// The spaced form shown in the app ("482 913") is accepted too.
	resp, body := postAuthorize(t, srv, authorizeForm(clientID, "482 913"))
	if resp.StatusCode != http.StatusFound {
		t.Fatalf("spaced code: status %d, body %s", resp.StatusCode, body)
	}
}

func TestAuthorizeInvalidPairingCode(t *testing.T) {
	app, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)

	for _, bad := range []string{"000000", "", "48291", "4829130", "abcdef"} {
		resp, body := postAuthorize(t, srv, authorizeForm(clientID, bad))
		if resp.StatusCode == http.StatusFound || resp.Header.Get("Location") != "" {
			t.Fatalf("code %q: got a redirect, want an error page", bad)
		}
		if resp.StatusCode != http.StatusUnauthorized {
			t.Fatalf("code %q: status %d, want 401", bad, resp.StatusCode)
		}
		// The form keeps the original request so the user can simply retry.
		for _, want := range []string{"does not match", `value="state-xyz"`, `value="` + testRedirect + `"`, `value="` + sha256B64(testVerifier) + `"`} {
			if !strings.Contains(body, want) {
				t.Errorf("code %q: error page is missing %q", bad, want)
			}
		}
		app.mu.Lock()
		issued := len(app.authCodes)
		app.pairFailures = 0 // keep this test clear of the lockout
		app.mu.Unlock()
		if issued != 0 {
			t.Fatalf("code %q: an authorization code was issued", bad)
		}
	}
}

func TestAuthorizeRateLimit(t *testing.T) {
	_, clock, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)

	for i := 1; i < pairingFreeAttempts; i++ {
		if resp, _ := postAuthorize(t, srv, authorizeForm(clientID, "000000")); resp.StatusCode != http.StatusUnauthorized {
			t.Fatalf("attempt %d: status %d, want 401", i, resp.StatusCode)
		}
	}
	resp, body := postAuthorize(t, srv, authorizeForm(clientID, "000000"))
	if resp.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("attempt %d: status %d, want 429", pairingFreeAttempts, resp.StatusCode)
	}
	if resp.Header.Get("Retry-After") == "" || !strings.Contains(body, "try again in 30 seconds") {
		t.Error("lockout response should carry Retry-After and explain the wait")
	}

	// While locked out, even the correct code is refused.
	if resp, _ := postAuthorize(t, srv, authorizeForm(clientID, testCode)); resp.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("correct code during lockout: status %d, want 429", resp.StatusCode)
	}

	// The next failure after the lockout expires locks for twice as long.
	clock.t = clock.t.Add(pairingBaseLockout + time.Second)
	if resp, _ := postAuthorize(t, srv, authorizeForm(clientID, "000000")); resp.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("failure after lockout: status %d, want 429", resp.StatusCode)
	}
	clock.t = clock.t.Add(pairingBaseLockout + time.Second)
	if resp, _ := postAuthorize(t, srv, authorizeForm(clientID, testCode)); resp.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("lockout should have doubled: status %d, want 429", resp.StatusCode)
	}

	clock.t = clock.t.Add(pairingBaseLockout)
	approve(t, srv, clientID)

	// A success clears the failure count.
	if resp, _ := postAuthorize(t, srv, authorizeForm(clientID, "000000")); resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("first failure after success: status %d, want 401", resp.StatusCode)
	}
}

func TestAuthorizeFailsClosedWithoutPhoneCode(t *testing.T) {
	// newApp's default lookup asks the phone bridge, which is not running here.
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")
	srv := httptest.NewServer(app)
	defer srv.Close()
	clientID := registerClient(t, srv, testRedirect)

	resp, _ := postAuthorize(t, srv, authorizeForm(clientID, testCode))
	if resp.StatusCode != http.StatusServiceUnavailable {
		t.Fatalf("status %d, want 503", resp.StatusCode)
	}
}

func TestPairingCodeFetchedFromPhoneBridge(t *testing.T) {
	code := "111111"
	bridge := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("X-Local-Secret") != "secret" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "result": map[string]any{"code": code}})
	}))
	defer bridge.Close()

	app := newApp(t.TempDir(), bridge.URL, "secret")
	srv := httptest.NewServer(app)
	defer srv.Close()
	clientID := registerClient(t, srv, testRedirect)

	if resp, _ := postAuthorize(t, srv, authorizeForm(clientID, "111111")); resp.StatusCode != http.StatusFound {
		t.Fatalf("current code: status %d, want 302", resp.StatusCode)
	}
	// Regenerating in the app invalidates the old code on the next request.
	code = "222222"
	if resp, _ := postAuthorize(t, srv, authorizeForm(clientID, "111111")); resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("old code after rotation: status %d, want 401", resp.StatusCode)
	}
	if resp, _ := postAuthorize(t, srv, authorizeForm(clientID, "222222")); resp.StatusCode != http.StatusFound {
		t.Fatalf("new code after rotation: status %d, want 302", resp.StatusCode)
	}
}

func TestAuthorizeRejectsUnknownClientAndRedirect(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)

	form := authorizeForm("client_unknown", testCode)
	if resp, _ := postAuthorize(t, srv, form); resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("unknown client: status %d, want 400", resp.StatusCode)
	}

	form = authorizeForm(clientID, testCode)
	form.Set("redirect_uri", "https://attacker.example/callback")
	resp, _ := postAuthorize(t, srv, form)
	if resp.StatusCode != http.StatusBadRequest || resp.Header.Get("Location") != "" {
		t.Fatalf("unregistered redirect: status %d, want 400 without redirect", resp.StatusCode)
	}
}

func TestLoopbackRedirectMatchesAnyPort(t *testing.T) {
	c := OAuthClient{RedirectURIs: []string{"http://127.0.0.1:5000/callback"}}
	for uri, want := range map[string]bool{
		"http://127.0.0.1:5000/callback":  true,
		"http://127.0.0.1:61234/callback": true,
		"http://127.0.0.1:61234/other":    false,
		"http://evil.example/callback":    false,
		"https://127.0.0.1:5000/callback": false,
	} {
		if got := redirectAllowed(c, uri); got != want {
			t.Errorf("redirectAllowed(%q) = %v, want %v", uri, got, want)
		}
	}
}

func TestRegisterRejectsBadRedirectURIs(t *testing.T) {
	_, _, srv := newTestApp(t)
	for _, uris := range [][]string{nil, {"javascript:alert(1)"}, {"/relative"}} {
		body, _ := json.Marshal(map[string]any{"client_name": "x", "redirect_uris": uris})
		resp, err := http.Post(srv.URL+"/oauth/register", "application/json", strings.NewReader(string(body)))
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusBadRequest {
			t.Errorf("redirect_uris %v: status %d, want 400", uris, resp.StatusCode)
		}
	}
}

func TestPKCES256TokenFlow(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)

	tokenForm := func(code, verifier string) url.Values {
		return url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {code},
			"code_verifier": {verifier},
			"client_id":     {clientID},
			"redirect_uri":  {testRedirect},
		}
	}

	// A wrong verifier is refused, and the code is spent by the attempt.
	code := approve(t, srv, clientID)
	if status, out := exchange(t, srv, tokenForm(code, "wrong-verifier")); status != http.StatusBadRequest || out["error"] != "invalid_grant" {
		t.Fatalf("wrong verifier: status %d, body %v", status, out)
	}
	if status, _ := exchange(t, srv, tokenForm(code, testVerifier)); status != http.StatusBadRequest {
		t.Fatalf("reused code: status %d, want 400", status)
	}

	// A code issued to one client cannot be redeemed as another.
	code = approve(t, srv, clientID)
	other := tokenForm(code, testVerifier)
	other.Set("client_id", "client_other")
	if status, _ := exchange(t, srv, other); status != http.StatusBadRequest {
		t.Fatalf("other client: status %d, want 400", status)
	}

	code = approve(t, srv, clientID)
	status, out := exchange(t, srv, tokenForm(code, testVerifier))
	if status != http.StatusOK {
		t.Fatalf("token exchange: status %d, body %v", status, out)
	}
	access, _ := out["access_token"].(string)
	refresh, _ := out["refresh_token"].(string)
	if access == "" || refresh == "" || out["token_type"] != "Bearer" {
		t.Fatalf("token response incomplete: %v", out)
	}

	callMCP := func(token string) int {
		req, _ := http.NewRequest("POST", srv.URL+"/mcp", strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"tools/list"}`))
		req.Header.Set("Content-Type", "application/json")
		if token != "" {
			req.Header.Set("Authorization", "Bearer "+token)
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		return resp.StatusCode
	}
	if got := callMCP(""); got != http.StatusUnauthorized {
		t.Fatalf("/mcp without token: status %d, want 401", got)
	}
	if got := callMCP(access); got != http.StatusOK {
		t.Fatalf("/mcp with access token: status %d, want 200", got)
	}

	status, out = exchange(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh}})
	refreshed, _ := out["access_token"].(string)
	if status != http.StatusOK || refreshed == "" {
		t.Fatalf("refresh: status %d, body %v", status, out)
	}
	if got := callMCP(refreshed); got != http.StatusOK {
		t.Fatalf("/mcp with refreshed token: status %d, want 200", got)
	}
}

func TestHealthRequiresAuthForPhoneStatus(t *testing.T) {
	bridge := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"ok":     true,
			"result": map[string]any{"model": "M2102J20SG", "foreground_package": "com.example.chat"},
		})
	}))
	defer bridge.Close()

	app := newApp(t.TempDir(), bridge.URL, "secret")
	app.pairingCode = func() (string, error) { return testCode, nil }
	srv := httptest.NewServer(app)
	defer srv.Close()

	for _, path := range []string{"/", "/health"} {
		resp, err := http.Get(srv.URL + path)
		if err != nil {
			t.Fatal(err)
		}
		var out map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&out)
		resp.Body.Close()
		if resp.StatusCode != http.StatusOK || out["ok"] != true || out["service"] != "droidpod" {
			t.Fatalf("unauthenticated %s: status %d body %v", path, resp.StatusCode, out)
		}
		if _, leaked := out["phone"]; leaked {
			t.Fatalf("unauthenticated %s leaked phone info: %v", path, out)
		}
		if _, leaked := out["bridgeError"]; leaked {
			t.Fatalf("unauthenticated %s leaked bridgeError: %v", path, out)
		}
	}

	// A made-up token is as good as none.
	if status, out := getHealth(t, srv, "at_not-a-real-token"); status != http.StatusOK || out["phone"] != nil {
		t.Fatalf("/health with a bogus token: status %d body %v", status, out)
	}

	// Only a token issued through the pairing-code flow unlocks the status.
	access, _ := issueToken(t, srv, registerClient(t, srv, testRedirect))
	status, authed := getHealth(t, srv, access)
	if status != http.StatusOK || authed["bridgeReady"] != true {
		t.Fatalf("authenticated /health: status %d body %v", status, authed)
	}
	phone, _ := authed["phone"].(map[string]any)
	if phone["model"] != "M2102J20SG" {
		t.Fatalf("authenticated /health missing phone status: %v", authed)
	}
}

func getHealth(t *testing.T, srv *httptest.Server, token string) (int, map[string]any) {
	t.Helper()
	req, _ := http.NewRequest("GET", srv.URL+"/health", nil)
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&out)
	return resp.StatusCode, out
}

// issueToken runs the whole pairing-code flow for clientID and returns the
// access and refresh tokens it ends with.
func issueToken(t *testing.T, srv *httptest.Server, clientID string) (access, refresh string) {
	t.Helper()
	code := approve(t, srv, clientID)
	status, out := exchange(t, srv, url.Values{
		"grant_type":    {"authorization_code"},
		"code":          {code},
		"code_verifier": {testVerifier},
		"client_id":     {clientID},
		"redirect_uri":  {testRedirect},
	})
	access, _ = out["access_token"].(string)
	refresh, _ = out["refresh_token"].(string)
	if status != http.StatusOK || access == "" || refresh == "" {
		t.Fatalf("token exchange: status %d, body %v", status, out)
	}
	return access, refresh
}

// postMCP sends tools/list with the given bearer token.
func postMCP(t *testing.T, srv *httptest.Server, token string) (int, map[string]any) {
	t.Helper()
	req, _ := http.NewRequest("POST", srv.URL+"/mcp", strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"tools/list"}`))
	req.Header.Set("Content-Type", "application/json")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&out)
	return resp.StatusCode, out
}

func hasHangul(s string) bool {
	for _, r := range s {
		if (r >= 0xAC00 && r <= 0xD7A3) || (r >= 0x1100 && r <= 0x11FF) || (r >= 0x3130 && r <= 0x318F) {
			return true
		}
	}
	return false
}

// Every page the consent endpoint can answer with is English.
func TestConsentPagesAreEnglish(t *testing.T) {
	app, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)

	get := func(form url.Values) string {
		t.Helper()
		form.Del("pairing_code")
		resp, err := http.Get(srv.URL + "/oauth/authorize?" + form.Encode())
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		body, _ := io.ReadAll(resp.Body)
		return string(body)
	}
	_, mismatch := postAuthorize(t, srv, authorizeForm(clientID, "000000"))
	badRedirect := authorizeForm(clientID, "")
	badRedirect.Set("redirect_uri", "https://attacker.example/callback")

	pages := map[string]string{
		"consent":       get(authorizeForm(clientID, "")),
		"mismatch":      mismatch,
		"unknownClient": get(authorizeForm("client_unknown", "")),
		"badRedirect":   get(badRedirect),
	}
	app.pairingCode = func() (string, error) { return "", io.ErrUnexpectedEOF }
	_, pages["unavailable"] = postAuthorize(t, srv, authorizeForm(clientID, testCode))
	app.pairingCode = func() (string, error) { return testCode, nil }
	for i := 0; i < pairingFreeAttempts; i++ {
		_, pages["locked"] = postAuthorize(t, srv, authorizeForm(clientID, "000000"))
	}
	app.setPaused(true)
	pages["paused"] = get(authorizeForm(clientID, ""))

	for name, page := range pages {
		if !strings.Contains(page, `<html lang="en">`) {
			t.Errorf("%s page is not marked as English", name)
		}
		if hasHangul(page) {
			t.Errorf("%s page still has Korean text:\n%s", name, page)
		}
	}
	for name, want := range map[string]string{
		"consent":       "Approve and connect",
		"mismatch":      "does not match",
		"unknownClient": "not registered",
		"badRedirect":   "did not register",
		"unavailable":   "did not provide its pairing code",
		"locked":        "Too many incorrect codes",
		"paused":        "DroidPod is currently paused on the phone.",
	} {
		if !strings.Contains(pages[name], want) {
			t.Errorf("%s page is missing %q", name, want)
		}
	}
}

func TestFormatWait(t *testing.T) {
	for d, want := range map[time.Duration]string{
		400 * time.Millisecond:   "1 second",
		30 * time.Second:         "30 seconds",
		59500 * time.Millisecond: "1 minute",
		61 * time.Second:         "2 minutes",
		15 * time.Minute:         "15 minutes",
	} {
		if got := formatWait(d); got != want {
			t.Errorf("formatWait(%v) = %q, want %q", d, got, want)
		}
	}
}
