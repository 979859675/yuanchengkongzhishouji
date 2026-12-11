package main

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func newLeasedBridgeApp(t *testing.T, handle func(req bridgeRequest) any) (*App, *fakeClock) {
	t.Helper()
	app := newBridgeApp(t, handle)
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	app.now = clock.now
	return app, clock
}

func TestScreenLeaseControlBlocksOtherClientAndExpires(t *testing.T) {
	var calls atomic.Int32
	app, clock := newLeasedBridgeApp(t, func(req bridgeRequest) any {
		calls.Add(1)
		if req.Action == "status" {
			return map[string]any{"screen_on": true}
		}
		if req.Action == "get_notifications" {
			return map[string]any{"count": 0, "notifications": []any{}}
		}
		return map[string]any{"outcome": "sent"}
	})

	ctxA := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Bot A"})
	ctxB := withCaller(context.Background(), rpcCaller{ClientID: "client_b", ClientName: "Bot B"})

	// Bot A acquires the 30s control lease.
	_, isErr := callTool(t, app, ctxA, "phone_click", map[string]any{"text": "OK"})
	if isErr {
		t.Fatal("Bot A phone_click unexpectedly failed")
	}

	// 5 seconds later, Bot B's screen tools (both control and read) are rejected
	// before reaching the Android bridge.
	clock.t = clock.t.Add(5 * time.Second)
	beforeCalls := calls.Load()

	text, isErr := callTool(t, app, ctxB, "phone_click", map[string]any{"text": "Cancel"})
	if !isErr {
		t.Fatalf("Bot B phone_click should be rejected as busy: %s", text)
	}
	m := decode(t, text)
	if m["outcome"] != "not_sent" || m["error_code"] != "busy" {
		t.Fatalf("unexpected busy payload for click: %s", text)
	}
	if m["busy_by"] != "Bot A" {
		t.Errorf("busy_by = %v, want Bot A", m["busy_by"])
	}
	if m["retry_after_ms"] != float64(25000) {
		t.Errorf("retry_after_ms = %v, want 25000", m["retry_after_ms"])
	}
	if m["hint"] == nil || m["hint"] == "" {
		t.Errorf("busy result missing hint: %s", text)
	}

	for _, readTool := range []string{"phone_get_tree", "phone_screenshot", "phone_wait"} {
		rText, rErr := callTool(t, app, ctxB, readTool, nil)
		if !rErr {
			t.Fatalf("Bot B %s should be rejected while Bot A holds lease: %s", readTool, rText)
		}
		rm := decode(t, rText)
		if rm["error_code"] != "busy" || rm["busy_by"] != "Bot A" {
			t.Errorf("Bot B %s unexpected payload: %s", readTool, rText)
		}
		if _, hasOutcome := rm["outcome"]; hasOutcome {
			t.Errorf("non-mutating tool %s should not carry outcome: %s", readTool, rText)
		}
	}
	if calls.Load() != beforeCalls {
		t.Fatalf("rejected calls reached bridge: got %d, want %d", calls.Load()-beforeCalls, 0)
	}

	// Non-screen tools still succeed for Bot B while Bot A holds the screen.
	for _, tool := range []string{"phone_list_apps", "phone_notifications", "phone_reply_notification"} {
		if nText, nErr := callTool(t, app, ctxB, tool, nil); nErr {
			t.Fatalf("non-screen tool %s failed for Bot B: %s", tool, nText)
		}
	}

	// phone_status reports screen_lease with mine=false for Bot B and mine=true for Bot A.
	stBText, stBErr := callTool(t, app, ctxB, "phone_status", nil)
	if stBErr {
		t.Fatalf("phone_status failed for Bot B: %s", stBText)
	}
	stB := decode(t, stBText)
	leaseB, ok := stB["screen_lease"].(map[string]any)
	if !ok {
		t.Fatalf("phone_status missing screen_lease: %s", stBText)
	}
	if leaseB["owner"] != "Bot A" || leaseB["mine"] != false || leaseB["in_flight"] != false || leaseB["expires_in_ms"] != float64(25000) {
		t.Errorf("unexpected screen_lease for Bot B: %v", leaseB)
	}

	stAText, _ := callTool(t, app, ctxA, "phone_status", nil)
	leaseA := decode(t, stAText)["screen_lease"].(map[string]any)
	if leaseA["mine"] != true {
		t.Errorf("screen_lease.mine for Bot A = %v, want true", leaseA["mine"])
	}

	// Sliding TTL: Bot A acts again at t=25s, extending the lease to t=55s.
	clock.t = clock.t.Add(20 * time.Second)
	if _, isErr := callTool(t, app, ctxA, "phone_type", map[string]any{"text": "hi"}); isErr {
		t.Fatal("Bot A phone_type failed while holding lease")
	}

	// At t=35s (past the original 30s expiry), Bot B is still blocked with 20s left.
	clock.t = clock.t.Add(10 * time.Second)
	text, isErr = callTool(t, app, ctxB, "phone_click", map[string]any{"text": "Go"})
	if !isErr {
		t.Fatalf("Bot B should still be blocked after sliding renewal: %s", text)
	}
	if got := decode(t, text)["retry_after_ms"]; got != float64(20000) {
		t.Errorf("retry_after_ms = %v, want 20000", got)
	}

	// At t=55s (30s after Bot A's last call), the lease expires and Bot B takes over.
	clock.t = clock.t.Add(20 * time.Second)
	stFreeText, _ := callTool(t, app, ctxB, "phone_status", nil)
	if _, hasLease := decode(t, stFreeText)["screen_lease"]; hasLease {
		t.Errorf("expired lease should not appear in phone_status: %s", stFreeText)
	}
	if text, isErr := callTool(t, app, ctxB, "phone_click", map[string]any{"text": "Go"}); isErr {
		t.Fatalf("Bot B should acquire lease after expiry: %s", text)
	}
	stAfterText, _ := callTool(t, app, ctxA, "phone_status", nil)
	leaseAfter := decode(t, stAfterText)["screen_lease"].(map[string]any)
	if leaseAfter["owner"] != "Bot B" || leaseAfter["mine"] != false {
		t.Errorf("Bot B should now own screen_lease: %v", leaseAfter)
	}
}

func TestScreenLeaseReadShortHoldAndPromotion(t *testing.T) {
	app, clock := newLeasedBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{"outcome": "sent"}
	})
	ctxA := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Reader"})
	ctxB := withCaller(context.Background(), rpcCaller{ClientID: "client_b", ClientName: "Driver"})

	// A read-only start holds the screen for 10s so node_ids stay intact for a follow-up.
	if text, isErr := callTool(t, app, ctxA, "phone_get_tree", nil); isErr {
		t.Fatalf("Bot A get_tree failed: %s", text)
	}
	clock.t = clock.t.Add(3 * time.Second)
	text, isErr := callTool(t, app, ctxB, "phone_click", map[string]any{"text": "Send"})
	if !isErr {
		t.Fatalf("Bot B should be blocked during 10s read hold: %s", text)
	}
	if got := decode(t, text)["retry_after_ms"]; got != float64(7000) {
		t.Errorf("retry_after_ms = %v, want 7000", got)
	}

	// After 10s total, the read hold expires and Bot B can take over.
	clock.t = clock.t.Add(7 * time.Second)
	if text, isErr := callTool(t, app, ctxB, "phone_get_tree", nil); isErr {
		t.Fatalf("Bot B get_tree should succeed after 10s read hold: %s", text)
	}
	// Bot B promotes its read hold to a 30s control lease, then reads the screen again.
	// The read must NOT shrink the 30s control lease back down to 10s.
	clock.t = clock.t.Add(2 * time.Second)
	if text, isErr := callTool(t, app, ctxB, "phone_click", map[string]any{"text": "Send"}); isErr {
		t.Fatalf("Bot B click failed: %s", text)
	}
	clock.t = clock.t.Add(2 * time.Second)
	if text, isErr := callTool(t, app, ctxB, "phone_get_tree", nil); isErr {
		t.Fatalf("Bot B follow-up get_tree failed: %s", text)
	}

	clock.t = clock.t.Add(15 * time.Second)
	text, isErr = callTool(t, app, ctxA, "phone_get_tree", nil)
	if !isErr {
		t.Fatalf("Bot A should still be blocked (control lease should remain 30s): %s", text)
	}
	if got := decode(t, text)["retry_after_ms"]; got != float64(15000) {
		t.Errorf("retry_after_ms = %v, want 15000", got)
	}
}

func TestScreenLeaseInFlightDoesNotExpire(t *testing.T) {
	started := make(chan struct{})
	finish := make(chan struct{})
	app, clock := newLeasedBridgeApp(t, func(req bridgeRequest) any {
		if req.Action == "status" {
			return map[string]any{"screen_on": true}
		}
		if req.Action == "scroll" {
			close(started)
			<-finish
		}
		return map[string]any{"outcome": "sent"}
	})
	var clockMu sync.Mutex
	app.now = func() time.Time {
		clockMu.Lock()
		defer clockMu.Unlock()
		return clock.t
	}
	advance := func(d time.Duration) {
		clockMu.Lock()
		clock.t = clock.t.Add(d)
		clockMu.Unlock()
	}

	ctxA := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Bot A"})
	ctxB := withCaller(context.Background(), rpcCaller{ClientID: "client_b", ClientName: "Bot B"})

	done := make(chan bool, 1)
	go func() {
		_, isErr := callTool(t, app, ctxA, "phone_scroll", map[string]any{"direction": "down"})
		done <- isErr
	}()
	<-started

	// Even if 45s pass while the tool is still in flight, the lease stays active.
	advance(45 * time.Second)
	text, isErr := callTool(t, app, ctxB, "phone_click", map[string]any{"text": "Next"})
	if !isErr {
		t.Fatalf("Bot B should be rejected while Bot A is in flight: %s", text)
	}
	m := decode(t, text)
	if m["error_code"] != "busy" || m["in_flight"] != true || m["busy_by"] != "Bot A" {
		t.Errorf("unexpected in-flight busy payload: %s", text)
	}

	stText, _ := callTool(t, app, ctxB, "phone_status", nil)
	lease := decode(t, stText)["screen_lease"].(map[string]any)
	if lease["in_flight"] != true || lease["active_tool"] != "phone_scroll" {
		t.Errorf("unexpected in-flight screen_lease: %v", lease)
	}
	if _, hasExp := lease["expires_in_ms"]; hasExp {
		t.Errorf("in-flight screen_lease should not report expires_in_ms: %v", lease)
	}

	close(finish)
	if <-done {
		t.Fatal("Bot A phone_scroll failed")
	}

	// Idle TTL starts when the call finishes: 29s later still held, 30s later free.
	advance(29 * time.Second)
	if _, isErr := callTool(t, app, ctxB, "phone_click", map[string]any{"text": "Next"}); !isErr {
		t.Fatal("Bot B should still be blocked 29s after Bot A finished")
	}
	advance(1 * time.Second)
	if text, isErr := callTool(t, app, ctxB, "phone_click", map[string]any{"text": "Next"}); isErr {
		t.Fatalf("Bot B should succeed 30s after Bot A finished: %s", text)
	}
}

func TestRevokeAllClearsScreenLease(t *testing.T) {
	app, _ := newLeasedBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{"outcome": "sent"}
	})
	ctxA := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Bot A"})
	if _, isErr := callTool(t, app, ctxA, "phone_open_app", map[string]any{"app": "Chrome"}); isErr {
		t.Fatal("Bot A open_app failed")
	}
	if app.lease.snapshot("") == nil {
		t.Fatal("expected active lease before revokeAll")
	}
	if _, _, err := app.revokeAll(); err != nil {
		t.Fatalf("revokeAll failed: %v", err)
	}
	if snap := app.lease.snapshot(""); snap != nil {
		t.Fatalf("lease survived revokeAll: %+v", snap)
	}
}

func TestHTTPMultiBotScreenLeaseEndToEnd(t *testing.T) {
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		var req bridgeRequest
		_ = json.NewDecoder(r.Body).Decode(&req)
		if req.Action == "get_notifications" {
			_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "result": map[string]any{"count": 0, "notifications": []any{}}})
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "result": map[string]any{"outcome": "sent"}})
	})
	t.Cleanup(bridge.Close)

	app := newApp(t.TempDir(), bridge.URL, "secret")
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	app.now = clock.now
	app.pairingCode = func() (string, error) { return testCode, nil }
	srv := httptest.NewServer(app)
	t.Cleanup(srv.Close)

	pairNamedBot := func(name string) string {
		t.Helper()
		regBody, _ := json.Marshal(map[string]any{
			"client_name":                name,
			"redirect_uris":              []string{testRedirect},
			"token_endpoint_auth_method": "none",
		})
		regResp, err := http.Post(srv.URL+"/oauth/register", "application/json", bytes.NewReader(regBody))
		if err != nil {
			t.Fatal(err)
		}
		defer regResp.Body.Close()
		var reg struct {
			ClientID string `json:"client_id"`
		}
		_ = json.NewDecoder(regResp.Body).Decode(&reg)
		code := approve(t, srv, reg.ClientID)
		status, tok := exchange(t, srv, url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {code},
			"client_id":     {reg.ClientID},
			"code_verifier": {testVerifier},
		})
		if status != http.StatusOK {
			t.Fatalf("token exchange for %s failed: %d %v", name, status, tok)
		}
		return tok["access_token"].(string)
	}

	tokAlpha := pairNamedBot("Alpha Bot")
	tokBeta := pairNamedBot("Beta Bot")

	postTool := func(token, name string, args map[string]any) (map[string]any, bool) {
		t.Helper()
		payload, _ := json.Marshal(map[string]any{
			"jsonrpc": "2.0",
			"id":      1,
			"method":  "tools/call",
			"params":  map[string]any{"name": name, "arguments": args},
		})
		req, _ := http.NewRequest(http.MethodPost, srv.URL+"/mcp", bytes.NewReader(payload))
		req.Header.Set("Authorization", "Bearer "+token)
		req.Header.Set("Content-Type", "application/json")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("HTTP %d for %s", resp.StatusCode, name)
		}
		var rpc struct {
			Result struct {
				IsError bool `json:"isError"`
				Content []struct {
					Text string `json:"text"`
				} `json:"content"`
			} `json:"result"`
		}
		if err := json.NewDecoder(resp.Body).Decode(&rpc); err != nil {
			t.Fatal(err)
		}
		return decode(t, rpc.Result.Content[0].Text), rpc.Result.IsError
	}

	if _, isErr := postTool(tokAlpha, "phone_open_app", map[string]any{"app": "Messages"}); isErr {
		t.Fatal("Alpha Bot open_app failed")
	}

	// Beta Bot cannot inspect or touch the screen while Alpha holds the lease.
	m, isErr := postTool(tokBeta, "phone_get_tree", nil)
	if !isErr || m["error_code"] != "busy" || m["busy_by"] != "Alpha Bot" {
		t.Fatalf("Beta Bot get_tree = (%v, isErr=%v), want busy by Alpha Bot", m, isErr)
	}

	// Beta Bot can still read notifications.
	if m, isErr := postTool(tokBeta, "phone_notifications", nil); isErr {
		t.Fatalf("Beta Bot notifications failed: %v", m)
	}

	// After 30s idle, Beta Bot takes over cleanly.
	clock.t = clock.t.Add(30 * time.Second)
	if m, isErr := postTool(tokBeta, "phone_open_app", map[string]any{"app": "Calendar"}); isErr {
		t.Fatalf("Beta Bot open_app should succeed after expiry: %v", m)
	}
}

func TestScreenLeaseConcurrentRace(t *testing.T) {
	lease := newScreenLease(time.Now)
	callers := []rpcCaller{
		{ClientID: "c1", ClientName: strings.Repeat("A", 80)},
		{ClientID: "c2", ClientName: "Bot 2"},
		{ClientID: "c3", ClientName: "Bot 3"},
	}

	var activeOwner atomic.Value
	activeOwner.Store("")

	var wg sync.WaitGroup
	for i := 0; i < 12; i++ {
		caller := callers[i%len(callers)]
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 100; j++ {
				use := screenControl
				if j%2 == 0 {
					use = screenRead
				}
				rel, _, conflict := lease.acquire(caller, "phone_click", use)
				if conflict == nil {
					prev := activeOwner.Swap(caller.ClientID).(string)
					if prev != "" && prev != caller.ClientID {
						t.Errorf("concurrent owners overlapped: %s and %s", prev, caller.ClientID)
					}
					_ = lease.snapshot(caller.ClientID)
					activeOwner.CompareAndSwap(caller.ClientID, "")
					rel()
				}
			}
		}()
	}
	wg.Wait()
	lease.clear()
	if snap := lease.snapshot(""); snap != nil {
		t.Fatalf("expected cleared lease, got %+v", snap)
	}
}

func TestScreenLeaseForwardsCallerMetaToBridge(t *testing.T) {
	var seen []bridgeRequest
	app, _ := newLeasedBridgeApp(t, func(req bridgeRequest) any {
		seen = append(seen, req)
		return map[string]any{"outcome": "sent"}
	})
	ctxA := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Muse"})
	callTool(t, app, ctxA, "phone_get_tree", nil)
	callTool(t, app, ctxA, "phone_click", map[string]any{"text": "OK"})
	callTool(t, app, ctxA, "phone_get_tree", nil)
	callTool(t, app, ctxA, "phone_notifications", nil)

	if len(seen) != 4 {
		t.Fatalf("got %d bridge calls, want 4", len(seen))
	}
	// The phone keys a client's operation_ids by this id, so it has to come
	// from the token and never from the tool's arguments.
	for i, req := range seen {
		if req.CallerID != "client_a" {
			t.Errorf("call %d went out as caller %q, want client_a", i, req.CallerID)
		}
	}
	if seen[0].CallerName != "Muse" || seen[0].LeaseTTLMs != 10000 {
		t.Errorf("read call meta = (%q, %d), want (Muse, 10000)", seen[0].CallerName, seen[0].LeaseTTLMs)
	}
	if seen[1].CallerName != "Muse" || seen[1].LeaseTTLMs != 30000 {
		t.Errorf("control call meta = (%q, %d), want (Muse, 30000)", seen[1].CallerName, seen[1].LeaseTTLMs)
	}
	if seen[2].CallerName != "Muse" || seen[2].LeaseTTLMs != 30000 {
		t.Errorf("post-control read meta = (%q, %d), want (Muse, 30000)", seen[2].CallerName, seen[2].LeaseTTLMs)
	}
	if seen[3].CallerName != "Muse" || seen[3].LeaseTTLMs != 0 {
		t.Errorf("non-screen call meta = (%q, %d), want (Muse, 0)", seen[3].CallerName, seen[3].LeaseTTLMs)
	}
}
