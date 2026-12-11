package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func readStateFile(t *testing.T, dir string) string {
	t.Helper()
	raw, err := os.ReadFile(filepath.Join(dir, "mcp-state.json"))
	if err != nil {
		t.Fatal(err)
	}
	return string(raw)
}

// Nothing in the state file can be presented to the server: tokens and client
// secrets are stored as hashes, and still work after a restart.
func TestStateFileHoldsNoUsableSecrets(t *testing.T) {
	dir := t.TempDir()
	app := newApp(dir, "http://127.0.0.1:1/rpc", "secret")
	app.pairingCode = func() (string, error) { return testCode, nil }
	srv := httptest.NewServer(app)
	t.Cleanup(srv.Close)

	clientID, secret := registerConfidential(t, srv)
	status, out := exchange(t, srv, url.Values{
		"grant_type": {"authorization_code"}, "code": {approve(t, srv, clientID)},
		"code_verifier": {testVerifier}, "client_id": {clientID}, "client_secret": {secret},
	})
	access, _ := out["access_token"].(string)
	refresh, _ := out["refresh_token"].(string)
	if status != http.StatusOK || access == "" || refresh == "" {
		t.Fatalf("token exchange: %d %v", status, out)
	}

	file := readStateFile(t, dir)
	for name, value := range map[string]string{"access token": access, "refresh token": refresh, "client secret": secret} {
		if strings.Contains(file, value) {
			t.Errorf("the state file contains the %s", name)
		}
	}
	if !strings.Contains(file, hashPrefix) {
		t.Fatalf("the state file holds no hashes:\n%s", file)
	}
	srv.Close()

	restarted := newApp(dir, "http://127.0.0.1:1/rpc", "secret")
	srv2 := httptest.NewServer(restarted)
	t.Cleanup(srv2.Close)
	if got := mcpStatus(t, srv2, access); got != http.StatusOK {
		t.Fatalf("access token after a restart: status %d", got)
	}
	if status, _ := exchange(t, srv2, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh}, "client_secret": {secret}}); status != http.StatusOK {
		t.Fatalf("refresh token after a restart: status %d", status)
	}
	if status, _ := exchange(t, srv2, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh}, "client_secret": {tokenHash(secret)}}); status != http.StatusUnauthorized {
		t.Fatalf("the stored hash was accepted as the client secret: status %d", status)
	}
	if got := mcpStatus(t, srv2, tokenHash(access)); got != http.StatusUnauthorized {
		t.Fatalf("the stored hash was accepted as an access token: status %d", got)
	}
}

// A state file from before hashing is rewritten on load, and everything in
// it keeps working.
func TestLegacyStateFileIsHashedOnLoad(t *testing.T) {
	dir := t.TempDir()
	legacy := `{
	  "clients": {"client_old": {"client_id": "client_old", "client_secret": "s3cret-value", "client_name": "Old",
	    "redirect_uris": ["` + testRedirect + `"], "token_endpoint_auth_method": "client_secret_post", "created_at": 1}},
	  "tokens": {"at_plain": {"client_id": "client_old", "scope": "phone:read phone:control",
	    "refresh_token": "rt_plain", "expires_at": ` + jsonInt(time.Now().Add(time.Hour).UnixMilli()) + `}}
	}`
	if err := os.WriteFile(filepath.Join(dir, "mcp-state.json"), []byte(legacy), 0600); err != nil {
		t.Fatal(err)
	}
	app := newApp(dir, "http://127.0.0.1:1/rpc", "secret")
	srv := httptest.NewServer(app)
	t.Cleanup(srv.Close)

	file := readStateFile(t, dir)
	for _, plain := range []string{"at_plain", "rt_plain", "s3cret-value"} {
		if strings.Contains(file, plain) {
			t.Errorf("%q is still in the state file after loading", plain)
		}
	}
	if got := mcpStatus(t, srv, "at_plain"); got != http.StatusOK {
		t.Fatalf("legacy access token: status %d", got)
	}
	// The older client was never asked for its secret, so it may leave it
	// out; a wrong one is refused and the right one accepted.
	if status, _ := exchange(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {"rt_plain"}, "client_secret": {"wrong"}}); status != http.StatusUnauthorized {
		t.Fatalf("legacy client, wrong secret: status %d, want 401", status)
	}
	if status, _ := exchange(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {"rt_plain"}, "client_secret": {"s3cret-value"}}); status != http.StatusOK {
		t.Fatalf("legacy client, right secret: status %d", status)
	}
	if status, _ := exchange(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {"rt_plain"}}); status != http.StatusOK {
		t.Fatalf("legacy client, no secret (inside the reuse grace): status %d", status)
	}
}

func jsonInt(v int64) string {
	b, _ := json.Marshal(v)
	return string(b)
}

// A state file that cannot be parsed is kept, not overwritten.
func TestUnreadableStateFileIsKeptAside(t *testing.T) {
	dir := t.TempDir()
	damaged := `{"clients": {"client_x": {"client_id": "client_x"}}, "tokens": {"at_`
	path := filepath.Join(dir, "mcp-state.json")
	if err := os.WriteFile(path, []byte(damaged), 0600); err != nil {
		t.Fatal(err)
	}
	app := newApp(dir, "http://127.0.0.1:1/rpc", "secret")

	kept, _ := filepath.Glob(path + ".unreadable-*")
	if len(kept) != 1 {
		t.Fatalf("%d copies kept aside, want 1", len(kept))
	}
	if raw, _ := os.ReadFile(kept[0]); string(raw) != damaged {
		t.Fatalf("the copy kept aside is not the damaged file: %q", raw)
	}
	if len(app.state.Clients) != 0 || len(app.state.Tokens) != 0 {
		t.Fatalf("half of a damaged file was loaded: %+v", app.state)
	}
	var fresh PersistedState
	if err := json.Unmarshal([]byte(readStateFile(t, dir)), &fresh); err != nil {
		t.Fatalf("no usable state file was written in its place: %v", err)
	}

	// The server works from there: a client can register and the file loads.
	srv := httptest.NewServer(app)
	t.Cleanup(srv.Close)
	clientID := registerClient(t, srv, testRedirect)
	if again := newApp(dir, "http://127.0.0.1:1/rpc", "secret"); !hasClient(again, clientID) {
		t.Fatal("state written after the damaged file was set aside did not load")
	}
	if kept, _ := filepath.Glob(path + ".unreadable-*"); len(kept) != 1 {
		t.Fatalf("a good file was set aside on the next start (%d copies)", len(kept))
	}
}

func TestEmptyOrMissingStateFileStartsClean(t *testing.T) {
	for name, content := range map[string]*string{"missing": nil, "empty": new(string)} {
		dir := t.TempDir()
		path := filepath.Join(dir, "mcp-state.json")
		if content != nil {
			if err := os.WriteFile(path, []byte(*content), 0600); err != nil {
				t.Fatal(err)
			}
		}
		app := newApp(dir, "http://127.0.0.1:1/rpc", "secret")
		if kept, _ := filepath.Glob(path + ".unreadable-*"); len(kept) != 0 {
			t.Errorf("%s: a copy was set aside", name)
		}
		if app.stateReadOnly {
			t.Errorf("%s: state is read-only", name)
		}
		if _, err := os.Stat(path); err != nil {
			t.Errorf("%s: no state file written: %v", name, err)
		}
		if _, err := os.Stat(path + ".tmp"); !errors.Is(err, os.ErrNotExist) {
			t.Errorf("%s: the temporary file was left behind", name)
		}
	}
}

// While an unusable state file is still in place, nothing is written over it.
func TestReadOnlyStateIsNotOverwritten(t *testing.T) {
	dir := t.TempDir()
	app := newApp(dir, "http://127.0.0.1:1/rpc", "secret")
	before := readStateFile(t, dir)
	app.mu.Lock()
	app.stateReadOnly = true
	app.state.Clients["client_new"] = OAuthClient{ClientID: "client_new"}
	err := app.saveStateLocked()
	app.mu.Unlock()
	if !errors.Is(err, errStateReadOnly) {
		t.Fatalf("save while read-only: %v, want errStateReadOnly", err)
	}
	if readStateFile(t, dir) != before {
		t.Fatal("the state file changed while read-only")
	}
}
