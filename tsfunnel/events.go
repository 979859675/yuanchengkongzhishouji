package main

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"log"
	"os"
	"regexp"
	"strings"
	"sync"
)

// The Android app follows this process through marker lines: MCP_URL=,
// READY Funnel listening, TS_NEEDS_LOGIN= and so on. They travel on the same
// pipe as the ordinary log, and the log repeats things a remote caller
// chooses (a request path, a client name, whatever a library decides to
// print), newlines included. So a marker counts only on a line that starts
// with the event tag, which is derived from the per-launch LOCAL_SECRET and
// which only this process and the app can compute. Everything else on the
// pipe is log text and changes nothing in the app.
//
// The tag is the Go half of LocalLink.eventTag in the Android app.
const eventTagLabel = "droidpod-event-tag-v1\n"

// eventMaxLen keeps an event line inside one pipe write.
const eventMaxLen = 2048

func eventTagFor(secret string) string {
	sum := sha256.Sum256([]byte(eventTagLabel + secret))
	return hex.EncodeToString(sum[:16])
}

// lineWriter serialises whole writes, so a log line and an event line never
// interleave on the pipe.
type lineWriter struct {
	mu sync.Mutex
	w  io.Writer
}

func (l *lineWriter) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.w.Write(p)
}

var (
	processOut  = &lineWriter{w: os.Stderr}
	eventPrefix string // "@<tag> ", set once in main before anything is emitted
)

func init() { log.SetOutput(processOut) }

func setEventTag(secret string) {
	if secret != "" {
		eventPrefix = "@" + eventTagFor(secret) + " "
	}
}

// oneLine makes s safe to print as a single line of bounded length.
func oneLine(s string, max int) string {
	s = strings.Map(func(r rune) rune {
		if r < 0x20 || r == 0x7f || r == 0x85 || r == 0x2028 || r == 0x2029 {
			return ' '
		}
		return r
	}, s)
	if len(s) > max {
		s = strings.ToValidUTF8(s[:max], "")
	}
	return s
}

// emit sends one marker line to the app. Started without a secret (by hand,
// or in tests) there is no app to follow it, and it is just logged.
func emit(format string, args ...any) {
	msg := oneLine(fmt.Sprintf(format, args...), eventMaxLen)
	if eventPrefix == "" {
		log.Print(msg)
		return
	}
	_, _ = processOut.Write([]byte(eventPrefix + msg + "\n"))
}

// loginURLPattern is the sign-in link tsnet prints while the node is logged
// out. Only this exact shape is passed on to the app as something to open.
var loginURLPattern = regexp.MustCompile(`https://login\.tailscale\.com/a/[0-9A-Za-z]+`)

// userLogf is tsnet's UserLogf: it logs the line and hands a sign-in link in
// it to the app as an event.
func userLogf(format string, args ...any) {
	line := fmt.Sprintf(format, args...)
	log.Print("[tsnet] " + oneLine(line, eventMaxLen))
	if u := loginURLPattern.FindString(line); u != "" {
		emit("TS_LOGIN_URL=%s", u)
	}
}

// routeLabel names a request path for the log without repeating it: the path
// is the caller's text.
func routeLabel(path string) string {
	switch path {
	case "/", "/health", "/mcp",
		"/oauth/device", "/oauth/verify", "/oauth/register", "/oauth/authorize", "/oauth/token",
		"/.well-known/oauth-protected-resource", "/.well-known/oauth-protected-resource/mcp",
		"/.well-known/oauth-authorization-server", "/.well-known/openid-configuration":
		return path
	}
	return "(other)"
}

// methodLabel does the same for the request method.
func methodLabel(method string) string {
	switch method {
	case "GET", "POST", "DELETE", "OPTIONS", "HEAD", "PUT", "PATCH":
		return method
	}
	return "(other)"
}
