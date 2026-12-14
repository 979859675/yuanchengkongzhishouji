package main

import (
	"encoding/json"
	"fmt"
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
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "result": map[string]any{"code": code}})
	})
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

func TestMetadataAdvertisesOnlyS256(t *testing.T) {
	_, _, srv := newTestApp(t)
	for _, path := range []string{"/.well-known/oauth-authorization-server", "/.well-known/openid-configuration"} {
		resp, err := http.Get(srv.URL + path)
		if err != nil {
			t.Fatal(err)
		}
		var meta map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&meta)
		resp.Body.Close()
		methods, _ := meta["code_challenge_methods_supported"].([]any)
		if len(methods) != 1 || methods[0] != "S256" {
			t.Errorf("%s: code_challenge_methods_supported = %v, want [S256]", path, meta["code_challenge_methods_supported"])
		}
	}
}

// Authorization without PKCE S256 is refused before the pairing form is
// shown and before a pairing code is looked at.
func TestAuthorizeRequiresPKCES256(t *testing.T) {
	app, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	challenge := sha256B64(testVerifier)

	type params struct{ challenge, method string }
	bad := map[string]params{
		"no challenge":             {"", "S256"},
		"no challenge, no method":  {"", ""},
		"plain":                    {challenge, "plain"},
		"plain verifier":           {testVerifier, "plain"},
		"method left out":          {challenge, ""},
		"lower-case method":        {challenge, "s256"},
		"unknown method":           {challenge, "S512"},
		"challenge too short":      {challenge[:42], "S256"},
		"challenge too long":       {challenge + "A", "S256"},
		"challenge padded":         {challenge[:42] + "=", "S256"},
		"challenge not base64url":  {challenge[:42] + "+", "S256"},
		"challenge with separator": {challenge[:21] + " " + challenge[22:], "S256"},
	}
	for name, p := range bad {
		form := authorizeForm(clientID, testCode)
		form.Set("code_challenge", p.challenge)
		form.Set("code_challenge_method", p.method)
		if p.challenge == "" {
			form.Del("code_challenge")
		}
		if p.method == "" {
			form.Del("code_challenge_method")
		}

		presp, pbody := postAuthorize(t, srv, form)
		if presp.StatusCode != http.StatusBadRequest || presp.Header.Get("Location") != "" {
			t.Errorf("POST %s: status %d location %q, want 400 without a redirect", name, presp.StatusCode, presp.Header.Get("Location"))
		}

		form.Del("pairing_code")
		resp, err := http.Get(srv.URL + "/oauth/authorize?" + form.Encode())
		if err != nil {
			t.Fatal(err)
		}
		raw, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if resp.StatusCode != http.StatusBadRequest {
			t.Errorf("GET %s: status %d, want 400", name, resp.StatusCode)
		}
		for label, page := range map[string]string{"GET": string(raw), "POST": pbody} {
			if !strings.Contains(page, "S256") || !strings.Contains(page, "This connection was not approved") {
				t.Errorf("%s %s: the page does not explain the PKCE requirement:\n%s", label, name, page)
			}
			if strings.Contains(page, `name="pairing_code"`) {
				t.Errorf("%s %s: the rejected request still offers the pairing form", label, name)
			}
		}
	}
	app.mu.Lock()
	issued, failures := len(app.authCodes), app.pairFailures
	app.mu.Unlock()
	if issued != 0 {
		t.Errorf("%d authorization codes were issued without PKCE S256", issued)
	}
	if failures != 0 {
		t.Errorf("a PKCE rejection counted as %d pairing failures", failures)
	}

	// The same request with a proper S256 challenge goes through.
	approve(t, srv, clientID)
}

func TestTokenRequiresCodeVerifier(t *testing.T) {
	app, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	challenge := sha256B64(testVerifier)

	tokenForm := func(code string) url.Values {
		return url.Values{"grant_type": {"authorization_code"}, "code": {code}, "client_id": {clientID}, "redirect_uri": {testRedirect}}
	}
	for name, verifier := range map[string]string{
		"missing verifier":         "",
		"wrong verifier":           "not-the-verifier-not-the-verifier-not-the-verifier",
		"the challenge (as plain)": challenge,
	} {
		form := tokenForm(approve(t, srv, clientID))
		if verifier != "" {
			form.Set("code_verifier", verifier)
		}
		status, out := exchange(t, srv, form)
		if status != http.StatusBadRequest || out["error"] != "invalid_grant" || out["access_token"] != nil {
			t.Errorf("%s: status %d body %v, want 400 invalid_grant", name, status, out)
		}
	}

	// A code that somehow carries no challenge redeems with nothing at all:
	// not with an empty verifier, and not with any other.
	for _, verifier := range []string{"", testVerifier} {
		app.mu.Lock()
		app.authCodes["code-without-challenge"] = AuthCodeRecord{
			ClientID: clientID, RedirectURI: testRedirect, Scope: "phone:read",
			ExpiresAt: app.now().Add(time.Minute).UnixMilli(),
		}
		app.mu.Unlock()
		form := tokenForm("code-without-challenge")
		if verifier != "" {
			form.Set("code_verifier", verifier)
		}
		if status, out := exchange(t, srv, form); status != http.StatusBadRequest || out["access_token"] != nil {
			t.Errorf("code without a challenge, verifier %q: status %d body %v, want 400", verifier, status, out)
		}
	}
	app.mu.Lock()
	tokens := len(app.state.Tokens)
	app.mu.Unlock()
	if tokens != 0 {
		t.Fatalf("%d tokens were issued without a valid verifier", tokens)
	}

	form := tokenForm(approve(t, srv, clientID))
	form.Set("code_verifier", testVerifier)
	if status, out := exchange(t, srv, form); status != http.StatusOK || out["access_token"] == nil {
		t.Errorf("valid S256 verifier: status %d body %v, want a token", status, out)
	}
}

func countClients(app *App) (total, unlinked int) {
	app.mu.Lock()
	defer app.mu.Unlock()
	linked := app.connectedLocked()
	for id := range app.state.Clients {
		if !linked[id] {
			unlinked++
		}
	}
	return len(app.state.Clients), unlinked
}

func hasClient(app *App, id string) bool {
	app.mu.Lock()
	defer app.mu.Unlock()
	_, ok := app.state.Clients[id]
	return ok
}

// Registration is open to anyone, so registrations that never pair are
// capped by dropping the oldest. Paired clients are never the ones dropped.
func TestRegisterPrunesOldestUnlinkedClients(t *testing.T) {
	app, clock, srv := newTestApp(t)

	paired := registerClient(t, srv, testRedirect)
	access, refresh := issueToken(t, srv, paired)
	clock.t = clock.t.Add(time.Second)
	// In the middle of pairing: approved, token not fetched yet.
	pending := registerClient(t, srv, testRedirect)
	pendingCode := approve(t, srv, pending)

	var flood []string
	for i := 0; i < maxUnlinkedClients+15; i++ {
		clock.t = clock.t.Add(time.Second)
		id := registerClient(t, srv, testRedirect)
		flood = append(flood, id)
		if !hasClient(app, id) {
			t.Fatalf("registration %d was pruned as soon as it was made", i)
		}
		if _, unlinked := countClients(app); unlinked > maxUnlinkedClients+1 {
			t.Fatalf("after %d registrations %d unlinked clients are stored", i+1, unlinked)
		}
	}

	total, _ := countClients(app)
	if want := maxUnlinkedClients + 2; total != want {
		t.Errorf("%d clients stored, want %d unpaired plus the paired and the pending one", total, want)
	}
	for i, id := range flood {
		if got, want := hasClient(app, id), i >= 15; got != want {
			t.Errorf("registration %d of %d: kept=%v, want %v (oldest go first)", i, len(flood), got, want)
		}
	}
	if !hasClient(app, paired) || !hasClient(app, pending) {
		t.Fatal("a client that paired, or is pairing, was pruned")
	}
	if status, _ := postMCP(t, srv, access); status != http.StatusOK {
		t.Errorf("/mcp with the paired client's token: status %d, want 200", status)
	}
	if status, _ := exchange(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh}}); status != http.StatusOK {
		t.Errorf("refresh for the paired client: status %d, want 200", status)
	}
	if status, _ := exchange(t, srv, url.Values{
		"grant_type": {"authorization_code"}, "code": {pendingCode}, "code_verifier": {testVerifier}, "client_id": {pending},
	}); status != http.StatusOK {
		t.Errorf("the client that was mid-pairing could not finish: status %d", status)
	}

	// The cap holds on disk and across a restart.
	restarted := newApp(filepath.Dir(app.statePath), "http://127.0.0.1:1/rpc", "secret")
	if total, unlinked := countClients(restarted); unlinked != maxUnlinkedClients || total != maxUnlinkedClients+2 {
		t.Errorf("after a restart: %d clients, %d unlinked", total, unlinked)
	}
}

func TestRegisterCapHoldsWithinOneSecond(t *testing.T) {
	// The clock does not move: every registration has the same created_at.
	app, _, srv := newTestApp(t)
	for i := 0; i < maxUnlinkedClients*2; i++ {
		if id := registerClient(t, srv, testRedirect); !hasClient(app, id) {
			t.Fatalf("registration %d was pruned as soon as it was made", i)
		}
	}
	if total, _ := countClients(app); total != maxUnlinkedClients {
		t.Errorf("%d clients stored, want %d", total, maxUnlinkedClients)
	}
}

func TestLoadStatePrunesUnlinkedClients(t *testing.T) {
	dir := t.TempDir()
	state := PersistedState{Clients: map[string]OAuthClient{}, Tokens: map[string]TokenRecord{}}
	for i := 0; i < maxUnlinkedClients+30; i++ {
		id := fmt.Sprintf("client_%03d", i)
		state.Clients[id] = OAuthClient{ClientID: id, ClientName: "Old", RedirectURIs: []string{testRedirect}, CreatedAt: int64(1000 + i)}
	}
	state.Clients["client_paired"] = OAuthClient{ClientID: "client_paired", ClientName: "Paired", RedirectURIs: []string{testRedirect}, CreatedAt: 1}
	state.Tokens["at_live"] = TokenRecord{ClientID: "client_paired", RefreshToken: "rt_live"}
	raw, _ := json.Marshal(state)
	if err := os.WriteFile(filepath.Join(dir, "mcp-state.json"), raw, 0600); err != nil {
		t.Fatal(err)
	}

	app := newApp(dir, "http://127.0.0.1:1/rpc", "secret")
	if total, unlinked := countClients(app); unlinked != maxUnlinkedClients || total != maxUnlinkedClients+1 {
		t.Fatalf("loaded %d clients, %d unlinked; want the cap plus the paired one", total, unlinked)
	}
	if !hasClient(app, "client_paired") {
		t.Error("the paired client, the oldest of all, was pruned")
	}
	if hasClient(app, "client_029") || !hasClient(app, "client_030") {
		t.Error("pruning should drop exactly the 30 oldest unpaired clients")
	}
}

func TestRegisterRejectsOversizedBody(t *testing.T) {
	app, _, srv := newTestApp(t)
	body, _ := json.Marshal(map[string]any{
		"client_name":   strings.Repeat("x", maxRegisterBody),
		"redirect_uris": []string{testRedirect},
	})
	resp, err := http.Post(srv.URL+"/oauth/register", "application/json", strings.NewReader(string(body)))
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if total, _ := countClients(app); resp.StatusCode != http.StatusBadRequest || total != 0 {
		t.Errorf("oversized registration: status %d, %d clients stored; want 400 and none", resp.StatusCode, total)
	}
}

func TestHealthRequiresAuthForPhoneStatus(t *testing.T) {
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"ok":     true,
			"result": map[string]any{"model": "M2102J20SG", "foreground_package": "com.example.chat"},
		})
	})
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
	noPKCE := authorizeForm(clientID, "")
	noPKCE.Del("code_challenge")
	pages["noChallenge"] = get(noPKCE)
	plain := authorizeForm(clientID, "")
	plain.Set("code_challenge_method", "plain")
	pages["plainMethod"] = get(plain)
	short := authorizeForm(clientID, "")
	short.Set("code_challenge", "abc")
	pages["badChallenge"] = get(short)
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
		"noChallenge":   "did not send a PKCE code challenge",
		"plainMethod":   "unsupported PKCE method",
		"badChallenge":  "not a valid S256 value",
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

func TestRegisterRFC7591Metadata(t *testing.T) {
	_, clock, srv := newTestApp(t)
	wantIssued := float64(clock.now().Unix())

	postRegister := func(payload map[string]any) (*http.Response, map[string]any) {
		t.Helper()
		raw, _ := json.Marshal(payload)
		resp, err := http.Post(srv.URL+"/oauth/register", "application/json", strings.NewReader(string(raw)))
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var out map[string]any
		if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
			t.Fatal(err)
		}
		return resp, out
	}

	// Public client: client_id_issued_at is present; client_secret and
	// client_secret_expires_at are omitted.
	resp, pub := postRegister(map[string]any{
		"client_name":                "Muse",
		"redirect_uris":              []string{testRedirect},
		"token_endpoint_auth_method": "none",
	})
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("public register: status %d", resp.StatusCode)
	}
	if got := resp.Header.Get("Cache-Control"); got != "no-store" {
		t.Errorf("public register Cache-Control = %q, want no-store", got)
	}
	if pub["client_id_issued_at"] != wantIssued || pub["created_at"] != wantIssued {
		t.Errorf("public register timestamps = (%v, %v), want %v", pub["client_id_issued_at"], pub["created_at"], wantIssued)
	}
	if _, hasSecret := pub["client_secret"]; hasSecret {
		t.Errorf("public register should not issue client_secret: %v", pub)
	}
	if _, hasExp := pub["client_secret_expires_at"]; hasExp {
		t.Errorf("public register should omit client_secret_expires_at: %v", pub)
	}

	// Confidential client: RFC 7591 §3.2.1 requires client_secret_expires_at
	// whenever client_secret is issued (0 = never expires).
	for _, method := range []string{"client_secret_post", "client_secret_basic"} {
		resp, conf := postRegister(map[string]any{
			"client_name":                "Confidential",
			"redirect_uris":              []string{testRedirect},
			"token_endpoint_auth_method": method,
		})
		if resp.StatusCode != http.StatusCreated {
			t.Fatalf("%s register: status %d", method, resp.StatusCode)
		}
		if got := resp.Header.Get("Cache-Control"); got != "no-store" {
			t.Errorf("%s register Cache-Control = %q, want no-store", method, got)
		}
		if s, _ := conf["client_secret"].(string); s == "" {
			t.Errorf("%s register missing client_secret", method)
		}
		if conf["client_id_issued_at"] != wantIssued {
			t.Errorf("%s register client_id_issued_at = %v, want %v", method, conf["client_id_issued_at"], wantIssued)
		}
		exp, ok := conf["client_secret_expires_at"]
		if !ok || exp != float64(0) {
			t.Errorf("%s register client_secret_expires_at = (%v, ok=%v), want 0", method, exp, ok)
		}
	}
}

func TestOAuthRejectionLogsAreDiagnosticAndSafe(t *testing.T) {
	done := captureOutput(t, "secret")
	app, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)

	// Registration rejections: missing redirects, unsupported redirect URI,
	// and unsupported token_endpoint_auth_method.
	for _, tc := range []struct {
		body      string
		wantError string
	}{
		{`{"client_name":"NoRedirects"}`, "invalid_redirect_uri"},
		{`{"client_name":"BadRedirect","redirect_uris":["javascript:evil-marker-123"]}`, "invalid_redirect_uri"},
		{`{"client_name":"BadMethod","redirect_uris":["https://client.example/callback"],"token_endpoint_auth_method":"private_key_jwt_evil"}`, "invalid_client_metadata"},
	} {
		resp, err := http.Post(srv.URL+"/oauth/register", "application/json", strings.NewReader(tc.body))
		if err != nil {
			t.Fatal(err)
		}
		var out map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&out)
		resp.Body.Close()
		if resp.StatusCode != http.StatusBadRequest || out["error"] != tc.wantError {
			t.Fatalf("bad register %s: status %d error=%v, want 400 %s", tc.body, resp.StatusCode, out["error"], tc.wantError)
		}
	}

	// Authorize rejections: missing client_id, stale DroidPod-format client_id,
	// URL client_id (CIMD), arbitrary caller string with newline, and bad redirect.
	getAuth := func(q url.Values) {
		t.Helper()
		q.Del("pairing_code")
		resp, err := http.Get(srv.URL + "/oauth/authorize?" + q.Encode())
		if err != nil {
			t.Fatal(err)
		}
		_, _ = io.Copy(io.Discard, resp.Body)
		resp.Body.Close()
		if resp.StatusCode != http.StatusBadRequest {
			t.Fatalf("authorize %v: status %d, want 400", q, resp.StatusCode)
		}
	}

	const (
		staleID1 = "client_AAAAAAAAAAAAAAAA"
		staleID2 = "client_BBBBBBBBBBBBBBBB"
	)
	hash1 := tokenHash(staleID1)[len(hashPrefix) : len(hashPrefix)+8]
	hash2 := tokenHash(staleID2)[len(hashPrefix) : len(hashPrefix)+8]

	getAuth(authorizeForm("", ""))
	getAuth(authorizeForm(staleID1, ""))
	getAuth(authorizeForm("https://evil.example/client-metadata.json", ""))
	getAuth(authorizeForm("attacker-raw\nMCP_URL=https://evil.example/mcp", ""))

	badRedirect := authorizeForm(clientID, "")
	badRedirect.Set("redirect_uri", "https://attacker.example/steal-code")
	getAuth(badRedirect)

	// State persistence failure on register and read-only reporting on authorize.
	app.mu.Lock()
	app.stateReadOnly = true
	app.mu.Unlock()
	_ = registerClient(t, srv, testRedirect)
	getAuth(authorizeForm(staleID2, ""))

	logs := strings.Join(done(), "\n")

	for _, want := range []string{
		"[OAuth] Registered client " + clientID + " (auth=none, redirects=1)",
		"[OAuth] Rejected registration: redirect_uris is required",
		"[OAuth] Rejected registration: unsupported redirect_uri",
		"[OAuth] Rejected registration: unsupported token_endpoint_auth_method",
		"[OAuth] Rejected authorization: unknown client (client_id=missing, registered=1, state_read_only=false)",
		"[OAuth] Rejected authorization: unknown client (format=droidpod, hash=" + hash1 + ", registered=1, state_read_only=false)",
		"[OAuth] Rejected authorization: unknown client (format=url, len=41, registered=1, state_read_only=false)",
		"[OAuth] Rejected authorization: unknown client (format=other, len=45, registered=1, state_read_only=false)",
		"[OAuth] Rejected authorization: redirect_uri not registered (client=" + clientID + ", registered_redirects=1, redirect_present=true)",
		"but could not persist state:",
		"[OAuth] Rejected authorization: unknown client (format=droidpod, hash=" + hash2 + ", registered=2, state_read_only=true)",
	} {
		if !strings.Contains(logs, want) {
			t.Errorf("log output missing %q\n--- logs ---\n%s", want, logs)
		}
	}

	// Untrusted caller strings (client_name, unknown client_id, bad redirect,
	// bad auth method) must not be echoed in logs.
	for _, leaked := range []string{
		"Test Client",
		"evil-marker-123",
		"private_key_jwt_evil",
		staleID1,
		staleID2,
		"evil.example",
		"attacker-raw",
		"attacker.example",
		"steal-code",
	} {
		if strings.Contains(logs, leaked) {
			t.Errorf("log output echoed untrusted caller text %q\n--- logs ---\n%s", leaked, logs)
		}
	}
}
