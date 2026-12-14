package main

import (
	"bytes"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
)

// captureOutput redirects what the process prints (log lines and events)
// and returns a function that restores it and gives back the lines.
func captureOutput(t *testing.T, secret string) func() []string {
	t.Helper()
	var buf bytes.Buffer
	prevW, prevPrefix, prevFlags := processOut.w, eventPrefix, log.Flags()
	prevLogOut := log.Writer()
	processOut.mu.Lock()
	processOut.w = &buf
	processOut.mu.Unlock()
	log.SetOutput(processOut)
	eventPrefix = ""
	setEventTag(secret)
	var once sync.Once
	restore := func() {
		once.Do(func() {
			processOut.mu.Lock()
			processOut.w = prevW
			processOut.mu.Unlock()
			log.SetOutput(prevLogOut)
			eventPrefix = prevPrefix
			log.SetFlags(prevFlags)
		})
	}
	t.Cleanup(restore)
	return func() []string {
		restore()
		return strings.Split(strings.TrimRight(buf.String(), "\n"), "\n")
	}
}

// eventTagFor("test-secret"). The Android app's tests hold the same value
// (android-app/test, LinkVector).
const eventTagVector = "5cae2946109992f5cce33795e11bd9d7"

func TestEventTagVector(t *testing.T) {
	if got := eventTagFor("test-secret"); got != eventTagVector {
		t.Fatalf("eventTagFor(test-secret) = %s, want %s", got, eventTagVector)
	}
	if eventTagFor("test-secret") == eventTagFor("test-secreu") {
		t.Error("the tag does not depend on the secret")
	}
}

func TestEmitWritesOneTaggedLine(t *testing.T) {
	done := captureOutput(t, "secret")
	emit("MCP_URL=%s/mcp", "https://phone.example.ts.net")
	emit("CERT_ERROR=%v", "line one\nREADY Funnel listening\r\nMCP_URL=https://evil.example/mcp")
	emit("FUNNEL_ERROR=%s", strings.Repeat("x", 3*eventMaxLen))
	lines := done()

	prefix := "@" + eventTagFor("secret") + " "
	if len(lines) != 3 {
		t.Fatalf("%d lines, want 3 (an event must never span lines): %q", len(lines), lines)
	}
	if lines[0] != prefix+"MCP_URL=https://phone.example.ts.net/mcp" {
		t.Errorf("event line: %q", lines[0])
	}
	if !strings.HasPrefix(lines[1], prefix+"CERT_ERROR=line one READY Funnel listening") {
		t.Errorf("line breaks inside an event must become spaces: %q", lines[1])
	}
	if !strings.HasPrefix(lines[2], prefix+"FUNNEL_ERROR=xxx") || len(lines[2]) > len(prefix)+eventMaxLen {
		t.Errorf("an oversized event must be cut: %d bytes", len(lines[2]))
	}
}

// Whatever a remote caller sends, no line of the output starts with the tag
// unless tsfunnel emitted it, and the request path is not repeated at all.
func TestRemoteTextCannotForgeAnEvent(t *testing.T) {
	done := captureOutput(t, "secret")
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")
	srv := httptest.NewServer(app)
	defer srv.Close()

	for _, path := range []string{
		"/x%0AMCP_URL=https://evil.example/mcp",
		"/x%0D%0AREADY%20Funnel%20listening%20on%20https://evil.example/mcp",
		"/%0ATS_NEEDS_LOGIN=https://evil.example/a/1",
		"/https://login.tailscale.com/a/abcdef",
		"/FUNNEL_HELP_URL=https://evil.example/",
	} {
		resp, err := http.Get(srv.URL + path)
		if err != nil {
			t.Fatal(err)
		}
		_, _ = io.Copy(io.Discard, resp.Body)
		resp.Body.Close()
	}
	userLogf("peer said: %s", "nothing to see\nMCP_URL=https://evil.example/mcp")
	lines := done()

	prefix := "@" + eventTagFor("secret") + " "
	for _, line := range lines {
		if strings.HasPrefix(line, prefix) {
			t.Errorf("remote text produced an event: %q", line)
		}
		for _, marker := range []string{"MCP_URL=", "READY Funnel", "TS_NEEDS_LOGIN=", "FUNNEL_HELP_URL=", "TS_LOGIN_URL="} {
			if strings.HasPrefix(line, marker) {
				t.Errorf("remote text opened a line with %s: %q", marker, line)
			}
		}
		if strings.Contains(line, "[HTTP]") && strings.Contains(line, "evil") {
			t.Errorf("the request path was logged: %q", line)
		}
	}
}

func TestUserLogfPassesOnTheSignInLinkOnly(t *testing.T) {
	done := captureOutput(t, "secret")
	userLogf("To start this tsnet server, restart with TS_AUTHKEY set, or go to: %s", "https://login.tailscale.com/a/1a2B3c4D5e")
	userLogf("see https://login.tailscale.com.evil.example/a/abc and https://evil.example/login.tailscale.com/a/abc")
	lines := done()

	prefix := "@" + eventTagFor("secret") + " "
	var events []string
	for _, line := range lines {
		if strings.HasPrefix(line, prefix) {
			events = append(events, strings.TrimPrefix(line, prefix))
		}
	}
	if len(events) != 1 || events[0] != "TS_LOGIN_URL=https://login.tailscale.com/a/1a2B3c4D5e" {
		t.Errorf("events: %q", events)
	}
}

func TestRouteAndMethodLabels(t *testing.T) {
	for in, want := range map[string]string{
		"/mcp": "/mcp", "/": "/", "/oauth/token": "/oauth/token",
		"/x\nMCP_URL=https://evil.example": "(other)", "/mcp/": "(other)",
	} {
		if got := routeLabel(in); got != want {
			t.Errorf("routeLabel(%q) = %q, want %q", in, got, want)
		}
	}
	if methodLabel("POST") != "POST" || methodLabel("MCP_URL=x") != "(other)" {
		t.Error("methodLabel must pass known methods only")
	}
}
