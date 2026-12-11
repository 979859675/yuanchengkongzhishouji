package main

import (
	"crypto/subtle"
	"encoding/json"
	"log"
	"net/http"
	"net/url"
	"sort"
	"strings"
	"time"
)

// Token lifetimes.
const (
	authCodeTTL    = 5 * time.Minute
	accessTokenTTL = 30 * 24 * time.Hour
	// refreshTokenTTL is how long a refresh token that is never used stays
	// valid. Every refresh hands out a new one, so a client that connects at
	// least this often never has to pair again.
	refreshTokenTTL = 90 * 24 * time.Hour
	// refreshReuseGrace is how long a refresh token keeps working after it
	// has been exchanged. A client whose answer was lost, or which refreshes
	// from two processes at once, gets a second chance instead of having to
	// pair again; a token copied from an old backup does not.
	refreshReuseGrace = 60 * time.Second
	// maxTokensPerClient bounds the access tokens one client can hold at a
	// time. The oldest are dropped first.
	maxTokensPerClient = 16
)

func oauthError(w http.ResponseWriter, status int, code, desc string) {
	body := map[string]any{"error": code}
	if desc != "" {
		body["error_description"] = desc
	}
	writeJSON(w, status, body)
}

// parseTokenForm reads the token request, which clients send as a form or as JSON.
func parseTokenForm(r *http.Request, raw []byte) url.Values {
	form := url.Values{}
	if strings.Contains(r.Header.Get("Content-Type"), "application/json") {
		var m map[string]string
		_ = json.Unmarshal(raw, &m)
		for k, v := range m {
			form.Set(k, v)
		}
		return form
	}
	form, _ = url.ParseQuery(string(raw))
	return form
}

// clientCredentials returns the client id and secret a token request carries,
// from HTTP Basic (client_secret_basic) or the body (client_secret_post).
func clientCredentials(r *http.Request, form url.Values) (id, secret string, secretSent bool) {
	if user, pass, ok := r.BasicAuth(); ok {
		// RFC 6749 2.3.1: both parts are form-encoded inside Basic.
		if u, err := url.QueryUnescape(user); err == nil {
			user = u
		}
		if p, err := url.QueryUnescape(pass); err == nil {
			pass = p
		}
		return user, pass, true
	}
	_, secretSent = form["client_secret"]
	return form.Get("client_id"), form.Get("client_secret"), secretSent
}

// clientAuthProblemLocked checks the caller against the client a code or a
// refresh token belongs to, and returns what is wrong, or "". A client id
// that is sent must be the right one. A secret must be right when it is
// sent, and must be sent by clients registered with one since it is checked
// (see OAuthClient.SecretRequired). The caller holds a.mu.
func (a *App) clientAuthProblemLocked(owner, sentID, sentSecret string, secretSent bool) string {
	if sentID != "" && sentID != owner {
		return "client mismatch"
	}
	client, ok := a.state.Clients[owner]
	if !ok {
		return "unknown client"
	}
	if client.ClientSecret == "" {
		return ""
	}
	if !secretSent {
		if client.SecretRequired {
			return "client_secret is required"
		}
		return ""
	}
	if subtle.ConstantTimeCompare([]byte(sentSecret), []byte(client.ClientSecret)) != 1 {
		return "client_secret does not match"
	}
	return ""
}

// refreshUsable reports whether a record's refresh token can still be
// exchanged at now.
func refreshUsable(t TokenRecord, now time.Time) bool {
	ms := now.UnixMilli()
	if t.RefreshToken == "" {
		return false
	}
	if t.RefreshRetiredAt > 0 && ms > t.RefreshRetiredAt {
		return false
	}
	return t.RefreshExpiresAt == 0 || ms <= t.RefreshExpiresAt
}

// adoptLegacyTokensLocked gives refresh tokens stored before they expired
// the same lifetime a new one gets, counted from now. The caller holds a.mu.
func (a *App) adoptLegacyTokensLocked(now time.Time) {
	for tok, t := range a.state.Tokens {
		if t.RefreshToken != "" && t.RefreshExpiresAt == 0 {
			t.RefreshExpiresAt = now.Add(refreshTokenTTL).UnixMilli()
			a.state.Tokens[tok] = t
		}
	}
}

// purgeTokensLocked drops records that can do nothing any more: the access
// token has expired and the refresh token cannot be exchanged. It returns
// how many it dropped. The caller holds a.mu.
func (a *App) purgeTokensLocked(now time.Time) int {
	ms := now.UnixMilli()
	dropped := 0
	for tok, t := range a.state.Tokens {
		if t.ExpiresAt > 0 && ms > t.ExpiresAt && !refreshUsable(t, now) {
			delete(a.state.Tokens, tok)
			dropped++
		}
	}
	return dropped
}

// issueTokensLocked stores a new access and refresh token for a client and
// keeps that client within maxTokensPerClient. The caller holds a.mu and
// saves the state.
func (a *App) issueTokensLocked(clientID, scope string, now time.Time) (access, refresh string) {
	access = "at_" + randomB64(32)
	refresh = "rt_" + randomB64(32)
	a.state.Tokens[access] = TokenRecord{
		ClientID:         clientID,
		Scope:            scope,
		RefreshToken:     refresh,
		ExpiresAt:        now.Add(accessTokenTTL).UnixMilli(),
		RefreshExpiresAt: now.Add(refreshTokenTTL).UnixMilli(),
	}
	a.purgeTokensLocked(now)

	var own []string
	for tok, t := range a.state.Tokens {
		if t.ClientID == clientID && tok != access {
			own = append(own, tok)
		}
	}
	if excess := len(own) + 1 - maxTokensPerClient; excess > 0 {
		sort.Slice(own, func(i, j int) bool {
			ti, tj := a.state.Tokens[own[i]], a.state.Tokens[own[j]]
			if ti.ExpiresAt != tj.ExpiresAt {
				return ti.ExpiresAt < tj.ExpiresAt
			}
			return own[i] < own[j]
		})
		for _, tok := range own[:excess] {
			delete(a.state.Tokens, tok)
		}
	}
	return access, refresh
}

func writeTokens(w http.ResponseWriter, access, refresh, scope string) {
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, map[string]any{
		"access_token":  access,
		"token_type":    "Bearer",
		"expires_in":    int64(accessTokenTTL / time.Second),
		"refresh_token": refresh,
		"scope":         scope,
	})
}

func (a *App) handleToken(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"error": "method_not_allowed"})
		return
	}
	if a.isPaused() {
		oauthError(w, http.StatusServiceUnavailable, "temporarily_unavailable", pausedMessage)
		return
	}
	raw, err := readBody(w, r, maxTokenBody, a.bodyTimeout)
	if err != nil {
		oauthError(w, bodyErrorStatus(err), "invalid_request", err.Error())
		return
	}
	form := parseTokenForm(r, raw)
	switch form.Get("grant_type") {
	case "authorization_code":
		a.exchangeCode(w, r, form)
	case "refresh_token":
		a.exchangeRefresh(w, r, form)
	default:
		oauthError(w, http.StatusBadRequest, "unsupported_grant_type", "")
	}
}

func (a *App) exchangeCode(w http.ResponseWriter, r *http.Request, form url.Values) {
	code := form.Get("code")
	verifier := form.Get("code_verifier")
	sentID, sentSecret, secretSent := clientCredentials(r, form)
	now := a.now()

	a.mu.Lock()
	defer a.mu.Unlock()
	// A code is single-use: it is gone after the first attempt to redeem it,
	// whether or not that attempt succeeds.
	rec, ok := a.authCodes[code]
	delete(a.authCodes, code)
	if !ok || now.UnixMilli() > rec.ExpiresAt {
		oauthError(w, http.StatusBadRequest, "invalid_grant", "")
		return
	}
	if problem := a.clientAuthProblemLocked(rec.ClientID, sentID, sentSecret, secretSent); problem != "" {
		status, code := http.StatusBadRequest, "invalid_grant"
		if strings.HasPrefix(problem, "client_secret") {
			status, code = http.StatusUnauthorized, "invalid_client"
		}
		oauthError(w, status, code, problem)
		return
	}
	// OAuth 2.1 clients leave redirect_uri out of the token request, since
	// PKCE already ties the code to the client that asked for it. One that
	// does send it must send the one the code was issued for.
	if ru, sent := form["redirect_uri"]; sent && (len(ru) != 1 || ru[0] != rec.RedirectURI) {
		oauthError(w, http.StatusBadRequest, "invalid_grant", "redirect_uri does not match the authorization request")
		return
	}
	// PKCE is not optional: every code was issued against an S256
	// challenge, and only the verifier behind it redeems the code.
	if verifier == "" {
		oauthError(w, http.StatusBadRequest, "invalid_grant", "code_verifier is required (PKCE S256)")
		return
	}
	if rec.CodeChallenge == "" ||
		subtle.ConstantTimeCompare([]byte(sha256B64(verifier)), []byte(rec.CodeChallenge)) != 1 {
		oauthError(w, http.StatusBadRequest, "invalid_grant", "PKCE verification failed")
		return
	}
	access, refresh := a.issueTokensLocked(rec.ClientID, rec.Scope, now)
	_ = a.saveStateLocked()
	log.Printf("[OAuth] Issued token for client=%s", rec.ClientID)
	writeTokens(w, access, refresh, rec.Scope)
}

// exchangeRefresh trades a refresh token for a new access token and a new
// refresh token. The old refresh token stops working after refreshReuseGrace;
// the old access token is left to run out by itself, so a client that
// refreshed in one process does not cut off another that still holds it.
func (a *App) exchangeRefresh(w http.ResponseWriter, r *http.Request, form url.Values) {
	rt := form.Get("refresh_token")
	sentID, sentSecret, secretSent := clientCredentials(r, form)
	now := a.now()

	a.mu.Lock()
	defer a.mu.Unlock()
	var matched *TokenRecord
	if rt != "" {
		for _, t := range a.state.Tokens {
			if t.RefreshToken == rt && refreshUsable(t, now) {
				cp := t
				matched = &cp
				break
			}
		}
	}
	if matched == nil {
		oauthError(w, http.StatusBadRequest, "invalid_grant", "")
		return
	}
	if problem := a.clientAuthProblemLocked(matched.ClientID, sentID, sentSecret, secretSent); problem != "" {
		status, code := http.StatusBadRequest, "invalid_grant"
		if strings.HasPrefix(problem, "client_secret") {
			status, code = http.StatusUnauthorized, "invalid_client"
		}
		oauthError(w, status, code, problem)
		return
	}
	// Retire the token that was just used, on every record that carries it:
	// before rotation each refresh stored the same one again. The time is
	// set once, so using it again inside the grace does not extend it.
	retireAt := now.Add(refreshReuseGrace).UnixMilli()
	for tok, t := range a.state.Tokens {
		if t.RefreshToken == rt && t.RefreshRetiredAt == 0 {
			t.RefreshRetiredAt = retireAt
			a.state.Tokens[tok] = t
		}
	}
	access, refresh := a.issueTokensLocked(matched.ClientID, matched.Scope, now)
	_ = a.saveStateLocked()
	writeTokens(w, access, refresh, matched.Scope)
}
