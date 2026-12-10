package main

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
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
		a.pairFailures = 0
		return pairingOK, 0
	}

	a.pairFailures++
	a.pairLastFailure = now
	if a.pairFailures < pairingFreeAttempts {
		return pairingMismatch, 0
	}
	lock := pairingMaxLockout
	if shift := a.pairFailures - pairingFreeAttempts; shift < 5 {
		lock = pairingBaseLockout << shift
	}
	a.pairLockedUntil = now.Add(lock)
	return pairingLocked, lock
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
func pkceProblem(challenge, method string) string {
	if challenge == "" {
		return "This client did not send a PKCE code challenge. DroidPod only accepts connections that use PKCE with the S256 method; update the MCP client and try again."
	}
	if method != "S256" {
		return "This client asked for an unsupported PKCE method. DroidPod only accepts the S256 method; update the MCP client and try again."
	}
	if len(challenge) != 43 {
		return "This client sent a PKCE code challenge that is not a valid S256 value, so the request cannot be approved."
	}
	for i := 0; i < len(challenge); i++ {
		c := challenge[i]
		if !(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_') {
			return "This client sent a PKCE code challenge that is not a valid S256 value, so the request cannot be approved."
		}
	}
	return ""
}

type consentData struct {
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
const consentHead = `<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="robots" content="noindex">
<title>Connect to DroidPod</title>
<style>
*{box-sizing:border-box}
body{font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,Helvetica,Arial,sans-serif;background:#0e1116;color:#e6edf3;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:16px}
.card{background:#161b22;border:1px solid #262d38;border-radius:16px;padding:28px;max-width:400px;width:100%}
h1{margin:0 0 8px;font-size:19px;font-weight:600}
p{color:#8b949e;font-size:14px;line-height:1.6;margin:0}
p strong{color:#e6edf3;font-weight:600}
dl{margin:20px 0;padding:14px 16px;border:1px solid #262d38;border-radius:10px;font-size:12px}
dt{color:#8b949e;margin-bottom:2px}
dd{margin:0 0 10px;color:#c9d1d9;word-break:break-all}
dd:last-child{margin-bottom:0}
label{display:block;font-size:13px;font-weight:600;margin-bottom:8px}
input[type=text]{width:100%;padding:14px;border-radius:10px;border:1px solid #30363d;background:#0e1116;color:#e6edf3;font:600 24px ui-monospace,SFMono-Regular,Menlo,monospace;letter-spacing:.3em;text-align:center}
input[type=text]:focus{outline:2px solid #3fb950;outline-offset:1px;border-color:transparent}
.hint{font-size:12px;margin-top:8px}
.err{margin:0 0 16px;padding:12px 14px;border-radius:10px;border:1px solid #6e3b12;background:#2a1a0b;color:#f0b072;font-size:13px;line-height:1.5}
button{width:100%;margin-top:20px;padding:14px;border-radius:10px;border:0;background:#238636;color:#fff;font-weight:600;font-size:15px;cursor:pointer}
button:hover{background:#2ea043}
</style></head><body><main class="card">
`

const consentTail = `
</main></body></html>`

var esc = html.EscapeString

func renderConsent(w http.ResponseWriter, status int, d consentData) {
	var b strings.Builder
	b.WriteString(consentHead)
	if d.Fatal {
		b.WriteString("<h1>This connection was not approved</h1>\n<p>" + esc(d.Error) + "</p>")
	} else {
		name := esc(d.ClientName)
		b.WriteString("<h1>Connect to DroidPod</h1>\n")
		b.WriteString("<p><strong>" + name + "</strong> wants to connect to this Android phone. If you approve, it can read and control the screen, and read and reply to notifications.</p>\n")
		b.WriteString("<dl>\n<dt>Client</dt><dd>" + name + "</dd>\n")
		b.WriteString("<dt>Returns to</dt><dd>" + esc(d.RedirectURI) + "</dd>\n")
		b.WriteString("<dt>Permissions</dt><dd>" + esc(d.Scope) + "</dd>\n</dl>\n")
		if d.Error != "" {
			b.WriteString(`<div class="err" role="alert">` + esc(d.Error) + "</div>\n")
		}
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
		b.WriteString(`<label for="pairing_code">Pairing code</label>
<input type="text" id="pairing_code" name="pairing_code" inputmode="numeric" pattern="[0-9 ]*" maxlength="7" autocomplete="one-time-code" placeholder="000 000" required autofocus>
<p class="hint">Enter the 6-digit code shown in the DroidPod app on the phone.</p>
<button type="submit">Approve and connect</button>
</form>`)
	}
	b.WriteString(consentTail)

	h := w.Header()
	h.Set("Content-Type", "text/html; charset=utf-8")
	h.Set("Cache-Control", "no-store")
	h.Set("X-Frame-Options", "DENY")
	h.Set("Referrer-Policy", "no-referrer")
	w.WriteHeader(status)
	_, _ = io.WriteString(w, b.String())
}

func plural(n int, unit string) string {
	if n == 1 {
		return "1 " + unit
	}
	return strconv.Itoa(n) + " " + unit + "s"
}

// formatWait rounds a lockout up to whole seconds, or whole minutes from one
// minute on, so the page never tells the user to come back too early.
func formatWait(d time.Duration) string {
	secs := int((d + time.Second - 1) / time.Second)
	if secs < 1 {
		secs = 1
	}
	if secs < 60 {
		return plural(secs, "second")
	}
	return plural((secs+59)/60, "minute")
}

func (a *App) handleAuthorize(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet && r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"error": "method_not_allowed"})
		return
	}
	// Request parameters come from the query on GET and from the form the
	// consent page posts back, so one reader covers both.
	if a.isPaused() {
		// The kill switch also closes the door to new clients, before any
		// request parameter is looked at.
		renderConsent(w, http.StatusServiceUnavailable, consentData{Fatal: true, Error: pausedPageMessage})
		return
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
	if d.Scope == "" {
		d.Scope = "phone:read phone:control"
	}

	// The client and its redirect target are checked before anything else:
	// until they are known-good, errors must not be sent to redirect_uri.
	a.mu.Lock()
	client, known := a.state.Clients[d.ClientID]
	a.mu.Unlock()
	if !known {
		renderConsent(w, http.StatusBadRequest, consentData{Fatal: true,
			Error: "This client is not registered with DroidPod. Remove the DroidPod server from your MCP client, add it again, and retry."})
		return
	}
	if !redirectAllowed(client, d.RedirectURI) {
		renderConsent(w, http.StatusBadRequest, consentData{Fatal: true,
			Error: "This request would return to an address the client did not register, so it cannot be approved."})
		return
	}
	d.ClientName = client.ClientName
	if d.ClientName == "" {
		d.ClientName = d.ClientID
	}

	// PKCE with S256 is required, on the page request and again on the form
	// post. A missing method is not read as S256: RFC 7636 defines the default
	// as "plain", which is exactly what must not get through.
	if msg := pkceProblem(d.CodeChallenge, d.CodeChallengeMethod); msg != "" {
		log.Printf("[OAuth] Rejected authorization without PKCE S256 (client=%s)", d.ClientID)
		renderConsent(w, http.StatusBadRequest, consentData{Fatal: true, Error: msg})
		return
	}

	if r.Method == http.MethodGet {
		renderConsent(w, http.StatusOK, d)
		return
	}

	switch res, wait := a.checkPairingCode(r.PostForm.Get("pairing_code")); res {
	case pairingOK:
	case pairingLocked:
		log.Printf("[OAuth] Pairing locked out for %s (client=%s)", wait.Round(time.Second), d.ClientID)
		w.Header().Set("Retry-After", strconv.Itoa(int(wait/time.Second)+1))
		d.Error = "Too many incorrect codes. Pairing is locked for now; try again in " + formatWait(wait) + "."
		renderConsent(w, http.StatusTooManyRequests, d)
		return
	case pairingUnavailable:
		log.Printf("[OAuth] Pairing code unavailable (client=%s)", d.ClientID)
		d.Error = "The phone did not provide its pairing code. Make sure the DroidPod app is running, then try again."
		renderConsent(w, http.StatusServiceUnavailable, d)
		return
	default:
		log.Printf("[OAuth] Pairing code mismatch (client=%s)", d.ClientID)
		d.Error = "That pairing code does not match. Check the 6-digit code shown in the DroidPod app and try again."
		renderConsent(w, http.StatusUnauthorized, d)
		return
	}

	u, err := url.Parse(d.RedirectURI)
	if err != nil {
		renderConsent(w, http.StatusBadRequest, consentData{Fatal: true, Error: "The return address is not valid."})
		return
	}
	code := randomB64(24)
	a.mu.Lock()
	a.authCodes[code] = AuthCodeRecord{
		ClientID:      d.ClientID,
		RedirectURI:   d.RedirectURI,
		CodeChallenge: d.CodeChallenge,
		Scope:         d.Scope,
		ExpiresAt:     time.Now().Add(5 * time.Minute).UnixMilli(),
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
