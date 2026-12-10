package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/ipn/localapi"
	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"
)

type OAuthClient struct {
	ClientID                string   `json:"client_id"`
	ClientSecret            string   `json:"client_secret,omitempty"`
	ClientName              string   `json:"client_name"`
	RedirectURIs            []string `json:"redirect_uris"`
	GrantTypes              []string `json:"grant_types"`
	ResponseTypes           []string `json:"response_types"`
	TokenEndpointAuthMethod string   `json:"token_endpoint_auth_method"`
	CreatedAt               int64    `json:"created_at"`
}

type TokenRecord struct {
	ClientID     string `json:"client_id"`
	Scope        string `json:"scope"`
	RefreshToken string `json:"refresh_token"`
	ExpiresAt    int64  `json:"expires_at"`
}

type AuthCodeRecord struct {
	ClientID            string
	RedirectURI         string
	CodeChallenge       string
	CodeChallengeMethod string
	Scope               string
	ExpiresAt           int64
}

// PersistedState is everything that survives a restart. There is no static
// or admin credential in it: the only way to reach /mcp is a token issued
// through the pairing-code flow, so revoking all tokens revokes all access.
type PersistedState struct {
	Clients map[string]OAuthClient `json:"clients"`
	Tokens  map[string]TokenRecord `json:"tokens"`
}

type App struct {
	mu          sync.Mutex
	statePath   string
	state       PersistedState
	authCodes   map[string]AuthCodeRecord
	localRPCURL string
	localSecret string
	publicBase  string
	httpClient  *http.Client

	// pairingCode returns the 6-digit code currently shown in the Android app.
	// It is looked up on every approval so rotating it in the app takes effect
	// immediately, without restarting the Funnel.
	pairingCode func() (string, error)
	now         func() time.Time

	// Pairing attempts are limited globally, not per remote address: Funnel
	// traffic arrives through Tailscale's ingress, and a per-IP limit would
	// not slow a distributed guesser anyway.
	pairFailures    int
	pairLastFailure time.Time
	pairLockedUntil time.Time

	// paused is the kill switch set from the Android app: while it is on,
	// /mcp, new authorizations and token requests are all refused.
	paused atomic.Bool
}

func randomB64(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

func sha256B64(s string) string {
	h := sha256.Sum256([]byte(s))
	return base64.RawURLEncoding.EncodeToString(h[:])
}

func init() {
	// Tailscale omits ipn/localapi/cert.go on GOOS=android; register the ACME cert
	// handler directly using the public LocalBackend().GetCertPEMWithValidity API
	// so tsnet.ListenFunnel can automatically provision Let's Encrypt TLS certs on Android.
	// Other platforms (host-side `go test`) already ship the handler, and a second
	// registration panics.
	if runtime.GOOS != "android" {
		return
	}
	localapi.Register("cert/", func(h *localapi.Handler, w http.ResponseWriter, r *http.Request) {
		if !h.PermitWrite && !h.PermitCert {
			http.Error(w, "cert access denied", http.StatusForbidden)
			return
		}
		domain, ok := strings.CutPrefix(r.URL.Path, "/localapi/v0/cert/")
		if !ok || domain == "" {
			http.Error(w, "invalid cert domain", http.StatusBadRequest)
			return
		}
		var minValidity time.Duration
		if s := r.URL.Query().Get("min_validity"); s != "" {
			if d, err := time.ParseDuration(s); err == nil {
				minValidity = d
			}
		}
		pair, err := h.LocalBackend().GetCertPEMWithValidity(r.Context(), domain, minValidity)
		if err != nil {
			log.Printf("[ACME] GetCertPEMWithValidity(%s) error: %v", domain, err)
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "text/plain")
		switch r.URL.Query().Get("type") {
		case "", "crt", "cert":
			_, _ = w.Write(pair.CertPEM)
		case "key":
			_, _ = w.Write(pair.KeyPEM)
		case "pair":
			_, _ = w.Write(pair.KeyPEM)
			_, _ = w.Write(pair.CertPEM)
		default:
			http.Error(w, "invalid type", http.StatusBadRequest)
		}
	})
}

func setupAndroidNetworkEnv() {
	// Android lacks /etc/resolv.conf; configure Go pure-Go DNS resolver directly.
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			d := net.Dialer{Timeout: 5 * time.Second}
			if conn, err := d.DialContext(ctx, "udp", "1.1.1.1:53"); err == nil {
				return conn, nil
			}
			return d.DialContext(ctx, "udp", "8.8.8.8:53")
		},
	}

	// Ensure Android Conscrypt / system CA certs are visible to Go's crypto/x509.
	if os.Getenv("SSL_CERT_DIR") == "" {
		candidates := []string{
			"/apex/com.android.conscrypt/cacerts",
			"/system/etc/security/cacerts",
		}
		var found []string
		for _, dir := range candidates {
			if st, err := os.Stat(dir); err == nil && st.IsDir() {
				found = append(found, dir)
			}
		}
		if len(found) > 0 {
			_ = os.Setenv("SSL_CERT_DIR", strings.Join(found, ":"))
		}
	}

	// Avoid netlink_route_socket SELinux denials on Android API 30+.
	netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
		var out []netmon.Interface
		// Parse optional ANDROID_IFACES="wlan0=192.168.1.10/24;rmnet0=10.0.0.2/32"
		raw := strings.TrimSpace(os.Getenv("ANDROID_IFACES"))
		idx := 1
		if raw != "" {
			for _, part := range strings.Split(raw, ";") {
				kv := strings.SplitN(strings.TrimSpace(part), "=", 2)
				if len(kv) != 2 {
					continue
				}
				name, cidr := kv[0], kv[1]
				ip, ipNet, err := net.ParseCIDR(cidr)
				if err != nil {
					continue
				}
				ipNet.IP = ip
				out = append(out, netmon.Interface{
					Interface: &net.Interface{
						Index: idx,
						MTU:   1500,
						Name:  name,
						Flags: net.FlagUp | net.FlagRunning | net.FlagMulticast,
					},
					AltAddrs: []net.Addr{ipNet},
				})
				idx++
			}
		}
		if len(out) == 0 {
			// Fallback synthetic non-loopback interface so netmon/magicsock proceed via DERP
			_, ipNet, _ := net.ParseCIDR("192.0.2.2/24")
			ipNet.IP = net.ParseIP("192.0.2.2")
			out = append(out, netmon.Interface{
				Interface: &net.Interface{
					Index: 1,
					MTU:   1500,
					Name:  "wlan0",
					Flags: net.FlagUp | net.FlagRunning | net.FlagMulticast,
				},
				AltAddrs: []net.Addr{ipNet},
			})
		}
		return out, nil
	})
	netmon.UpdateLastKnownDefaultRouteInterface("wlan0")

	// Quick sanity check on system cert pool
	if pool, err := x509.SystemCertPool(); err != nil || pool == nil {
		log.Printf("[WARN] SystemCertPool init: err=%v", err)
	}
}

func newApp(stateDir, localRPCURL, localSecret string) *App {
	a := &App{
		statePath:   filepath.Join(stateDir, "mcp-state.json"),
		authCodes:   make(map[string]AuthCodeRecord),
		localRPCURL: localRPCURL,
		localSecret: localSecret,
		httpClient:  &http.Client{Timeout: phoneRPCTimeout},
		now:         time.Now,
	}
	a.pairingCode = a.fetchPairingCode
	a.loadState()
	return a
}

func (a *App) loadState() {
	a.mu.Lock()
	defer a.mu.Unlock()
	raw, err := os.ReadFile(a.statePath)
	if err == nil {
		_ = json.Unmarshal(raw, &a.state)
	}
	if a.state.Clients == nil {
		a.state.Clients = make(map[string]OAuthClient)
	}
	if a.state.Tokens == nil {
		a.state.Tokens = make(map[string]TokenRecord)
	}
	// Rewriting on load also drops fields older versions stored.
	_ = a.saveStateLocked()
}

// saveStateLocked writes the state through a temporary file, so a process
// killed mid-write cannot leave a truncated state behind.
func (a *App) saveStateLocked() error {
	b, err := json.MarshalIndent(a.state, "", "  ")
	if err != nil {
		return err
	}
	tmp := a.statePath + ".tmp"
	if err := os.WriteFile(tmp, b, 0600); err != nil {
		return err
	}
	return os.Rename(tmp, a.statePath)
}

func (a *App) baseURL(r *http.Request) string {
	if a.publicBase != "" {
		return a.publicBase
	}
	if r != nullRequest && r.Host != "" {
		return "https://" + r.Host
	}
	return "https://localhost"
}

var nullRequest *http.Request = nil

func setCORS(w http.ResponseWriter) {
	w.Header().Set("Access-Control-Allow-Origin", "*")
	w.Header().Set("Access-Control-Allow-Headers", "Authorization, Content-Type, Accept, MCP-Protocol-Version, Mcp-Session-Id")
	w.Header().Set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	setCORS(w)
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func (a *App) checkBearer(r *http.Request) bool {
	auth := r.Header.Get("Authorization")
	if !strings.HasPrefix(auth, "Bearer ") {
		return false
	}
	tok := strings.TrimSpace(strings.TrimPrefix(auth, "Bearer "))
	if tok == "" {
		return false
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	rec, ok := a.state.Tokens[tok]
	if !ok {
		return false
	}
	if rec.ExpiresAt > 0 && time.Now().UnixMilli() > rec.ExpiresAt {
		return false
	}
	return true
}

func (a *App) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodOptions {
		setCORS(w)
		w.WriteHeader(http.StatusNoContent)
		return
	}

	base := a.baseURL(r)
	mcpURL := base + "/mcp"
	log.Printf("[HTTP] %s %s", r.Method, r.URL.Path)

	switch r.URL.Path {
	case "/", "/health":
		if !a.checkBearer(r) {
			writeJSON(w, http.StatusOK, map[string]any{
				"ok":      true,
				"service": "droidpod",
			})
			return
		}
		if a.isPaused() {
			writeJSON(w, http.StatusOK, map[string]any{
				"ok":      true,
				"service": "droidpod",
				"paused":  true,
			})
			return
		}
		st, err := a.callPhoneRPC(r.Context(), "status", nil)
		out := map[string]any{
			"ok":         true,
			"standalone": true,
			"mcpUrl":     mcpURL,
		}
		if err != nil {
			out["bridgeReady"] = false
			out["bridgeError"] = err.Error()
		} else {
			out["bridgeReady"] = true
			var parsed any
			_ = json.Unmarshal(st, &parsed)
			out["phone"] = parsed
		}
		writeJSON(w, http.StatusOK, out)
		return

	case "/.well-known/oauth-protected-resource", "/.well-known/oauth-protected-resource/mcp":
		writeJSON(w, http.StatusOK, map[string]any{
			"resource":                 mcpURL,
			"authorization_servers":    []string{base},
			"bearer_methods_supported": []string{"header"},
			"scopes_supported":         []string{"phone:read", "phone:control"},
		})
		return

	case "/.well-known/oauth-authorization-server", "/.well-known/openid-configuration":
		writeJSON(w, http.StatusOK, map[string]any{
			"issuer":                                base,
			"authorization_endpoint":                base + "/oauth/authorize",
			"token_endpoint":                        base + "/oauth/token",
			"registration_endpoint":                 base + "/oauth/register",
			"response_types_supported":              []string{"code"},
			"grant_types_supported":                 []string{"authorization_code", "refresh_token"},
			"token_endpoint_auth_methods_supported": []string{"none", "client_secret_post", "client_secret_basic"},
			"code_challenge_methods_supported":      []string{"S256", "plain"},
			"scopes_supported":                      []string{"phone:read", "phone:control"},
		})
		return

	case "/oauth/register":
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"error": "method_not_allowed"})
			return
		}
		var body map[string]any
		_ = json.NewDecoder(r.Body).Decode(&body)
		if body == nil {
			body = map[string]any{}
		}
		clientID := "client_" + randomB64(12)
		authMethod, _ := body["token_endpoint_auth_method"].(string)
		if authMethod == "" {
			authMethod = "none"
		}
		clientSecret := ""
		if authMethod != "none" {
			clientSecret = randomB64(24)
		}
		clientName, _ := body["client_name"].(string)
		if clientName == "" {
			clientName = "MCP Client"
		}
		var redirects []string
		if rawRedirects, ok := body["redirect_uris"].([]any); ok {
			for _, v := range rawRedirects {
				if s, ok := v.(string); ok {
					redirects = append(redirects, s)
				}
			}
		}
		if len(redirects) == 0 {
			writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid_redirect_uri", "error_description": "redirect_uris is required"})
			return
		}
		for _, ru := range redirects {
			if !validRedirectURI(ru) {
				writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid_redirect_uri", "error_description": "unsupported redirect_uri: " + ru})
				return
			}
		}
		rec := OAuthClient{
			ClientID:                clientID,
			ClientSecret:            clientSecret,
			ClientName:              clientName,
			RedirectURIs:            redirects,
			GrantTypes:              []string{"authorization_code", "refresh_token"},
			ResponseTypes:           []string{"code"},
			TokenEndpointAuthMethod: authMethod,
			CreatedAt:               time.Now().Unix(),
		}
		a.mu.Lock()
		a.state.Clients[clientID] = rec
		_ = a.saveStateLocked()
		a.mu.Unlock()
		log.Printf("[OAuth] Registered client %s (%s)", clientID, clientName)
		writeJSON(w, http.StatusCreated, rec)
		return

	case "/oauth/authorize":
		a.handleAuthorize(w, r)
		return

	case "/oauth/token":
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"error": "method_not_allowed"})
			return
		}
		if a.isPaused() {
			writeJSON(w, http.StatusServiceUnavailable, map[string]any{
				"error":             "temporarily_unavailable",
				"error_description": pausedMessage,
			})
			return
		}
		raw, _ := io.ReadAll(r.Body)
		form := url.Values{}
		if strings.Contains(r.Header.Get("Content-Type"), "application/json") {
			var m map[string]string
			_ = json.Unmarshal(raw, &m)
			for k, v := range m {
				form.Set(k, v)
			}
		} else {
			form, _ = url.ParseQuery(string(raw))
		}
		grantType := form.Get("grant_type")
		if grantType == "authorization_code" {
			code := form.Get("code")
			verifier := form.Get("code_verifier")
			a.mu.Lock()
			rec, ok := a.authCodes[code]
			delete(a.authCodes, code)
			a.mu.Unlock()
			if !ok || time.Now().UnixMilli() > rec.ExpiresAt {
				writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid_grant"})
				return
			}
			if cid := form.Get("client_id"); cid != "" && cid != rec.ClientID {
				writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid_grant", "error_description": "client mismatch"})
				return
			}
			if rec.CodeChallenge != "" {
				expected := sha256B64(verifier)
				if rec.CodeChallengeMethod == "plain" {
					expected = verifier
				}
				if subtle.ConstantTimeCompare([]byte(expected), []byte(rec.CodeChallenge)) != 1 {
					writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid_grant", "error_description": "PKCE failed"})
					return
				}
			}
			accessToken := "at_" + randomB64(32)
			refreshToken := "rt_" + randomB64(32)
			expiresIn := int64(30 * 24 * 3600)
			a.mu.Lock()
			a.state.Tokens[accessToken] = TokenRecord{
				ClientID:     rec.ClientID,
				Scope:        rec.Scope,
				RefreshToken: refreshToken,
				ExpiresAt:    time.Now().UnixMilli() + expiresIn*1000,
			}
			_ = a.saveStateLocked()
			a.mu.Unlock()
			log.Printf("[OAuth] Issued token for client=%s", rec.ClientID)
			writeJSON(w, http.StatusOK, map[string]any{
				"access_token":  accessToken,
				"token_type":    "Bearer",
				"expires_in":    expiresIn,
				"refresh_token": refreshToken,
				"scope":         rec.Scope,
			})
			return
		}
		if grantType == "refresh_token" {
			rt := form.Get("refresh_token")
			a.mu.Lock()
			var matched *TokenRecord
			for _, t := range a.state.Tokens {
				if t.RefreshToken == rt {
					cp := t
					matched = &cp
					break
				}
			}
			if matched == nil {
				a.mu.Unlock()
				writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid_grant"})
				return
			}
			accessToken := "at_" + randomB64(32)
			expiresIn := int64(30 * 24 * 3600)
			a.state.Tokens[accessToken] = TokenRecord{
				ClientID:     matched.ClientID,
				Scope:        matched.Scope,
				RefreshToken: rt,
				ExpiresAt:    time.Now().UnixMilli() + expiresIn*1000,
			}
			_ = a.saveStateLocked()
			a.mu.Unlock()
			writeJSON(w, http.StatusOK, map[string]any{
				"access_token":  accessToken,
				"token_type":    "Bearer",
				"expires_in":    expiresIn,
				"refresh_token": rt,
				"scope":         matched.Scope,
			})
			return
		}
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "unsupported_grant_type"})
		return

	case "/mcp":
		if !a.checkBearer(r) {
			setCORS(w)
			w.Header().Set("WWW-Authenticate", fmt.Sprintf(`Bearer resource_metadata="%s/.well-known/oauth-protected-resource"`, base))
			writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "unauthorized"})
			return
		}
		if a.isPaused() {
			writeJSON(w, http.StatusServiceUnavailable, map[string]any{
				"error":   "server_paused",
				"message": pausedMessage,
			})
			return
		}
		if r.Method == http.MethodDelete {
			setCORS(w)
			w.WriteHeader(http.StatusOK)
			return
		}
		if r.Method == http.MethodGet {
			setCORS(w)
			w.Header().Set("Content-Type", "text/event-stream")
			w.Header().Set("Cache-Control", "no-cache")
			w.Header().Set("Connection", "keep-alive")
			flusher, _ := w.(http.Flusher)
			_, _ = w.Write([]byte(": connected\n\n"))
			if flusher != nil {
				flusher.Flush()
			}
			ticker := time.NewTicker(25 * time.Second)
			defer ticker.Stop()
			for {
				select {
				case <-r.Context().Done():
					return
				case <-ticker.C:
					_, _ = w.Write([]byte(": ping\n\n"))
					if flusher != nil {
						flusher.Flush()
					}
				}
			}
		}
		if r.Method == http.MethodPost {
			raw, err := io.ReadAll(r.Body)
			if err != nil {
				writeJSON(w, http.StatusBadRequest, map[string]any{"jsonrpc": "2.0", "id": nil, "error": map[string]any{"code": -32700, "message": err.Error()}})
				return
			}
			trimmed := bytes.TrimSpace(raw)
			if len(trimmed) > 0 && trimmed[0] == '[' {
				var batch []map[string]any
				if err := json.Unmarshal(trimmed, &batch); err != nil {
					writeJSON(w, http.StatusBadRequest, map[string]any{"jsonrpc": "2.0", "id": nil, "error": map[string]any{"code": -32700, "message": err.Error()}})
					return
				}
				var resps []map[string]any
				for _, item := range batch {
					if resp := a.handleRPC(r.Context(), item); resp != nil {
						resps = append(resps, resp)
					}
				}
				if len(resps) == 0 {
					setCORS(w)
					w.WriteHeader(http.StatusAccepted)
				} else {
					writeJSON(w, http.StatusOK, resps)
				}
				return
			}
			var single map[string]any
			if err := json.Unmarshal(trimmed, &single); err != nil {
				writeJSON(w, http.StatusBadRequest, map[string]any{"jsonrpc": "2.0", "id": nil, "error": map[string]any{"code": -32700, "message": err.Error()}})
				return
			}
			resp := a.handleRPC(r.Context(), single)
			if resp == nil {
				setCORS(w)
				w.WriteHeader(http.StatusAccepted)
			} else {
				writeJSON(w, http.StatusOK, resp)
			}
			return
		}
	}

	writeJSON(w, http.StatusNotFound, map[string]any{"error": "not_found", "path": r.URL.Path})
}

func main() {
	setupAndroidNetworkEnv()

	hostname := os.Getenv("TS_HOSTNAME")
	if hostname == "" {
		hostname = "droidpod"
	}
	stateDir := os.Getenv("TS_STATE_DIR")
	if stateDir == "" {
		stateDir = "./tsnet-state"
	}
	_ = os.MkdirAll(stateDir, 0700)

	localRPC := os.Getenv("LOCAL_RPC_URL")
	if localRPC == "" {
		localRPC = "http://127.0.0.1:18787/rpc"
	}
	localSecret := os.Getenv("LOCAL_SECRET")

	app := newApp(stateDir, localRPC, localSecret)
	// The app passes the persisted kill-switch state, so a restart of this
	// process never silently resumes a paused server.
	app.setPaused(os.Getenv("DROIDPOD_PAUSED") == "1")

	// Started before the tailnet login, which can block for hours: the app
	// must be able to pause and revoke whatever state this process is in.
	controlAddr := os.Getenv("LOCAL_CONTROL_ADDR")
	if controlAddr == "" {
		controlAddr = defaultControlAddr
	}
	go app.serveControl(controlAddr)

	srv := &tsnet.Server{
		Hostname: hostname,
		Dir:      stateDir,
		AuthKey:  os.Getenv("TS_AUTHKEY"),
		UserLogf: func(format string, args ...any) {
			log.Printf("[tsnet] "+format, args...)
		},
	}
	defer srv.Close()

	// Up blocks until the node is logged in. Exiting on a short timeout would
	// restart the process and replace the login URL every few minutes, while
	// the user may only get to tap it much later; the long timeout just makes
	// sure a login URL that has gone stale is eventually reissued.
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Hour)
	st, err := srv.Up(ctx)
	cancel()
	if err != nil {
		log.Fatalf("tsnet.Up failed: %v", err)
	}
	dnsName := strings.TrimSuffix(st.Self.DNSName, ".")
	app.publicBase = "https://" + dnsName
	log.Printf("PUBLIC_BASE=%s", app.publicBase)
	log.Printf("MCP_URL=%s/mcp", app.publicBase)

	lc, err := srv.LocalClient()
	if err != nil {
		log.Fatalf("tsnet.LocalClient failed: %v", err)
	}

	ln := listenFunnel(srv, lc)
	defer ln.Close()

	serveErr := make(chan error, 1)
	go func() { serveErr <- http.Serve(ln, app) }()

	// Provision the Let's Encrypt cert up front so the first client request
	// does not stall on ACME, and so the app can show progress meanwhile.
	go func() {
		warmCert(lc, dnsName)
		log.Printf("READY Funnel listening on %s/mcp", app.publicBase)
	}()

	if err := <-serveErr; err != nil {
		log.Fatalf("http.Serve failed: %v", err)
	}
}

// listenFunnel blocks until the Funnel listener is up. Funnel being disabled
// for the tailnet is a state the user fixes in the Tailscale admin console,
// so it is reported (FUNNEL_ERROR / FUNNEL_HELP_URL) and retried in place
// instead of exiting, which would tear the tsnet node down every few seconds.
func listenFunnel(srv *tsnet.Server, lc *local.Client) net.Listener {
	lastMsg := ""
	for {
		ln, err := srv.ListenFunnel("tcp", ":443")
		if err == nil {
			log.Printf("FUNNEL_LISTENING")
			return ln
		}
		if msg := err.Error(); msg != lastMsg {
			lastMsg = msg
			log.Printf("FUNNEL_ERROR=%s", msg)
			ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			if resp, qerr := lc.QueryFeature(ctx, "funnel"); qerr == nil && resp != nil && resp.URL != "" {
				log.Printf("FUNNEL_HELP_URL=%s", resp.URL)
			}
			cancel()
		}
		time.Sleep(5 * time.Second)
	}
}

func warmCert(lc *local.Client, domain string) {
	backoff := 15 * time.Second
	for {
		log.Printf("CERT_PROVISIONING=%s", domain)
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
		_, _, err := lc.CertPair(ctx, domain)
		cancel()
		if err == nil {
			log.Printf("CERT_READY=%s", domain)
			return
		}
		log.Printf("CERT_ERROR=%v", err)
		time.Sleep(backoff)
		// Stay well under Let's Encrypt's failed-validation limits.
		if backoff *= 2; backoff > 10*time.Minute {
			backoff = 10 * time.Minute
		}
	}
}
