package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func refreshWith(t *testing.T, srv *httptest.Server, refresh string) (int, string, string) {
	t.Helper()
	status, out := exchange(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh}})
	access, _ := out["access_token"].(string)
	next, _ := out["refresh_token"].(string)
	return status, access, next
}

func mcpStatus(t *testing.T, srv *httptest.Server, token string) int {
	t.Helper()
	status, _ := postMCP(t, srv, token)
	return status
}

func TestRefreshTokenRotates(t *testing.T) {
	app, clock, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	access1, refresh1 := issueToken(t, srv, clientID)

	status, access2, refresh2 := refreshWith(t, srv, refresh1)
	if status != http.StatusOK || access2 == "" || refresh2 == "" {
		t.Fatalf("refresh: status %d", status)
	}
	if refresh2 == refresh1 || access2 == access1 {
		t.Fatal("a refresh handed back the same refresh or access token")
	}
	// The earlier access token is left to run out by itself.
	if mcpStatus(t, srv, access1) != http.StatusOK || mcpStatus(t, srv, access2) != http.StatusOK {
		t.Fatal("after a refresh, both the old and the new access token must work")
	}

	// Inside the grace the token that was just used still works: the answer
	// to the first refresh may have been lost on the way.
	clock.t = clock.t.Add(refreshReuseGrace - time.Second)
	status, _, refresh3 := refreshWith(t, srv, refresh1)
	if status != http.StatusOK || refresh3 == refresh1 || refresh3 == refresh2 {
		t.Fatalf("reuse inside the grace: status %d", status)
	}
	// Using it again did not extend the grace.
	clock.t = clock.t.Add(2 * time.Second)
	if status, _, _ := refreshWith(t, srv, refresh1); status != http.StatusBadRequest {
		t.Fatalf("an exchanged refresh token after the grace: status %d, want 400", status)
	}
	// Both tokens handed out for it are good.
	for name, rt := range map[string]string{"first": refresh2, "second": refresh3} {
		if status, _, _ := refreshWith(t, srv, rt); status != http.StatusOK {
			t.Errorf("%s replacement refresh token: status %d", name, status)
		}
	}
	if status, _, _ := refreshWith(t, srv, ""); status != http.StatusBadRequest {
		t.Errorf("empty refresh token: status %d, want 400", status)
	}
	app.mu.Lock()
	defer app.mu.Unlock()
	for _, rec := range app.state.Tokens {
		if rec.RefreshExpiresAt == 0 {
			t.Fatal("a token was stored without a refresh expiry")
		}
	}
}

func TestTokensExpireOnTheAppClock(t *testing.T) {
	app, clock, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	access, refresh := issueToken(t, srv, clientID)

	clock.t = clock.t.Add(accessTokenTTL + time.Minute)
	if got := mcpStatus(t, srv, access); got != http.StatusUnauthorized {
		t.Fatalf("access token past its lifetime: status %d, want 401", got)
	}
	// The refresh token outlives it, and each refresh starts a new 90 days.
	status, access2, refresh2 := refreshWith(t, srv, refresh)
	if status != http.StatusOK || mcpStatus(t, srv, access2) != http.StatusOK {
		t.Fatalf("refresh after the access token expired: status %d", status)
	}
	clock.t = clock.t.Add(refreshTokenTTL - time.Hour)
	status, _, refresh3 := refreshWith(t, srv, refresh2)
	if status != http.StatusOK {
		t.Fatalf("refresh just inside the refresh lifetime: status %d", status)
	}
	// Left alone for longer than that, it is gone, and so is its record.
	clock.t = clock.t.Add(refreshTokenTTL + time.Hour)
	if status, _, _ := refreshWith(t, srv, refresh3); status != http.StatusBadRequest {
		t.Fatalf("refresh token unused past its lifetime: status %d, want 400", status)
	}
	app.mu.Lock()
	app.purgeTokensLocked(app.now())
	left := len(app.state.Tokens)
	app.mu.Unlock()
	if left != 0 {
		t.Fatalf("%d dead token records were kept", left)
	}
	if st := app.controlStatus(); st.ClientCount != 0 {
		t.Fatalf("a client with no working token is still listed as connected: %+v", st.Clients)
	}
}

// Tokens written by a version that never rotated or expired refresh tokens
// keep working after the upgrade, and are brought under the new rules the
// first time they are used.
func TestLegacyTokensKeepWorkingAfterUpgrade(t *testing.T) {
	dir := t.TempDir()
	now := time.Now()
	legacy := map[string]any{
		"clients": map[string]any{
			"client_old": map[string]any{
				"client_id": "client_old", "client_name": "Old Client",
				"redirect_uris": []string{testRedirect}, "created_at": now.Unix(),
			},
		},
		"tokens": map[string]any{
			// Two access tokens that share one refresh token, as the old
			// refresh left them, and one whose access token has expired.
			"at_first":   map[string]any{"client_id": "client_old", "scope": "phone:read phone:control", "refresh_token": "rt_shared", "expires_at": now.Add(time.Hour).UnixMilli()},
			"at_second":  map[string]any{"client_id": "client_old", "scope": "phone:read phone:control", "refresh_token": "rt_shared", "expires_at": now.Add(48 * time.Hour).UnixMilli()},
			"at_expired": map[string]any{"client_id": "client_old", "scope": "phone:read phone:control", "refresh_token": "rt_other", "expires_at": now.Add(-time.Hour).UnixMilli()},
		},
	}
	raw, _ := json.Marshal(legacy)
	if err := os.WriteFile(filepath.Join(dir, "mcp-state.json"), raw, 0600); err != nil {
		t.Fatal(err)
	}
	app := newApp(dir, "http://127.0.0.1:1/rpc", "secret")
	srv := httptest.NewServer(app)
	t.Cleanup(srv.Close)

	if len(app.state.Tokens) != 3 {
		t.Fatalf("%d of 3 legacy records survived loading", len(app.state.Tokens))
	}
	for tok, rec := range app.state.Tokens {
		if rec.RefreshExpiresAt == 0 {
			t.Errorf("%s: no refresh expiry after loading", tok)
		}
	}
	if mcpStatus(t, srv, "at_first") != http.StatusOK || mcpStatus(t, srv, "at_second") != http.StatusOK {
		t.Fatal("legacy access tokens stopped working")
	}
	if mcpStatus(t, srv, "at_expired") != http.StatusUnauthorized {
		t.Fatal("an expired legacy access token works")
	}
	// The refresh token of the expired record still gets the client back in.
	if status, access, _ := refreshWith(t, srv, "rt_other"); status != http.StatusOK || mcpStatus(t, srv, access) != http.StatusOK {
		t.Fatalf("legacy refresh token behind an expired access token: status %d", status)
	}
	status, access, refresh := refreshWith(t, srv, "rt_shared")
	if status != http.StatusOK || refresh == "rt_shared" || mcpStatus(t, srv, access) != http.StatusOK {
		t.Fatalf("legacy refresh: status %d, refresh %q", status, refresh)
	}
	app.mu.Lock()
	for _, tok := range []string{"at_first", "at_second"} {
		if app.state.Tokens[tokenHash(tok)].RefreshRetiredAt == 0 {
			t.Errorf("%s still carries a live copy of the exchanged refresh token", tok)
		}
	}
	app.mu.Unlock()
	if mcpStatus(t, srv, "at_first") != http.StatusOK {
		t.Fatal("a legacy access token was cut off by the refresh")
	}
}

func registerConfidential(t *testing.T, srv *httptest.Server) (id, secret string) {
	t.Helper()
	body := `{"client_name":"Server Client","redirect_uris":["` + testRedirect + `"],"token_endpoint_auth_method":"client_secret_post"}`
	resp, err := http.Post(srv.URL+"/oauth/register", "application/json", strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var out struct {
		ClientID     string `json:"client_id"`
		ClientSecret string `json:"client_secret"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil || out.ClientID == "" || out.ClientSecret == "" {
		t.Fatalf("registration returned no secret (err=%v)", err)
	}
	return out.ClientID, out.ClientSecret
}

func TestClientSecretIsChecked(t *testing.T) {
	app, _, srv := newTestApp(t)
	clientID, secret := registerConfidential(t, srv)
	codeForm := func() url.Values {
		return url.Values{
			"grant_type": {"authorization_code"}, "code": {approve(t, srv, clientID)},
			"code_verifier": {testVerifier}, "client_id": {clientID},
		}
	}

	if status, out := exchange(t, srv, codeForm()); status != http.StatusUnauthorized || out["error"] != "invalid_client" {
		t.Fatalf("code without the secret: %d %v, want 401 invalid_client", status, out)
	}
	wrong := codeForm()
	wrong.Set("client_secret", secret+"x")
	if status, out := exchange(t, srv, wrong); status != http.StatusUnauthorized || out["access_token"] != nil {
		t.Fatalf("code with a wrong secret: %d %v, want 401", status, out)
	}
	right := codeForm()
	right.Set("client_secret", secret)
	status, out := exchange(t, srv, right)
	refresh, _ := out["refresh_token"].(string)
	if status != http.StatusOK || refresh == "" {
		t.Fatalf("code with the secret: %d %v", status, out)
	}

	// The refresh grant asks for it too, in the body or as HTTP Basic.
	if status, _ := exchange(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh}}); status != http.StatusUnauthorized {
		t.Fatalf("refresh without the secret: status %d, want 401", status)
	}
	req, _ := http.NewRequest("POST", srv.URL+"/oauth/token", strings.NewReader(
		url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh}}.Encode()))
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.SetBasicAuth(url.QueryEscape(clientID), url.QueryEscape(secret))
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("refresh with HTTP Basic: status %d", resp.StatusCode)
	}

	// A client registered before the secret was checked was never asked for
	// it: leaving it out still works, sending a wrong one does not.
	app.mu.Lock()
	c := app.state.Clients[clientID]
	c.SecretRequired = false
	app.state.Clients[clientID] = c
	app.mu.Unlock()
	if status, out := exchange(t, srv, codeForm()); status != http.StatusOK {
		t.Fatalf("older client without the secret: %d %v", status, out)
	}
	wrong = codeForm()
	wrong.Set("client_secret", "nope")
	if status, _ := exchange(t, srv, wrong); status != http.StatusUnauthorized {
		t.Fatalf("older client with a wrong secret: status %d, want 401", status)
	}
}

func TestTokenRequestMustMatchTheGrant(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect, "https://client.example/other")
	other := registerClient(t, srv, testRedirect)
	codeForm := func() url.Values {
		return url.Values{
			"grant_type": {"authorization_code"}, "code": {approve(t, srv, clientID)},
			"code_verifier": {testVerifier},
		}
	}

	// redirect_uri: optional, but if sent it is the one the code was issued for.
	mismatch := codeForm()
	mismatch.Set("redirect_uri", "https://client.example/other")
	if status, out := exchange(t, srv, mismatch); status != http.StatusBadRequest || out["error"] != "invalid_grant" {
		t.Fatalf("another registered redirect_uri: %d %v, want 400 invalid_grant", status, out)
	}
	status, out := exchange(t, srv, codeForm())
	refresh, _ := out["refresh_token"].(string)
	if status != http.StatusOK || refresh == "" {
		t.Fatalf("code without redirect_uri or client_id: %d %v", status, out)
	}

	// A refresh token belongs to one client.
	if status, out := exchange(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh}, "client_id": {other}}); status != http.StatusBadRequest || out["access_token"] != nil {
		t.Fatalf("refresh token used by another client: %d %v, want 400", status, out)
	}
	if status, _ := exchange(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh}, "client_id": {clientID}}); status != http.StatusOK {
		t.Fatalf("refresh token used by its own client: status %d", status)
	}
}

func TestTokensPerClientAreBounded(t *testing.T) {
	app, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	otherID := registerClient(t, srv, testRedirect)
	otherAccess, _ := issueToken(t, srv, otherID)

	_, refresh := issueToken(t, srv, clientID)
	var last string
	for i := 0; i < maxTokensPerClient+5; i++ {
		var status int
		status, last, refresh = refreshWith(t, srv, refresh)
		if status != http.StatusOK {
			t.Fatalf("refresh %d: status %d", i, status)
		}
	}
	app.mu.Lock()
	own := 0
	for _, rec := range app.state.Tokens {
		if rec.ClientID == clientID {
			own++
		}
	}
	app.mu.Unlock()
	if own != maxTokensPerClient {
		t.Fatalf("client holds %d token records, want the cap of %d", own, maxTokensPerClient)
	}
	if mcpStatus(t, srv, last) != http.StatusOK || mcpStatus(t, srv, otherAccess) != http.StatusOK {
		t.Fatal("the cap dropped the newest token or another client's")
	}
}
