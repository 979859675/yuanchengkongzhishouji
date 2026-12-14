package main

import (
	"bytes"
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"html"
	"io"
	"log"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// Pairing-code attempt limits. A 6-digit code has only 10^6 values, so the
// guess rate is what protects it: once the free attempts are used up, each
// further failure doubles the lockout until it reaches pairingMaxLockout
// (about 96 guesses a day at the cap).
const (
	pairingFreeAttempts = 5
	pairingBaseLockout  = 30 * time.Second
	pairingMaxLockout   = 15 * time.Minute
	pairingFailureDecay = time.Hour
)

type pairingResult int

const (
	pairingOK pairingResult = iota
	pairingMismatch
	pairingLocked
	pairingUnavailable
)

func isSixDigits(s string) bool {
	if len(s) != 6 {
		return false
	}
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

// normalizePairingCode drops the separators people type when copying the
// "123 456" form shown in the app.
func normalizePairingCode(s string) string {
	return strings.NewReplacer(" ", "", "-", "", "\t", "").Replace(strings.TrimSpace(s))
}

// fetchPairingCode asks the Android app for the code it is displaying.
func (a *App) fetchPairingCode() (string, error) {
	res, err := a.callPhoneRPC(context.Background(), "pairing_code", nil)
	if err != nil {
		return "", err
	}
	var out struct {
		Code string `json:"code"`
	}
	if err := json.Unmarshal(res, &out); err != nil {
		return "", err
	}
	if !isSixDigits(out.Code) {
		return "", errors.New("phone returned no pairing code")
	}
	return out.Code, nil
}

// checkPairingCode verifies input against the app's code. The lockout check
// and the failure bookkeeping happen under one lock so concurrent guesses
// cannot all slip through before the first one is counted. When the result
// is pairingLocked, the duration is how long the caller has to wait.
func (a *App) checkPairingCode(input string) (pairingResult, time.Duration) {
	want, err := a.pairingCode()
	available := err == nil && isSixDigits(want)
	got := normalizePairingCode(input)
	now := a.now()

	a.mu.Lock()
	defer a.mu.Unlock()

	if now.Before(a.pairLockedUntil) {
		return pairingLocked, a.pairLockedUntil.Sub(now)
	}
	if !available {
		// Fail closed: without the phone's code nothing can be approved.
		return pairingUnavailable, 0
	}
	if a.pairFailures > 0 && now.Sub(a.pairLastFailure) > pairingFailureDecay {
		a.pairFailures = 0
	}
	if subtle.ConstantTimeCompare([]byte(got), []byte(want)) == 1 {
		if a.pairFailures != 0 {
			a.pairFailures = 0
			a.savePairingLocked()
		}
		return pairingOK, 0
	}

	a.pairFailures++
	a.pairLastFailure = now
	if a.pairFailures < pairingFreeAttempts {
		a.savePairingLocked()
		return pairingMismatch, 0
	}
	lock := pairingMaxLockout
	if shift := a.pairFailures - pairingFreeAttempts; shift < 5 {
		lock = pairingBaseLockout << shift
	}
	a.pairLockedUntil = now.Add(lock)
	a.savePairingLocked()
	return pairingLocked, lock
}

// pairingStatusLocked reports the limiter for the app. The count is shown as
// zero once it is old enough that the next attempt would reset it. The caller
// holds a.mu.
func (a *App) pairingStatusLocked() controlPairing {
	now := a.now()
	var p controlPairing
	if a.pairFailures > 0 && now.Sub(a.pairLastFailure) <= pairingFailureDecay {
		p.Failures = a.pairFailures
	}
	if left := a.pairLockedUntil.Sub(now); left > 0 {
		p.LockedForMS = left.Milliseconds()
	}
	return p
}

// unlockPairing lifts the lockout and forgets the wrong codes counted so far.
// Only the app can ask for it, over the local link: the person holding the
// phone is the one the limiter protects. It returns the count it cleared.
func (a *App) unlockPairing() int {
	a.mu.Lock()
	defer a.mu.Unlock()
	cleared := a.pairFailures
	a.pairFailures = 0
	a.pairLastFailure = time.Time{}
	a.pairLockedUntil = time.Time{}
	a.savePairingLocked()
	return cleared
}

// pairingState is the part of the attempt limiter that is written to disk.
type pairingState struct {
	Failures      int   `json:"failures"`
	LastFailureMS int64 `json:"last_failure_ms"`
	LockedUntilMS int64 `json:"locked_until_ms,omitempty"`
}

// savePairingLocked stores the limiter with the rest of the state. It is
// written when the count changes, which the limiter itself keeps rare: a wrong
// code during a lockout changes nothing. The caller holds a.mu.
func (a *App) savePairingLocked() {
	if a.pairFailures == 0 {
		if a.state.Pairing == nil {
			return
		}
		a.state.Pairing = nil
	} else {
		p := &pairingState{Failures: a.pairFailures, LastFailureMS: a.pairLastFailure.UnixMilli()}
		if !a.pairLockedUntil.IsZero() {
			p.LockedUntilMS = a.pairLockedUntil.UnixMilli()
		}
		a.state.Pairing = p
	}
	if err := a.saveStateLocked(); err != nil {
		log.Printf("[OAuth] Could not store the pairing attempt count: %v", err)
	}
}

// restorePairingLocked brings the limiter back after a restart. Times that
// cannot be right, which a changed clock or a damaged file can produce, are
// pulled back to what the limiter could have set itself, so a bad value can
// neither lock pairing for longer than the cap nor keep the count forever.
// The caller holds a.mu.
func (a *App) restorePairingLocked() {
	p := a.state.Pairing
	if p == nil || p.Failures <= 0 {
		a.state.Pairing = nil
		return
	}
	now := a.now()
	a.pairFailures = p.Failures
	a.pairLastFailure = time.UnixMilli(p.LastFailureMS)
	if a.pairLastFailure.After(now) {
		a.pairLastFailure = now
	}
	if p.LockedUntilMS > 0 {
		a.pairLockedUntil = time.UnixMilli(p.LockedUntilMS)
		if limit := now.Add(pairingMaxLockout); a.pairLockedUntil.After(limit) {
			a.pairLockedUntil = limit
		}
	}
}

// validRedirectURI rejects redirect targets that can never be a legitimate
// OAuth callback. Custom app schemes (cursor://, vscode://, ...) are allowed.
func validRedirectURI(raw string) bool {
	u, err := url.Parse(raw)
	if err != nil || u.Scheme == "" || u.Fragment != "" {
		return false
	}
	switch strings.ToLower(u.Scheme) {
	case "javascript", "data", "vbscript", "file", "blob", "about":
		return false
	case "http", "https":
		return u.Host != ""
	}
	return true
}

func isLoopbackHost(h string) bool {
	return h == "localhost" || h == "127.0.0.1" || h == "::1"
}

// redirectAllowed reports whether redirectURI is one the client registered.
// Loopback redirects match on any port (RFC 8252 section 7.3), since native
// clients pick an ephemeral port per login.
func redirectAllowed(c OAuthClient, redirectURI string) bool {
	got, err := url.Parse(redirectURI)
	if err != nil {
		return false
	}
	for _, reg := range c.RedirectURIs {
		if reg == redirectURI {
			return true
		}
		want, err := url.Parse(reg)
		if err != nil {
			continue
		}
		if want.Scheme == "http" && got.Scheme == "http" &&
			isLoopbackHost(want.Hostname()) && want.Hostname() == got.Hostname() &&
			want.Path == got.Path && want.RawQuery == got.RawQuery {
			return true
		}
	}
	return false
}

// pkceProblem explains why an authorization request does not meet the PKCE
// requirement, or returns "" when it does. An S256 challenge is the
// unpadded base64url form of a SHA-256 digest: always 43 characters.
func pkceProblem(cat *catalog, challenge, method string) string {
	if challenge == "" {
		return cat.T("err_pkce_missing")
	}
	if method != "S256" {
		return cat.T("err_pkce_method")
	}
	if len(challenge) != 43 {
		return cat.T("err_pkce_invalid")
	}
	for i := 0; i < len(challenge); i++ {
		c := challenge[i]
		if !(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_') {
			return cat.T("err_pkce_invalid")
		}
	}
	return ""
}

type consentData struct {
	UserCode            string
	ClientName          string
	ClientID            string
	RedirectURI         string
	State               string
	CodeChallenge       string
	CodeChallengeMethod string
	Scope               string
	Error               string
	Fatal               bool
}

// The page is assembled by hand rather than with html/template: the template
// package's reflection stops the linker from dropping unused methods, which
// costs about 7 MB in the Android binary. Every value goes through esc().
const consentBrandMark = `<div class="brand"><svg class="mark" viewBox="0 0 40 40" width="32" height="32" aria-hidden="true"><rect width="40" height="40" rx="9" fill="#141619" stroke="#2A3038"/><path d="M13.5 9.8 L15.5 13.4 M26.5 9.8 L24.5 13.4" stroke="#3FB950" stroke-width="1.8" stroke-linecap="round"/><path d="M9.5 21.6 A10.5 9.2 0 0 1 30.5 21.6 Z" fill="#3FB950"/><circle cx="15.5" cy="18.6" r="1.35" fill="#141619"/><circle cx="24.5" cy="18.6" r="1.35" fill="#141619"/><rect x="9.5" y="24.2" width="21" height="6.2" rx="3.1" fill="#F1F3F5"/><circle cx="13.2" cy="27.3" r="1.3" fill="#3FB950"/><rect x="21.5" y="26.1" width="5.8" height="1" rx="0.5" fill="#2A3038"/><rect x="21.5" y="27.9" width="5.8" height="1" rx="0.5" fill="#2A3038"/></svg>`

const consentHeadPrefix = `<!doctype html>
<html lang="`

const consentHeadMid = `"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="robots" content="noindex">
<meta name="color-scheme" content="dark">
<title>`

const consentHeadStyle = `</title>
<style>
*{box-sizing:border-box}
::selection{background:rgba(63,185,80,.28);color:#f1f3f5}
body{font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,Helvetica,Arial,sans-serif;background:#141619;color:#f1f3f5;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:20px;-webkit-font-smoothing:antialiased}
.card{background:#1c2026;border:1px solid #2a3038;border-radius:14px;padding:24px;max-width:416px;width:100%}
.brand{display:flex;align-items:center;gap:12px;margin:0 0 14px}
.mark{flex:none;display:block}
h1{margin:0;font-size:19px;font-weight:600;letter-spacing:-.01em;line-height:1.25}
p{color:#9aa4b0;font-size:14px;line-height:1.55;margin:0}
p strong{color:#f1f3f5;font-weight:600}
dl{margin:18px 0;padding:12px 14px;background:#141619;border:1px solid #2a3038;border-radius:10px;font-size:12.5px}
dt{color:#9aa4b0;font-size:12px;margin-bottom:2px}
dd{margin:0 0 10px;color:#e6edf3;word-break:break-all;font-family:ui-monospace,SFMono-Regular,Menlo,monospace;font-size:12.5px}
dd:last-child{margin-bottom:0}
label{display:block;font-size:13px;font-weight:600;color:#e6edf3;margin-bottom:8px}
input[type=text]{width:100%;padding:14px;border-radius:10px;border:1px solid #353d47;background:#141619;color:#f1f3f5;caret-color:#3fb950;font:700 26px ui-monospace,SFMono-Regular,Menlo,monospace;font-variant-numeric:tabular-nums;letter-spacing:.26em;text-align:center}
input[type=text]::placeholder{color:#8b96a3}
input[type=text]:focus{outline:2px solid #3fb950;outline-offset:1px;border-color:transparent}
.hint{font-size:12px;color:#9aa4b0;margin-top:8px}
.err{margin:0 0 16px;padding:12px 14px;border-radius:10px;border:1px solid #543d1d;background:#292014;color:#f0b072;font-size:13px;line-height:1.5}
button{width:100%;margin-top:18px;padding:13px 16px;min-height:48px;border-radius:10px;border:0;background:#1f7a31;color:#fff;font-weight:600;font-size:15px;cursor:pointer;transition:background-color .12s ease}
button:hover{background:#196829}
button:focus-visible{outline:2px solid #56d364;outline-offset:2px}
.foot{margin-top:16px;padding-top:12px;border-top:1px solid #2a3038;font-size:12px;color:#8b96a3;text-align:center}
@media (prefers-reduced-motion:reduce){button{transition:none}}
</style></head><body><main class="card">
`

var esc = html.EscapeString

func consentHeadHTML(cat *catalog) string {
	return consentHeadPrefix + esc(cat.Lang) + consentHeadMid + esc(cat.T("page_title")) + consentHeadStyle
}

// consentIntroHTML escapes both the translation template and the client name
// before placing the client name inside <strong>, so a translation cannot
// inject HTML.
func consentIntroHTML(cat *catalog, clientName, scope string) string {
	key := "consent_intro_read"
	if scopeAllowsControl(scope) {
		key = "consent_intro_full"
	}
	tmpl := esc(cat.T(key))
	strongName := "<strong>" + esc(clientName) + "</strong>"
	if strings.Contains(tmpl, "%s") {
		return strings.Replace(tmpl, "%s", strongName, 1)
	}
	return strongName + " " + tmpl
}

func renderConsent(w http.ResponseWriter, status int, cat *catalog, d consentData) {
	if cat == nil {
		cat = defaultCatalog
	}
	var b strings.Builder
	b.WriteString(consentHeadHTML(cat))
	if d.Fatal {
		b.WriteString(consentBrandMark + "<h1>" + esc(cat.T("fatal_heading")) + "</h1></div>\n<p>" + esc(d.Error) + "</p>")
	} else {
		name := esc(d.ClientName)
		b.WriteString(consentBrandMark + "<h1>" + esc(cat.T("consent_heading")) + "</h1></div>\n")
		b.WriteString("<p>" + consentIntroHTML(cat, d.ClientName, d.Scope) + "</p>\n")
		b.WriteString("<dl>\n<dt>" + esc(cat.T("label_client")) + "</dt><dd>" + name + "</dd>\n")
		if d.UserCode != "" {
			b.WriteString("<dt>" + esc(cat.T("label_request_code")) + "</dt><dd>" + esc(d.UserCode) + "</dd>")
		} else {
			b.WriteString("<dt>" + esc(cat.T("label_returns_to")) + "</dt><dd>" + esc(d.RedirectURI) + "</dd>\n")
		}
		b.WriteString("<dt>" + esc(cat.T("label_permissions")) + "</dt><dd>" + esc(d.Scope) + "</dd>\n</dl>\n")
		if d.Error != "" {
			b.WriteString(`<div class="err" role="alert">` + esc(d.Error) + "</div>\n")
		}
		if d.UserCode != "" {
			b.WriteString(`<p>` + esc(cat.T("device_verify_warning")) + `</p><br>
<form method="POST" action="/oauth/verify" autocomplete="off"><input type="hidden" name="user_code" value="` + esc(d.UserCode) + `">`)
		} else {
			b.WriteString(`<form method="POST" action="/oauth/authorize" autocomplete="off">` + "\n")
			for _, f := range [][2]string{
				{"client_id", d.ClientID},
				{"redirect_uri", d.RedirectURI},
				{"state", d.State},
				{"code_challenge", d.CodeChallenge},
				{"code_challenge_method", d.CodeChallengeMethod},
				{"scope", d.Scope},
			} {
				b.WriteString(`<input type="hidden" name="` + f[0] + `" value="` + esc(f[1]) + `">` + "\n")
			}
		}
		b.WriteString(`<label for="pairing_code">` + esc(cat.T("label_pairing_code")) + `</label>
<input type="text" id="pairing_code" name="pairing_code" inputmode="numeric" pattern="[0-9 ]*" maxlength="7" autocomplete="one-time-code" placeholder="000 000" required autofocus>
<p class="hint">` + esc(cat.T("pairing_code_hint")) + `</p>
<button type="submit">` + esc(cat.T("btn_approve")) + `</button>`)
		if d.UserCode != "" {
			b.WriteString(`<button style="background:#353d47" name="deny" value="1" formnovalidate>` + esc(cat.T("btn_decline")) + `</button>`)
		}
		b.WriteString("</form>")
	}
	writeConsentPage(w, status, cat, b.String(), d.UserCode != "")
}

func writeConsentPage(w http.ResponseWriter, status int, cat *catalog, page string, device bool) {
	if cat == nil {
		cat = defaultCatalog
	}
	footKey := "footer_pkce"
	if device {
		footKey = "footer_device"
	}
	tail := "\n<div class=\"foot\">" + esc(cat.T(footKey)) + "</div>\n</main></body></html>"

	h := w.Header()
	h.Set("Content-Type", "text/html; charset=utf-8")
	h.Set("Cache-Control", "no-store")
	h.Set("Vary", "Accept-Language")
	h.Set("X-Frame-Options", "DENY")
	h.Set("Referrer-Policy", "no-referrer")
	w.WriteHeader(status)
	_, _ = io.WriteString(w, page+tail)
}

// formatWait rounds a lockout up to whole seconds, or whole minutes from one
// minute on, so the page never tells the user to come back too early.
func formatWait(d time.Duration) string {
	return formatWaitWith(defaultCatalog, d)
}

func formatWaitWith(cat *catalog, d time.Duration) string {
	if cat == nil {
		cat = defaultCatalog
	}
	secs := int((d + time.Second - 1) / time.Second)
	if secs < 1 {
		secs = 1
	}
	if secs < 60 {
		if secs == 1 {
			return cat.T("wait_second_one")
		}
		return cat.Tf("wait_second_other", secs)
	}
	mins := (secs + 59) / 60
	if mins == 1 {
		return cat.T("wait_minute_one")
	}
	return cat.Tf("wait_minute_other", mins)
}

// isDroidPodClientID reports whether id has the exact shape produced by
// handleRegister ("client_" followed by 16 unpadded base64url characters).
func isDroidPodClientID(id string) bool {
	const prefix = "client_"
	if len(id) != len(prefix)+16 || !strings.HasPrefix(id, prefix) {
		return false
	}
	for i := len(prefix); i < len(id); i++ {
		c := id[i]
		if !(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_') {
			return false
		}
	}
	return true
}

// describeClientIDForLog classifies an unrecognized client_id for diagnostics
// without echoing any caller-chosen text into the log.
func describeClientIDForLog(id string) string {
	if id == "" {
		return "client_id=missing"
	}
	if isDroidPodClientID(id) {
		return fmt.Sprintf("format=droidpod, hash=%s", tokenHash(id)[len(hashPrefix):len(hashPrefix)+8])
	}
	lower := strings.ToLower(id)
	if strings.HasPrefix(lower, "https://") || strings.HasPrefix(lower, "http://") {
		return fmt.Sprintf("format=url, len=%d", len(id))
	}
	return fmt.Sprintf("format=other, len=%d", len(id))
}

func (a *App) handleAuthorize(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet && r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"error": "method_not_allowed"})
		return
	}
	cat := catalogForRequest(r)
	// Request parameters come from the query on GET and from the form the
	// consent page posts back, so one reader covers both.
	if a.isPaused() {
		// The kill switch also closes the door to new clients, before any
		// request parameter is looked at.
		renderConsent(w, http.StatusServiceUnavailable, cat, consentData{Fatal: true, Error: cat.T("err_paused")})
		return
	}
	if r.Method == http.MethodPost {
		// The consent form is a handful of short fields.
		raw, err := readBody(w, r, maxAuthorizeBody, a.bodyTimeout)
		if err != nil {
			renderConsent(w, bodyErrorStatus(err), cat, consentData{Fatal: true,
				Error: cat.T("err_body_unreadable")})
			return
		}
		r.Body = io.NopCloser(bytes.NewReader(raw))
	}
	_ = r.ParseForm()
	d := consentData{
		ClientID:            r.Form.Get("client_id"),
		RedirectURI:         r.Form.Get("redirect_uri"),
		State:               r.Form.Get("state"),
		CodeChallenge:       r.Form.Get("code_challenge"),
		CodeChallengeMethod: r.Form.Get("code_challenge_method"),
		Scope:               r.Form.Get("scope"),
	}
	// What is shown, approved and stored is the scope DroidPod enforces, not
	// the raw request.
	d.Scope = normalizeScope(d.Scope)

	// The client and its redirect target are checked before anything else:
	// until they are known-good, errors must not be sent to redirect_uri.
	a.mu.Lock()
	client, known := a.state.Clients[d.ClientID]
	registeredCount := len(a.state.Clients)
	readOnly := a.stateReadOnly
	a.mu.Unlock()
	if !known {
		log.Printf("[OAuth] Rejected authorization: unknown client (%s, registered=%d, state_read_only=%v)",
			describeClientIDForLog(d.ClientID), registeredCount, readOnly)
		renderConsent(w, http.StatusBadRequest, cat, consentData{Fatal: true,
			Error: cat.T("err_client_unregistered")})
		return
	}
	if !redirectAllowed(client, d.RedirectURI) {
		log.Printf("[OAuth] Rejected authorization: redirect_uri not registered (client=%s, registered_redirects=%d, redirect_present=%v)",
			d.ClientID, len(client.RedirectURIs), d.RedirectURI != "")
		renderConsent(w, http.StatusBadRequest, cat, consentData{Fatal: true,
			Error: cat.T("err_redirect_not_registered")})
		return
	}
	d.ClientName = client.ClientName
	if d.ClientName == "" {
		d.ClientName = d.ClientID
	}

	// PKCE with S256 is required, on the page request and again on the form
	// post. A missing method is not read as S256: RFC 7636 defines the default
	// as "plain", which is exactly what must not get through.
	if msg := pkceProblem(cat, d.CodeChallenge, d.CodeChallengeMethod); msg != "" {
		log.Printf("[OAuth] Rejected authorization without PKCE S256 (client=%s)", d.ClientID)
		renderConsent(w, http.StatusBadRequest, cat, consentData{Fatal: true, Error: msg})
		return
	}

	if r.Method == http.MethodGet {
		renderConsent(w, http.StatusOK, cat, d)
		return
	}

	if !a.approvePairing(w, cat, d, r.PostForm.Get("pairing_code")) {
		return
	}

	u, err := url.Parse(d.RedirectURI)
	if err != nil {
		renderConsent(w, http.StatusBadRequest, cat, consentData{Fatal: true, Error: cat.T("err_redirect_invalid")})
		return
	}
	code := randomB64(24)
	a.mu.Lock()
	a.authCodes[code] = AuthCodeRecord{
		ClientID:      d.ClientID,
		RedirectURI:   d.RedirectURI,
		CodeChallenge: d.CodeChallenge,
		Scope:         d.Scope,
		ExpiresAt:     a.now().Add(authCodeTTL).UnixMilli(),
	}
	a.mu.Unlock()
	q := u.Query()
	q.Set("code", code)
	if d.State != "" {
		q.Set("state", d.State)
	}
	u.RawQuery = q.Encode()
	log.Printf("[OAuth] Approved client=%s", d.ClientID)
	http.Redirect(w, r, u.String(), http.StatusFound)
}

func (a *App) approvePairing(w http.ResponseWriter, cat *catalog, d consentData, input string) bool {
	switch res, wait := a.checkPairingCode(input); res {
	case pairingOK:
		return true
	case pairingLocked:
		log.Printf("[OAuth] Pairing locked out for %s (client=%s)", wait.Round(time.Second), d.ClientID)
		w.Header().Set("Retry-After", strconv.Itoa(int(wait/time.Second)+1))
		d.Error = cat.Tf("err_pairing_locked", formatWaitWith(cat, wait))
		renderConsent(w, http.StatusTooManyRequests, cat, d)
		return false
	case pairingUnavailable:
		log.Printf("[OAuth] Pairing code unavailable (client=%s)", d.ClientID)
		d.Error = cat.T("err_pairing_unavailable")
		renderConsent(w, http.StatusServiceUnavailable, cat, d)
		return false
	default:
		log.Printf("[OAuth] Pairing code mismatch (client=%s)", d.ClientID)
		d.Error = cat.T("err_pairing_mismatch")
		renderConsent(w, http.StatusUnauthorized, cat, d)
		return false
	}
}
