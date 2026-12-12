package main

import (
	"io"
	"net/http"
	"strings"
	"testing"
)

// The router is a plain switch on the path. This pins what each path and
// method answers, so that moving a route cannot quietly change it.
func TestRoutesAnswerByPathAndMethod(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	access, _ := issueToken(t, srv, clientID)

	for _, tc := range []struct {
		name, method, path, token, body string
		want                            int
		contains                        string
	}{
		{"preflight", "OPTIONS", "/mcp", "", "", http.StatusNoContent, ""},
		{"preflight on an unknown path", "OPTIONS", "/nope", "", "", http.StatusNoContent, ""},
		{"health without a token", "GET", "/health", "", "", http.StatusOK, `"service":"droidpod"`},
		{"root is health", "GET", "/", "", "", http.StatusOK, `"service":"droidpod"`},
		{"resource metadata", "GET", "/.well-known/oauth-protected-resource", "", "", http.StatusOK, `/mcp"`},
		{"resource metadata for /mcp", "GET", "/.well-known/oauth-protected-resource/mcp", "", "", http.StatusOK, `"authorization_servers"`},
		{"server metadata", "GET", "/.well-known/oauth-authorization-server", "", "", http.StatusOK, `"token_endpoint"`},
		{"device endpoint", "GET", "/.well-known/oauth-authorization-server", "", "", 200, `/oauth/device"`},
		{"device grant", "GET", "/.well-known/oauth-authorization-server", "", "", 200, deviceGrantType},
		{"device wants POST", "GET", "/oauth/device", "", "", 405, "method_not_allowed"},
		{"openid alias", "GET", "/.well-known/openid-configuration", "", "", http.StatusOK, `"registration_endpoint"`},
		{"register wants POST", "GET", "/oauth/register", "", "", http.StatusMethodNotAllowed, "method_not_allowed"},
		{"register without redirects", "POST", "/oauth/register", "", `{}`, http.StatusBadRequest, "invalid_redirect_uri"},
		{"mcp without a token", "POST", "/mcp", "", `{}`, http.StatusUnauthorized, "unauthorized"},
		{"mcp stream without a token", "GET", "/mcp", "", "", http.StatusUnauthorized, "unauthorized"},
		{"mcp call", "POST", "/mcp", access, `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`, http.StatusOK, `"tools"`},
		{"mcp notification", "POST", "/mcp", access, `{"jsonrpc":"2.0","method":"notifications/initialized"}`, http.StatusAccepted, ""},
		{"mcp batch", "POST", "/mcp", access, `[{"jsonrpc":"2.0","id":1,"method":"ping"}]`, http.StatusOK, `[{`},
		{"mcp bad JSON", "POST", "/mcp", access, `{`, http.StatusBadRequest, "-32700"},
		{"mcp session end", "DELETE", "/mcp", access, "", http.StatusOK, ""},
		{"mcp with another method", "PUT", "/mcp", access, `{}`, http.StatusNotFound, "not_found"},
		{"unknown path", "GET", "/nope", "", "", http.StatusNotFound, "not_found"},
		{"unknown path with a token", "GET", "/oauth", access, "", http.StatusNotFound, "not_found"},
	} {
		req, err := http.NewRequest(tc.method, srv.URL+tc.path, strings.NewReader(tc.body))
		if err != nil {
			t.Fatal(err)
		}
		if tc.token != "" {
			req.Header.Set("Authorization", "Bearer "+tc.token)
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("%s: %v", tc.name, err)
		}
		body, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if resp.StatusCode != tc.want {
			t.Errorf("%s: %s %s = %d, want %d (%s)", tc.name, tc.method, tc.path, resp.StatusCode, tc.want, body)
		}
		if tc.contains != "" && !strings.Contains(string(body), tc.contains) {
			t.Errorf("%s: body %s should contain %s", tc.name, body, tc.contains)
		}
	}

	// A token that is not ours is told where to get one.
	req, _ := http.NewRequest("POST", srv.URL+"/mcp", strings.NewReader(`{}`))
	req.Header.Set("Authorization", "Bearer nope")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if h := resp.Header.Get("WWW-Authenticate"); !strings.Contains(h, "/.well-known/oauth-protected-resource") {
		t.Errorf("WWW-Authenticate = %q, want a pointer to the resource metadata", h)
	}
}
