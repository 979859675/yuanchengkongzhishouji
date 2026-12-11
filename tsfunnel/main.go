package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/ipn"
	"tailscale.com/ipn/localapi"
	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"
)

type OAuthClient struct {
	ClientID string `json:"client_id"`
	// ClientSecret is sent to the client once, in the registration answer.
	// What is stored is ClientSecretHash; a state file written by an earlier
	// version still has the secret here until it is loaded.
	ClientSecret     string `json:"client_secret,omitempty"`
	ClientSecretHash string `json:"client_secret_hash,omitempty"`
	// SecretRequired is set for clients registered since the token endpoint
	// started checking client_secret. Older confidential clients were never
	// asked for theirs, so for them it is checked only when it is sent.
	SecretRequired          bool     `json:"secret_required,omitempty"`
	ClientName              string   `json:"client_name"`
	RedirectURIs            []string `json:"redirect_uris"`
	GrantTypes              []string `json:"grant_types"`
	ResponseTypes           []string `json:"response_types"`
	TokenEndpointAuthMethod string   `json:"token_endpoint_auth_method"`
	CreatedAt               int64    `json:"created_at"`
}

// TokenRecord is one access token and the refresh token issued with it.
// Neither token is stored: the record is filed under the hash of the access
// token and holds the hash of the refresh token (see tokenHash). Times are
// Unix milliseconds.
type TokenRecord struct {
	ClientID string `json:"client_id"`
	Scope    string `json:"scope"`
	// RefreshToken is only read from state files written before tokens were
	// hashed. Loading moves it to RefreshHash.
	RefreshToken string `json:"refresh_token,omitempty"`
	RefreshHash  string `json:"refresh_hash,omitempty"`
	// ExpiresAt is when the access token stops working.
	ExpiresAt int64 `json:"expires_at"`
	// RefreshExpiresAt is when the refresh token stops working if it is
	// never used. Records written before refresh tokens expired have none
	// and are given one when they are loaded.
	RefreshExpiresAt int64 `json:"refresh_expires_at,omitempty"`
	// RefreshRetiredAt is set once the refresh token has been exchanged for
	// a new pair: it keeps working until this time, then no longer.
	RefreshRetiredAt int64 `json:"refresh_retired_at,omitempty"`
}

// AuthCodeRecord has no challenge method: S256 is the only one accepted.
type AuthCodeRecord struct {
	ClientID      string
	RedirectURI   string
	CodeChallenge string
	Scope         string
	ExpiresAt     int64
}

const (
	// maxUnlinkedClients bounds the registrations that never finished pairing.
	// Registering is open to anyone who can reach the endpoint, so without a
	// bound the state file would grow for as long as someone keeps posting.
	maxUnlinkedClients = 50
	// maxRegisterBody bounds a single registration for the same reason.
	maxRegisterBody = 16 << 10
)

// The two ways the MCP endpoint can be served (TS_MODE).
const (
	modeFunnel  = "funnel"  // public internet, through Tailscale Funnel
	modeTailnet = "tailnet" // devices of the user's tailnet only
)

// parseMode reads TS_MODE. An empty value means Funnel, the default; anything
// unknown is an error rather than a guess, since guessing wrong could publish
// a server its owner meant to keep private.
func parseMode(raw string) (string, error) {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "", modeFunnel:
		return modeFunnel, nil
	case modeTailnet:
		return modeTailnet, nil
	}
	return "", fmt.Errorf("TS_MODE must be %q or %q, got %q", modeFunnel, modeTailnet, raw)
}

// PersistedState is everything that survives a restart. There is no static
// or admin credential in it: the only way to reach /mcp is a token issued
// through the pairing-code flow, so revoking all tokens revokes all access.
type PersistedState struct {
	Clients map[string]OAuthClient `json:"clients"`
	Tokens  map[string]TokenRecord `json:"tokens"`
	// Pairing is the wrong-code count and lockout, kept so that a restart
	// does not hand a guesser a fresh set of attempts.
	Pairing *pairingState `json:"pairing,omitempty"`
}

type App struct {
	mu        sync.Mutex
	statePath string
	state     PersistedState
	// stateReadOnly is set when the state file exists but could neither be
	// read nor moved aside. Nothing is written over it.
	stateReadOnly bool
	authCodes     map[string]AuthCodeRecord
	localRPCURL   string
	// link seals everything exchanged with the Android app over loopback.
	link       *localLink
	publicBase string
	httpClient *http.Client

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

	// bodyTimeout is how long a request body may take to arrive.
	bodyTimeout time.Duration

	// paused is the kill switch set from the Android app: while it is on,
	// /mcp, new authorizations and token requests are all refused.
	paused atomic.Bool

	webhooks *webhookSender
	lease    *screenLease
	net      *networkManager
	watchdog atomic.Pointer[tsWatchdog]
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
	// Seed from the launch environment and let /control/network update the
	// snapshot live when Android switches Wi-Fi/cellular interfaces.
	updateAndroidIfaces(os.Getenv("ANDROID_IFACES"), os.Getenv("ANDROID_DEFAULT_IFACE"))
	netmon.RegisterInterfaceGetter(currentAndroidIfaces)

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
		link:        newLocalLink(localSecret),
		httpClient:  &http.Client{Timeout: phoneRPCTimeout},
		now:         time.Now,
		bodyTimeout: publicBodyTimeout,
	}
	a.pairingCode = a.fetchPairingCode
	a.webhooks = newWebhookSender(a.isPaused)
	a.lease = newScreenLease(func() time.Time { return a.now() })
	a.net = newNetworkManager(func() time.Time { return a.now() })
	a.loadState()
	return a
}

func (a *App) loadState() {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.readStateLocked()
	if a.state.Clients == nil {
		a.state.Clients = make(map[string]OAuthClient)
	}
	if a.state.Tokens == nil {
		a.state.Tokens = make(map[string]TokenRecord)
	}
	a.hashStoredSecretsLocked()
	a.restorePairingLocked()
	a.adoptLegacyTokensLocked(a.now())
	a.purgeTokensLocked(a.now())
	a.pruneUnlinkedLocked("")
	// Rewriting on load also drops fields older versions stored, and replaces
	// tokens an older version stored in the clear with their hashes.
	if err := a.saveStateLocked(); err != nil {
		log.Printf("[State] Could not write the state file: %v", err)
	}
}

// readStateLocked reads the state file into a.state. A file that is there
// but cannot be used is never overwritten: it is moved aside, so whatever
// can be recovered from it still can, and the server starts with no clients.
// If it cannot even be moved, nothing is written for this run. The caller
// holds a.mu.
func (a *App) readStateLocked() {
	raw, err := os.ReadFile(a.statePath)
	if errors.Is(err, os.ErrNotExist) {
		return
	}
	if err == nil {
		if len(bytes.TrimSpace(raw)) == 0 {
			// Nothing was ever written to it; there is nothing to keep.
			return
		}
		var st PersistedState
		if err = json.Unmarshal(raw, &st); err == nil {
			a.state = st
			return
		}
	}
	aside := fmt.Sprintf("%s.unreadable-%d", a.statePath, a.now().UnixMilli())
	if mvErr := os.Rename(a.statePath, aside); mvErr != nil {
		a.stateReadOnly = true
		log.Printf("[State] The state file cannot be read (%v) or moved aside (%v). Paired clients are not loaded and nothing will be saved until this is fixed.", err, mvErr)
		return
	}
	log.Printf("[State] The state file could not be read (%v). It was kept as %s; clients have to be paired again.", err, filepath.Base(aside))
}

// pruneUnlinkedLocked keeps at most maxUnlinkedClients registrations that
// hold neither a token nor a pending authorization code, dropping the oldest
// first. A paired client is never touched, and keep (the registration being
// answered right now) is spared as well, so a new client can always register.
// The caller holds a.mu.
func (a *App) pruneUnlinkedLocked(keep string) int {
	linked := a.connectedLocked()
	for _, rec := range a.authCodes {
		linked[rec.ClientID] = true
	}
	var unlinked []OAuthClient
	for id, c := range a.state.Clients {
		if !linked[id] {
			unlinked = append(unlinked, c)
		}
	}
	excess := len(unlinked) - maxUnlinkedClients
	if excess <= 0 {
		return 0
	}
	sort.Slice(unlinked, func(i, j int) bool {
		if (unlinked[i].ClientID == keep) != (unlinked[j].ClientID == keep) {
			return unlinked[j].ClientID == keep
		}
		if unlinked[i].CreatedAt != unlinked[j].CreatedAt {
			return unlinked[i].CreatedAt < unlinked[j].CreatedAt
		}
		return unlinked[i].ClientID < unlinked[j].ClientID
	})
	for _, c := range unlinked[:excess] {
		delete(a.state.Clients, c.ClientID)
	}
	return excess
}

// errStateReadOnly is returned while an unusable state file is still in
// place (see readStateLocked).
var errStateReadOnly = errors.New("state file is unreadable and was left untouched")

// saveStateLocked writes the state through a temporary file, so a process
// killed mid-write cannot leave a truncated state behind. The file is synced
// before it replaces the old one and the directory after, so a power loss
// right after a pairing cannot bring back the state from before it, or an
// empty file under the right name.
func (a *App) saveStateLocked() error {
	if a.stateReadOnly {
		return errStateReadOnly
	}
	b, err := json.MarshalIndent(a.state, "", "  ")
	if err != nil {
		return err
	}
	tmp := a.statePath + ".tmp"
	f, err := os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0600)
	if err != nil {
		return err
	}
	_, err = f.Write(b)
	if err == nil {
		err = f.Sync()
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		_ = os.Remove(tmp)
		return err
	}
	if err := os.Rename(tmp, a.statePath); err != nil {
		return err
	}
	// Not every filesystem lets a directory be synced; the rename has
	// happened either way.
	if dir, err := os.Open(filepath.Dir(a.statePath)); err == nil {
		_ = dir.Sync()
		_ = dir.Close()
	}
	return nil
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

func (a *App) authenticateBearer(r *http.Request) (rpcCaller, bool) {
	auth := r.Header.Get("Authorization")
	if !strings.HasPrefix(auth, "Bearer ") {
		return rpcCaller{}, false
	}
	tok := strings.TrimSpace(strings.TrimPrefix(auth, "Bearer "))
	if tok == "" {
		return rpcCaller{}, false
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	rec, ok := a.state.Tokens[tokenHash(tok)]
	if !ok {
		return rpcCaller{}, false
	}
	if rec.ExpiresAt > 0 && a.now().UnixMilli() > rec.ExpiresAt {
		return rpcCaller{}, false
	}
	caller := rpcCaller{ClientID: rec.ClientID, Scope: rec.Scope}
	if c, ok := a.state.Clients[rec.ClientID]; ok {
		caller.ClientName = c.ClientName
	}
	return caller, true
}

func (a *App) checkBearer(r *http.Request) bool {
	_, ok := a.authenticateBearer(r)
	return ok
}

func (a *App) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodOptions {
		setCORS(w)
		w.WriteHeader(http.StatusNoContent)
		return
	}

	base := a.baseURL(r)
	mcpURL := base + "/mcp"
	log.Printf("[HTTP] %s %s", methodLabel(r.Method), routeLabel(r.URL.Path))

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
			"code_challenge_methods_supported":      []string{"S256"},
			"scopes_supported":                      []string{"phone:read", "phone:control"},
		})
		return

	case "/oauth/register":
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"error": "method_not_allowed"})
			return
		}
		var body map[string]any
		_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, maxRegisterBody)).Decode(&body)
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
			SecretRequired:          clientSecret != "",
			ClientName:              clientName,
			RedirectURIs:            redirects,
			GrantTypes:              []string{"authorization_code", "refresh_token"},
			ResponseTypes:           []string{"code"},
			TokenEndpointAuthMethod: authMethod,
			CreatedAt:               a.now().Unix(),
		}
		if clientSecret != "" {
			rec.ClientSecretHash = tokenHash(clientSecret)
		}
		a.mu.Lock()
		a.state.Clients[clientID] = rec
		pruned := a.pruneUnlinkedLocked(clientID)
		_ = a.saveStateLocked()
		a.mu.Unlock()
		// The answer is the only place the secret itself appears.
		rec.ClientSecret, rec.ClientSecretHash, rec.SecretRequired = clientSecret, "", false
		log.Printf("[OAuth] Registered client %s (%q)", clientID, clientName)
		if pruned > 0 {
			log.Printf("[OAuth] Dropped %d unpaired registration(s) over the limit of %d", pruned, maxUnlinkedClients)
		}
		writeJSON(w, http.StatusCreated, rec)
		return

	case "/oauth/authorize":
		a.handleAuthorize(w, r)
		return

	case "/oauth/token":
		a.handleToken(w, r)
		return

	case "/mcp":
		caller, ok := a.authenticateBearer(r)
		if !ok {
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
			raw, err := readBody(w, r, maxMCPBody, a.bodyTimeout)
			if err != nil {
				code := -32700
				if errors.Is(err, errBodyTooLarge) || errors.Is(err, errBodyTimeout) {
					code = -32600
				}
				writeJSON(w, bodyErrorStatus(err), map[string]any{"jsonrpc": "2.0", "id": nil, "error": map[string]any{"code": code, "message": err.Error()}})
				return
			}
			ctx := withCaller(r.Context(), caller)
			trimmed := bytes.TrimSpace(raw)
			if len(trimmed) > 0 && trimmed[0] == '[' {
				var batch []map[string]any
				if err := json.Unmarshal(trimmed, &batch); err != nil {
					writeJSON(w, http.StatusBadRequest, map[string]any{"jsonrpc": "2.0", "id": nil, "error": map[string]any{"code": -32700, "message": err.Error()}})
					return
				}
				var resps []map[string]any
				for _, item := range batch {
					if resp := a.handleRPC(ctx, item); resp != nil {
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
			resp := a.handleRPC(ctx, single)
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

	setEventTag(localSecret)

	// Checked before anything is brought up: see parseMode.
	mode, err := parseMode(os.Getenv("TS_MODE"))
	if err != nil {
		log.Fatalf("MODE_ERROR=%v", err)
	}
	emit("MODE=%s", mode)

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
		UserLogf: userLogf,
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
	emit("PUBLIC_BASE=%s", app.publicBase)
	emit("MCP_URL=%s/mcp", app.publicBase)

	lc, err := srv.LocalClient()
	if err != nil {
		log.Fatalf("tsnet.LocalClient failed: %v", err)
	}

	app.net.setRebind(func(ctx context.Context) error {
		return triggerLocalRebind(ctx, lc)
	})

	// Webhooks to other tailnet devices leave through this node.
	app.webhooks.setTailnet(srv.Dial, func(ctx context.Context, host string) []netip.Addr {
		st, err := lc.Status(ctx)
		if err != nil {
			return nil
		}
		return tailnetPeerAddrs(st, host)
	})

	var ln net.Listener
	if mode == modeTailnet {
		ln = listenTailnet(srv, lc)
	} else {
		ln = listenFunnel(srv, lc)
	}
	defer ln.Close()

	serveErr := make(chan error, 2)
	public := limitListener(ln, maxPublicConns)
	go func() { serveErr <- newPublicServer(app).Serve(public) }()

	// Monitor runtime Tailscale health: detect key expiry / NeedsLogin,
	// trigger a rebind if stuck offline, and recycle the process if recovery
	// still fails so BridgeService brings up a clean session.
	watchdogCtx, watchdogCancel := context.WithCancel(context.Background())
	defer watchdogCancel()
	wd := newTSWatchdog(
		app.now,
		app.net.isOnline,
		app.net.rebind,
		lc.StartLoginInteractive,
		func(reason string) {
			select {
			case serveErr <- fmt.Errorf("watchdog restart: %s", reason):
			default:
			}
			_ = public.Close()
		},
	)
	app.watchdog.Store(wd)
	go wd.run(watchdogCtx, lc, watchdogPollInterval)

	// Provision the Let's Encrypt cert up front so the first client request
	// does not stall on ACME, and so the app can show progress meanwhile.
	go func() {
		warmCert(lc, dnsName)
		if mode == modeTailnet {
			emit("READY Tailnet-only listening on %s/mcp", app.publicBase)
		} else {
			emit("READY Funnel listening on %s/mcp", app.publicBase)
		}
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
			emit("FUNNEL_LISTENING")
			return ln
		}
		if msg := err.Error(); msg != lastMsg {
			lastMsg = msg
			emit("FUNNEL_ERROR=%s", msg)
			ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			if resp, qerr := lc.QueryFeature(ctx, "funnel"); qerr == nil && resp != nil && resp.URL != "" {
				emit("FUNNEL_HELP_URL=%s", resp.URL)
			}
			cancel()
		}
		time.Sleep(5 * time.Second)
	}
}

// listenTailnet blocks until the tailnet-only HTTPS listener is up. It serves
// the same handler with the same Let's Encrypt certificate as Funnel mode,
// but only devices of the tailnet can connect. HTTPS being disabled for the
// tailnet is reported (TAILNET_ERROR) and retried, like a missing Funnel.
func listenTailnet(srv *tsnet.Server, lc *local.Client) net.Listener {
	lastMsg := ""
	for {
		// An earlier run in Funnel mode leaves its Funnel switch in the node's
		// stored serve config. Clear it first, so the node stops accepting
		// public traffic before the private listener comes up.
		err := disableFunnel(lc)
		if err != nil {
			err = fmt.Errorf("could not switch Funnel off: %w", err)
		} else {
			var ln net.Listener
			if ln, err = srv.ListenTLS("tcp", ":443"); err == nil {
				emit("TAILNET_LISTENING")
				return ln
			}
		}
		if msg := err.Error(); msg != lastMsg {
			lastMsg = msg
			emit("TAILNET_ERROR=%s", msg)
		}
		time.Sleep(5 * time.Second)
	}
}

// disableFunnel removes every Funnel permission from the node's serve config.
func disableFunnel(lc *local.Client) error {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	sc, err := lc.GetServeConfig(ctx)
	if err != nil {
		return err
	}
	if !clearFunnel(sc) {
		return nil
	}
	if err := lc.SetServeConfig(ctx, sc); err != nil {
		return err
	}
	emit("FUNNEL_DISABLED")
	return nil
}

// clearFunnel strips the Funnel permissions from sc and reports whether
// there were any.
func clearFunnel(sc *ipn.ServeConfig) bool {
	if sc == nil || len(sc.AllowFunnel) == 0 {
		return false
	}
	sc.AllowFunnel = nil
	return true
}

func warmCert(lc *local.Client, domain string) {
	backoff := 15 * time.Second
	for {
		emit("CERT_PROVISIONING=%s", domain)
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
		_, _, err := lc.CertPair(ctx, domain)
		cancel()
		if err == nil {
			emit("CERT_READY=%s", domain)
			return
		}
		emit("CERT_ERROR=%v", err)
		time.Sleep(backoff)
		// Stay well under Let's Encrypt's failed-validation limits.
		if backoff *= 2; backoff > 10*time.Minute {
			backoff = 10 * time.Minute
		}
	}
}
