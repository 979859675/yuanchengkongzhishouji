package main

import (
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

type bridgeRequest struct {
	Action     string         `json:"action"`
	Params     map[string]any `json:"params"`
	DeadlineMs int            `json:"deadline_ms"`
	CallerName string         `json:"caller_name,omitempty"`
	CallerID   string         `json:"caller_id,omitempty"`
	LeaseTTLMs int64          `json:"lease_ttl_ms,omitempty"`
}

// linkedBridge serves h as the phone bridge behind the local link, the way
// the Android app does: h sees the request tsfunnel meant and its answer is
// sealed on the way back.
func linkedBridge(secret string, h http.HandlerFunc) *httptest.Server {
	return httptest.NewServer(newLocalLink(secret).handler(h))
}

// rawBridge is a bridge that proves it holds the link secret and then
// answers the sealed request with h, unsealed, however h likes.
func rawBridge(secret string, h http.HandlerFunc) *httptest.Server {
	link := newLocalLink(secret)
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == linkHelloPath {
			link.accept(w, r)
			return
		}
		h(w, r)
	}))
}

// newBridgeApp returns an App whose phone bridge is the given handler. The
// handler's return value becomes the RPC result.
func newBridgeApp(t *testing.T, handle func(req bridgeRequest) any) *App {
	t.Helper()
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		var req bridgeRequest
		body, _ := io.ReadAll(r.Body)
		_ = json.Unmarshal(body, &req)
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "result": handle(req)})
	})
	t.Cleanup(bridge.Close)
	return newApp(t.TempDir(), bridge.URL, "secret")
}

// callTool runs tools/call and returns the result's text blocks and isError.
func callTool(t *testing.T, app *App, ctx context.Context, name string, args map[string]any) (string, bool) {
	t.Helper()
	resp := app.handleRPC(ctx, map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{"name": name, "arguments": args},
	})
	result, ok := resp["result"].(map[string]any)
	if !ok {
		t.Fatalf("%s: no result in %v", name, resp)
	}
	isError, _ := result["isError"].(bool)
	var texts []string
	for _, c := range result["content"].([]map[string]any) {
		if c["type"] == "text" {
			texts = append(texts, c["text"].(string))
		}
	}
	return strings.Join(texts, "\n"), isError
}

func decode(t *testing.T, text string) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal([]byte(text), &m); err != nil {
		t.Fatalf("result is not JSON: %v\n%s", err, text)
	}
	return m
}

func TestToolsListCoversAllThirteenTools(t *testing.T) {
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")
	resp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
	tools := resp["result"].(map[string]any)["tools"].([]map[string]any)

	listed := map[string]bool{}
	for _, tool := range tools {
		name, _ := tool["name"].(string)
		listed[name] = true
		if _, ok := toolActions[name]; !ok {
			t.Errorf("tool %q is listed but cannot be called", name)
		}
		if desc, _ := tool["description"].(string); desc == "" {
			t.Errorf("tool %q has no description", name)
		}
		if s, _ := tool["inputSchema"].(map[string]any); s["type"] != "object" {
			t.Errorf("tool %q has no object input schema", name)
		}
	}
	if len(tools) != 13 || len(listed) != 13 {
		t.Fatalf("got %d tools (%d distinct), want 13", len(tools), len(listed))
	}
	for name := range toolActions {
		if !listed[name] {
			t.Errorf("tool %q can be called but is not listed", name)
		}
	}
	for _, name := range []string{"phone_wait", "phone_open_url"} {
		if !listed[name] {
			t.Errorf("new tool %q is missing", name)
		}
	}
}

func TestNewToolsReachTheirBridgeActions(t *testing.T) {
	var got []bridgeRequest
	app := newBridgeApp(t, func(req bridgeRequest) any {
		got = append(got, req)
		return map[string]any{"matched": true}
	})
	callTool(t, app, context.Background(), "phone_wait", map[string]any{"text": "Open", "exact": true})
	callTool(t, app, context.Background(), "phone_open_url", map[string]any{"url": "https://example.com"})
	if len(got) != 2 || got[0].Action != "wait" || got[1].Action != "open_url" {
		t.Fatalf("bridge requests = %+v, want [wait open_url]", got)
	}
	if got[0].Params["exact"] != true {
		t.Errorf("phone_wait exact was not forwarded: %v", got[0].Params)
	}
}

func TestExactSchemaExposedOnWaitAndScroll(t *testing.T) {
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")
	resp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
	tools := resp["result"].(map[string]any)["tools"].([]map[string]any)
	found := map[string]bool{}
	for _, tool := range tools {
		name, _ := tool["name"].(string)
		if name == "phone_wait" || name == "phone_scroll" {
			props := tool["inputSchema"].(map[string]any)["properties"].(map[string]any)
			p, ok := props["exact"].(map[string]any)
			if !ok || p["type"] != "boolean" {
				t.Errorf("%s missing boolean exact property: %v", name, props["exact"])
			}
			found[name] = true
		}
	}
	if len(found) != 2 {
		t.Fatalf("checked %v, want phone_wait and phone_scroll", found)
	}
}

func TestStatusIssuesPassThroughCompact(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{
			"battery_optimization_ignored": false,
			"post_notifications_granted":   true,
			"issues": []any{
				map[string]any{"code": "battery_optimization_active", "user_action": "Set battery to Unrestricted."},
			},
		}
	})
	text, isError := callTool(t, app, context.Background(), "phone_status", nil)
	if isError {
		t.Fatalf("phone_status with issues should not be a tool error: %s", text)
	}
	m := decode(t, text)
	if m["battery_optimization_ignored"] != false || m["post_notifications_granted"] != true {
		t.Errorf("diagnostic booleans missing: %s", text)
	}
	issues, _ := m["issues"].([]any)
	if len(issues) != 1 || issues[0].(map[string]any)["code"] != "battery_optimization_active" {
		t.Errorf("issues not preserved: %s", text)
	}
}

func TestInitializeCarriesInstructions(t *testing.T) {
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")
	resp := app.handleRPC(context.Background(), map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "initialize",
		"params": map[string]any{"protocolVersion": "2025-06-18"},
	})
	result := resp["result"].(map[string]any)
	instructions, _ := result["instructions"].(string)
	if instructions == "" {
		t.Fatal("initialize has no instructions")
	}
	if n := len(strings.Fields(instructions)); n > 150 {
		t.Errorf("instructions are %d words, want at most 150", n)
	}
	for _, want := range []string{"`sent`", "`not_sent`", "`unknown`", "return_tree", "phone_wait", "stale_node", "phone_reply_notification", "operation_id"} {
		if !strings.Contains(instructions, want) {
			t.Errorf("instructions do not mention %s", want)
		}
	}
	if result["protocolVersion"] != "2025-06-18" {
		t.Errorf("protocolVersion = %v, want the client's", result["protocolVersion"])
	}
}

// A request that never reached the phone is not_sent; once it may have, the
// outcome is unknown.
func TestTransportErrorsMapToOutcomes(t *testing.T) {
	refused := func(t *testing.T) *App {
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		addr := ln.Addr().String()
		ln.Close() // nothing listens here any more
		return newApp(t.TempDir(), "http://"+addr+"/rpc", "secret")
	}
	hanging := func(t *testing.T) *App {
		release := make(chan struct{})
		bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
			select {
			case <-release:
			case <-r.Context().Done():
			}
		})
		t.Cleanup(func() { close(release); bridge.Close() })
		app := newApp(t.TempDir(), bridge.URL, "secret")
		app.httpClient = &http.Client{Timeout: 150 * time.Millisecond}
		return app
	}
	dropping := func(t *testing.T) *App {
		bridge := rawBridge("secret", func(w http.ResponseWriter, r *http.Request) {
			_, _ = io.ReadAll(r.Body)
			conn, _, err := w.(http.Hijacker).Hijack()
			if err == nil {
				conn.Close() // read the request, then hang up without answering
			}
		})
		t.Cleanup(bridge.Close)
		return newApp(t.TempDir(), bridge.URL, "secret")
	}
	garbled := func(t *testing.T) *App {
		bridge := rawBridge("secret", func(w http.ResponseWriter, r *http.Request) {
			_, _ = w.Write([]byte("<html>not json"))
		})
		t.Cleanup(bridge.Close)
		return newApp(t.TempDir(), bridge.URL, "secret")
	}
	notJSON := func(t *testing.T) *App {
		bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
			_, _ = w.Write([]byte("<html>not json"))
		})
		t.Cleanup(bridge.Close)
		return newApp(t.TempDir(), bridge.URL, "secret")
	}
	// Another app that took the bridge's port answers everything with 200.
	impostor := func(t *testing.T) *App {
		bridge := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			body, _ := io.ReadAll(r.Body)
			if r.URL.Path != linkHelloPath || len(body) != 0 {
				t.Errorf("an unverified listener was sent %s with a %d-byte body", r.URL.Path, len(body))
			}
			_, _ = w.Write([]byte(`{"ok":true,"result":{"code":"000000"}}`))
		}))
		t.Cleanup(bridge.Close)
		return newApp(t.TempDir(), bridge.URL, "secret")
	}

	cases := []struct {
		name    string
		app     func(*testing.T) *App
		outcome string
		code    string
	}{
		{"connection refused", refused, outcomeNotSent, "bridge_unreachable"},
		{"timeout", hanging, outcomeUnknown, "bridge_timeout"},
		{"connection dropped", dropping, outcomeUnknown, "bridge_interrupted"},
		{"unsealed answer", garbled, outcomeUnknown, "bridge_bad_response"},
		{"sealed answer that is not JSON", notJSON, outcomeUnknown, "bridge_bad_response"},
		{"listener without the link secret", impostor, outcomeNotSent, "bridge_unverified"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			text, isError := callTool(t, tc.app(t), context.Background(), "phone_click", map[string]any{"text": "OK"})
			m := decode(t, text)
			if !isError {
				t.Error("a transport failure must be a tool error")
			}
			if m["outcome"] != tc.outcome || m["error_code"] != tc.code {
				t.Errorf("got outcome=%v error_code=%v, want %s / %s\n%s", m["outcome"], m["error_code"], tc.outcome, tc.code, text)
			}
			if hint, _ := m["hint"].(string); hint == "" {
				t.Error("a transport failure should say what to do next")
			}
		})
	}

	t.Run("request cancelled", func(t *testing.T) {
		app := hanging(t)
		app.httpClient = &http.Client{Timeout: 5 * time.Second}
		ctx, cancel := context.WithCancel(context.Background())
		time.AfterFunc(100*time.Millisecond, cancel)
		text, _ := callTool(t, app, ctx, "phone_type", map[string]any{"text": "hi"})
		m := decode(t, text)
		if m["outcome"] != outcomeUnknown || m["error_code"] != "request_cancelled" {
			t.Errorf("got outcome=%v error_code=%v, want unknown / request_cancelled", m["outcome"], m["error_code"])
		}
	})

	t.Run("read-only tool has no outcome", func(t *testing.T) {
		text, isError := callTool(t, refused(t), context.Background(), "phone_get_tree", nil)
		m := decode(t, text)
		if !isError || m["error_code"] != "bridge_unreachable" {
			t.Errorf("got isError=%v error_code=%v", isError, m["error_code"])
		}
		if _, has := m["outcome"]; has {
			t.Errorf("a read-only tool delivers nothing, so it has no outcome: %s", text)
		}
	})
}

// A bridge that holds a different secret cannot prove itself, so the request
// is never sent to it.
func TestBridgeWithAnotherSecretIsNotSent(t *testing.T) {
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		t.Error("the request reached a bridge that did not prove the secret")
	})
	defer bridge.Close()
	app := newApp(t.TempDir(), bridge.URL, "wrong-secret")

	text, isError := callTool(t, app, context.Background(), "phone_scroll", nil)
	m := decode(t, text)
	if !isError || m["outcome"] != outcomeNotSent || m["error_code"] != "bridge_unverified" {
		t.Fatalf("got isError=%v %s", isError, text)
	}
}

// The bridge answers ok:false only for requests it refused to run.
func TestBridgeRefusalIsNotSent(t *testing.T) {
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusBadRequest)
		_, _ = w.Write([]byte(`{"ok":false,"error":"unknown action"}`))
	})
	defer bridge.Close()
	app := newApp(t.TempDir(), bridge.URL, "secret")

	text, isError := callTool(t, app, context.Background(), "phone_scroll", nil)
	m := decode(t, text)
	if !isError || m["outcome"] != outcomeNotSent || m["error_code"] != "bridge_error" {
		t.Fatalf("got isError=%v %s", isError, text)
	}
}

func TestBridgeGetsDeadlineInsideHTTPTimeout(t *testing.T) {
	var seen bridgeRequest
	app := newBridgeApp(t, func(req bridgeRequest) any {
		seen = req
		return map[string]any{}
	})
	callTool(t, app, context.Background(), "phone_scroll", map[string]any{"until_text": "About phone"})

	if seen.DeadlineMs != phoneBudgetMs {
		t.Errorf("deadline_ms = %d, want %d", seen.DeadlineMs, phoneBudgetMs)
	}
	if seen.Params["until_text"] != "About phone" {
		t.Errorf("arguments were not forwarded: %v", seen.Params)
	}
	want := time.Duration(phoneBudgetMs+5000) * time.Millisecond
	if app.httpClient.Timeout != want {
		t.Errorf("HTTP timeout = %v, want %v (5s past the phone's budget)", app.httpClient.Timeout, want)
	}
}

func TestResultsAreCompactAndVerdictFirst(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{
			"value":         "naïve ☕ <b>&</b>",
			"value_matches": true,
			"outcome":       "sent",
			"method":        "set_text",
			"nested":        map[string]any{"a": []int{1, 2}},
		}
	})
	text, isError := callTool(t, app, context.Background(), "phone_type", map[string]any{"text": "x"})
	if isError {
		t.Error("a sent result is not an error")
	}
	if strings.ContainsAny(text, "\n\t") || strings.Contains(text, ": ") || strings.Contains(text, ", ") {
		t.Errorf("result is not compact: %q", text)
	}
	if !strings.HasPrefix(text, `{"outcome":"sent",`) {
		t.Errorf("outcome should come first: %s", text)
	}
	if !strings.Contains(text, "naïve ☕ <b>&</b>") {
		t.Errorf("text should not be escaped: %s", text)
	}
	if m := decode(t, text); m["method"] != "set_text" {
		t.Errorf("fields were lost: %s", text)
	}
}

func screenFixture(format string) map[string]any {
	sc := map[string]any{
		"format":      format,
		"package":     "com.android.settings",
		"screen_on":   true,
		"is_locked":   false,
		"ime_visible": false,
		"truncated":   false,
		"node_count":  2,
		"windows": []any{
			map[string]any{"type": "app", "package": "com.android.settings", "title": "Settings", "bounds": []int{0, 0, 1080, 2400}, "active": true},
			map[string]any{"type": "system", "package": "com.android.systemui", "bounds": []int{0, 0, 1080, 90}},
		},
	}
	if format == "json" {
		sc["nodes"] = []any{map[string]any{"id": 7001, "cls": "TextView", "text": "Wi-Fi", "bounds": []int{0, 300, 1080, 450}}}
	} else {
		sc["tree"] = "[7001] LinearLayout \"Wi-Fi | Home\" click [0,300,1080,450]\n[7002] RecyclerView #list scroll [0,200,1080,2400]"
	}
	return sc
}

func TestCompactScreenIsLinePerNode(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		if req.Action == "get_tree" {
			return map[string]any{"screen": screenFixture("compact")}
		}
		return map[string]any{"outcome": "sent", "window_changed": true, "app_changed": false, "screen": screenFixture("compact")}
	})

	tree, _ := callTool(t, app, context.Background(), "phone_get_tree", nil)
	lines := strings.Split(tree, "\n")
	want := []string{
		"screen: package=com.android.settings screen_on=true is_locked=false ime_visible=false truncated=false nodes=2",
		`windows: app com.android.settings "Settings" [0,0,1080,2400] active | system com.android.systemui [0,0,1080,90]`,
		`[7001] LinearLayout "Wi-Fi | Home" click [0,300,1080,450]`,
		"[7002] RecyclerView #list scroll [0,200,1080,2400]",
	}
	if len(lines) != len(want) {
		t.Fatalf("got %d lines, want %d:\n%s", len(lines), len(want), tree)
	}
	for i := range want {
		if lines[i] != want[i] {
			t.Errorf("line %d:\n got %s\nwant %s", i, lines[i], want[i])
		}
	}

	// An input tool leads with its verdict, then the same screen block.
	click, _ := callTool(t, app, context.Background(), "phone_click", map[string]any{"text": "Wi-Fi"})
	clickLines := strings.Split(click, "\n")
	if clickLines[0] != `{"outcome":"sent","app_changed":false,"window_changed":true}` {
		t.Errorf("verdict line = %s", clickLines[0])
	}
	if strings.Join(clickLines[1:], "\n") != tree {
		t.Errorf("screen block differs from phone_get_tree:\n%s", click)
	}
}

func TestJSONScreenStaysJSON(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{"screen": screenFixture("json")}
	})
	text, _ := callTool(t, app, context.Background(), "phone_get_tree", map[string]any{"format": "json"})
	if strings.Contains(text, "\n") {
		t.Errorf("JSON tree should be one compact line: %q", text)
	}
	screen, _ := decode(t, text)["screen"].(map[string]any)
	nodes, _ := screen["nodes"].([]any)
	if len(nodes) != 1 || nodes[0].(map[string]any)["id"] != float64(7001) {
		t.Fatalf("nodes were not passed through: %s", text)
	}
}

func TestStructuredRejectionIsErrorWithHint(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{
			"outcome":    "not_sent",
			"error_code": "ambiguous_selector",
			"error":      "2 targets match; refusing to guess.",
			"candidates": []any{
				map[string]any{"node_id": 8003, "text": "OK"},
				map[string]any{"node_id": 8009, "text": "OK"},
			},
			"screen": screenFixture("compact"),
		}
	})
	text, isError := callTool(t, app, context.Background(), "phone_click", map[string]any{"text": "OK"})
	if !isError {
		t.Error("a rejection must be a tool error")
	}
	head, screen, _ := strings.Cut(text, "\n")
	m := decode(t, head)
	if m["outcome"] != outcomeNotSent || m["error_code"] != "ambiguous_selector" {
		t.Errorf("verdict lost: %s", head)
	}
	if hint, _ := m["hint"].(string); !strings.Contains(hint, "candidates") {
		t.Errorf("hint should point at the candidates, got %q", hint)
	}
	if c, _ := m["candidates"].([]any); len(c) != 2 {
		t.Errorf("candidates lost: %s", head)
	}
	if !strings.HasPrefix(screen, "screen: package=com.android.settings") {
		t.Errorf("fresh screen should follow the verdict:\n%s", text)
	}

	// An unknown outcome always tells the agent to look before retrying.
	unknown := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{"outcome": "unknown", "error_code": "gesture_cancelled", "error": "cancelled"}
	})
	text, _ = callTool(t, unknown, context.Background(), "phone_scroll", nil)
	if hint, _ := decode(t, text)["hint"].(string); hint != unknownHint {
		t.Errorf("unknown outcome hint = %q", hint)
	}
}

func TestScreenshotKeepsImageAndCompactMeta(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{
			"mime_type": "image/jpeg", "base64": "QUJD",
			"screen_width": 1080, "screen_height": 2400, "image_width": 540, "image_height": 1200,
		}
	})
	resp := app.handleRPC(context.Background(), map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{"name": "phone_screenshot"},
	})
	content := resp["result"].(map[string]any)["content"].([]map[string]any)
	if len(content) != 2 || content[0]["type"] != "image" || content[0]["data"] != "QUJD" {
		t.Fatalf("unexpected content: %v", content)
	}
	meta, _ := content[1]["text"].(string)
	if strings.Contains(meta, "\n") || decode(t, meta)["screen_width"] != float64(1080) {
		t.Errorf("meta should be compact JSON with the screen size: %q", meta)
	}
}

func TestGuardRefusalsCarryHints(t *testing.T) {
	for code, want := range map[string]string{
		"blocked_app":                       "Sensitive App Guard",
		"blocked_notification":              "phone_get_tree still reads this screen",
		"protected_ui":                      "pairing code is never included",
		"paused":                            "Resume",
		"accessibility_service_unavailable":  "Wait briefly",
		"notification_listener_unavailable": "Wait briefly",
	} {
		app := newBridgeApp(t, func(req bridgeRequest) any {
			return map[string]any{"outcome": "not_sent", "error_code": code, "error": "refused"}
		})
		for _, tool := range []string{"phone_get_tree", "phone_open_app"} {
			text, isError := callTool(t, app, context.Background(), tool, map[string]any{"app": "com.x8bit.bitwarden"})
			m := decode(t, text)
			if !isError || m["outcome"] != outcomeNotSent || m["error_code"] != code {
				t.Errorf("%s / %s: got isError=%v %s", tool, code, isError, text)
			}
			if hint, _ := m["hint"].(string); !strings.Contains(hint, want) {
				t.Errorf("%s / %s: hint %q should mention %q", tool, code, hint, want)
			}
		}
	}
}

// A tree that had a protected app's notification cut out of it says so, since
// the rows around the gap would otherwise look like the whole screen.
func TestHiddenProtectedContentIsExplained(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{
			"screen": map[string]any{
				"format": "compact", "package": "com.android.chrome", "tree_package": "com.android.systemui",
				"screen_on": true, "is_locked": false, "ime_visible": false, "truncated": false,
				"node_count": 1, "hidden_protected": 2, "tree": "[7001] Button \"Clear all\"",
			},
		}
	})
	text, isError := callTool(t, app, context.Background(), "phone_get_tree", map[string]any{})
	if isError {
		t.Fatalf("a tree with rows left out is still a tree: %s", text)
	}
	if !strings.Contains(text, "hidden_protected=2") || !strings.Contains(text, "note: "+hiddenProtectedNote) {
		t.Errorf("the gap is not explained:\n%s", text)
	}
	if !strings.Contains(text, "Clear all") {
		t.Errorf("the rest of the tree is missing:\n%s", text)
	}
}

// An input that lands in a protected app is still "sent", but the screen it
// led to comes back hidden, with a note saying why.
func TestBlockedScreenIsExplained(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{
			"outcome": "sent",
			"screen": map[string]any{
				"format": "compact", "package": "com.x8bit.bitwarden", "screen_on": true, "is_locked": false,
				"ime_visible": false, "truncated": false, "node_count": 0, "error": "blocked_app", "tree": "",
			},
		}
	})
	text, isError := callTool(t, app, context.Background(), "phone_click", map[string]any{"text": "Bitwarden"})
	if isError {
		t.Errorf("the click itself was delivered: %s", text)
	}
	if !strings.Contains(text, "error=blocked_app") || !strings.Contains(text, "note: "+blockedScreenNote) {
		t.Errorf("hidden screen is not explained:\n%s", text)
	}
}

func TestServerVersion(t *testing.T) {
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")
	resp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "initialize"})
	info := resp["result"].(map[string]any)["serverInfo"].(map[string]any)
	if info["name"] != "droidpod" || info["version"] != "0.7.1" {
		t.Errorf("serverInfo = %v, want droidpod 0.7.1", info)
	}
}
