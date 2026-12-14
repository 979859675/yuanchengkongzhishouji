package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/http"
	"time"
)

// The public routes, one function each. ServeHTTP in main.go only picks one.

// handleHealth answers "/" and "/health". Without a valid token it says only
// that the service is up; the phone's status is for paired clients.
func (a *App) handleHealth(w http.ResponseWriter, r *http.Request) {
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
		"mcpUrl":     a.baseURL(r) + "/mcp",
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
}

// handleResourceMetadata is the OAuth protected-resource document (RFC 9728).
func (a *App) handleResourceMetadata(w http.ResponseWriter, r *http.Request) {
	base := a.baseURL(r)
	writeJSON(w, http.StatusOK, map[string]any{
		"resource":                 base + "/mcp",
		"authorization_servers":    []string{base},
		"bearer_methods_supported": []string{"header"},
		"scopes_supported":         []string{"phone:read", "phone:control"},
	})
}

// handleServerMetadata is the OAuth authorization-server document (RFC 8414).
func (a *App) handleServerMetadata(w http.ResponseWriter, r *http.Request) {
	base := a.baseURL(r)
	writeJSON(w, http.StatusOK, map[string]any{
		"issuer":                                base,
		"device_authorization_endpoint":         base + "/oauth/device",
		"authorization_endpoint":                base + "/oauth/authorize",
		"token_endpoint":                        base + "/oauth/token",
		"registration_endpoint":                 base + "/oauth/register",
		"response_types_supported":              []string{"code"},
		"grant_types_supported":                 []string{"authorization_code", "refresh_token", deviceGrantType},
		"token_endpoint_auth_methods_supported": []string{"none", "client_secret_post", "client_secret_basic"},
		"code_challenge_methods_supported":      []string{"S256"},
		"scopes_supported":                      []string{"phone:read", "phone:control"},
	})
}

// registerResponse is the RFC 7591 section 3.2.1 client information response.
// ClientSecret is returned once here and never persisted in the clear; when it
// is issued, RFC 7591 requires client_secret_expires_at (0 = does not expire).
type registerResponse struct {
	ClientID                string   `json:"client_id"`
	ClientSecret            string   `json:"client_secret,omitempty"`
	ClientIDIssuedAt        int64    `json:"client_id_issued_at"`
	ClientSecretExpiresAt   *int64   `json:"client_secret_expires_at,omitempty"`
	ClientName              string   `json:"client_name"`
	RedirectURIs            []string `json:"redirect_uris"`
	GrantTypes              []string `json:"grant_types"`
	ResponseTypes           []string `json:"response_types"`
	TokenEndpointAuthMethod string   `json:"token_endpoint_auth_method"`
	CreatedAt               int64    `json:"created_at"`
}

// handleRegister is dynamic client registration (RFC 7591). Anyone can call
// it, so a registration is worth nothing until it is paired, and unpaired
// ones are capped.
func (a *App) handleRegister(w http.ResponseWriter, r *http.Request) {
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
	switch authMethod {
	case "none", "client_secret_post", "client_secret_basic":
	default:
		log.Printf("[OAuth] Rejected registration: unsupported token_endpoint_auth_method")
		writeJSON(w, http.StatusBadRequest, map[string]any{
			"error":             "invalid_client_metadata",
			"error_description": "unsupported token_endpoint_auth_method",
		})
		return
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
	// A device-only client has no browser callback.
	grants := []string{"authorization_code", "refresh_token"}
	responses := []string{"code"}
	if requested, ok := body["grant_types"].([]any); ok {
		device, code := false, false
		for _, g := range requested {
			device = device || g == deviceGrantType
			code = code || g == "authorization_code"
		}
		if device {
			if !code {
				grants = []string{"refresh_token"}
				responses = []string{}
				redirects = []string{}
			}
			grants = append(grants, deviceGrantType)
		}
	}
	if len(redirects) == 0 && len(responses) > 0 {
		log.Printf("[OAuth] Rejected registration: redirect_uris is required")
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid_redirect_uri", "error_description": "redirect_uris is required"})
		return
	}
	for _, ru := range redirects {
		if !validRedirectURI(ru) {
			log.Printf("[OAuth] Rejected registration: unsupported redirect_uri")
			writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid_redirect_uri", "error_description": "unsupported redirect_uri: " + ru})
			return
		}
	}
	rec := OAuthClient{
		ClientID:                clientID,
		SecretRequired:          clientSecret != "",
		ClientName:              clientName,
		RedirectURIs:            redirects,
		GrantTypes:              grants,
		ResponseTypes:           responses,
		TokenEndpointAuthMethod: authMethod,
		CreatedAt:               a.now().Unix(),
	}
	if clientSecret != "" {
		rec.ClientSecretHash = tokenHash(clientSecret)
	}
	a.mu.Lock()
	a.state.Clients[clientID] = rec
	pruned := a.pruneUnlinkedLocked(clientID)
	saveErr := a.saveStateLocked()
	a.mu.Unlock()
	// The answer is the only place the secret itself appears.
	resp := registerResponse{
		ClientID:                rec.ClientID,
		ClientSecret:            clientSecret,
		ClientIDIssuedAt:        rec.CreatedAt,
		ClientName:              rec.ClientName,
		RedirectURIs:            rec.RedirectURIs,
		GrantTypes:              rec.GrantTypes,
		ResponseTypes:           rec.ResponseTypes,
		TokenEndpointAuthMethod: rec.TokenEndpointAuthMethod,
		CreatedAt:               rec.CreatedAt,
	}
	if clientSecret != "" {
		var never int64
		resp.ClientSecretExpiresAt = &never
	}
	log.Printf("[OAuth] Registered client %s (auth=%s, redirects=%d)", clientID, authMethod, len(redirects))
	if saveErr != nil {
		log.Printf("[OAuth] Registered client %s but could not persist state: %v", clientID, saveErr)
	}
	if pruned > 0 {
		log.Printf("[OAuth] Dropped %d unpaired registration(s) over the limit of %d", pruned, maxUnlinkedClients)
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusCreated, resp)
}

// handleMCP serves the MCP endpoint to a paired client: POST carries JSON-RPC,
// GET opens the server-to-client event stream, DELETE ends a session. It
// reports false for any other method, which the caller answers as not found.
func (a *App) handleMCP(w http.ResponseWriter, r *http.Request) bool {
	caller, ok := a.authenticateBearer(r)
	if !ok {
		setCORS(w)
		w.Header().Set("WWW-Authenticate", fmt.Sprintf(`Bearer resource_metadata="%s/.well-known/oauth-protected-resource"`, a.baseURL(r)))
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "unauthorized"})
		return true
	}
	if a.isPaused() {
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{
			"error":   "server_paused",
			"message": pausedMessage,
		})
		return true
	}
	if r.Method == http.MethodDelete {
		setCORS(w)
		w.WriteHeader(http.StatusOK)
		return true
	}
	switch r.Method {
	case http.MethodGet:
		a.serveMCPStream(w, r)
		return true
	case http.MethodPost:
		a.serveMCPPost(w, r, caller)
		return true
	}
	return false
}

// serveMCPStream keeps the event stream open until the client goes away.
// DroidPod has nothing to push on it; the pings keep proxies from closing it.
func (a *App) serveMCPStream(w http.ResponseWriter, r *http.Request) {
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

// serveMCPPost answers one JSON-RPC message or a batch of them.
func (a *App) serveMCPPost(w http.ResponseWriter, r *http.Request, caller rpcCaller) {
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
}
