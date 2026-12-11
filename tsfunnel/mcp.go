package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"sort"
	"strings"
	"time"
)

const (
	// phoneBudgetMs is the longest the Android side lets one RPC run
	// (BridgeService.MAX_BUDGET_MS). The HTTP client waits 5 seconds longer, so
	// a wait or scroll loop that runs out of budget still gets to report its
	// own structured result instead of being cut off by a transport timeout.
	phoneBudgetMs   = 15000
	phoneRPCTimeout = (phoneBudgetMs + 5000) * time.Millisecond
)

// The outcome contract of every tool that changes something on the phone.
const (
	outcomeSent    = "sent"     // delivered once
	outcomeNotSent = "not_sent" // rejected before delivery; safe to retry once the cause is fixed
	outcomeUnknown = "unknown"  // may have been delivered; inspect before retrying
)

// phoneError is a failed phone RPC, classified by whether the input could
// have reached the device.
type phoneError struct {
	Outcome string
	Code    string
	Msg     string
}

func (e *phoneError) Error() string { return e.Msg }

// transportError classifies a failure to reach the Android bridge. A refused
// or failed connect means the request never left; anything after that
// (timeout, EOF, cancellation) leaves the action's fate open.
func transportError(err error) *phoneError {
	var op *net.OpError
	if errors.As(err, &op) && op.Op == "dial" {
		return &phoneError{outcomeNotSent, "bridge_unreachable", "phone bridge unreachable: " + err.Error()}
	}
	code := "bridge_interrupted"
	var ne net.Error
	switch {
	case errors.Is(err, context.Canceled):
		code = "request_cancelled"
	case errors.Is(err, context.DeadlineExceeded), errors.As(err, &ne) && ne.Timeout():
		code = "bridge_timeout"
	}
	return &phoneError{outcomeUnknown, code, "phone bridge did not answer: " + err.Error()}
}

func (a *App) callPhoneRPC(ctx context.Context, action string, params map[string]any) (json.RawMessage, error) {
	return a.callPhoneRPCWithMeta(ctx, action, params, rpcCaller{}, 0)
}

// linkPhoneError classifies a failed call over the local link. Whatever
// failed before the bridge proved that it holds the link secret never
// carried the request, so it is not_sent whatever the cause.
func linkPhoneError(le *linkError) *phoneError {
	switch {
	case errors.Is(le, errLinkNotConfigured), errors.Is(le, errLinkUnverified), errors.Is(le, errLinkRefused):
		return &phoneError{outcomeNotSent, "bridge_unverified", "the phone bridge did not prove it is the DroidPod app; nothing was sent"}
	case errors.Is(le, errLinkBadAnswer):
		return &phoneError{outcomeUnknown, "bridge_bad_response", "phone bridge sent an unreadable answer"}
	}
	pe := transportError(le.err)
	if !le.sent {
		pe.Outcome = outcomeNotSent
		if pe.Code != "request_cancelled" {
			pe.Code = "bridge_unreachable"
		}
	}
	return pe
}

// callPhoneRPCWithMeta also tells the phone who is calling: the name is for
// the on-screen indicator, the id is what the phone keys a client's own
// state by (an operation_id belongs to the client that chose it).
func (a *App) callPhoneRPCWithMeta(ctx context.Context, action string, params map[string]any, caller rpcCaller, leaseTTLMs int64) (json.RawMessage, error) {
	if params == nil {
		params = map[string]any{}
	}
	reqBody := map[string]any{
		"action":      action,
		"params":      params,
		"deadline_ms": phoneBudgetMs,
	}
	if caller.ClientID != "" {
		reqBody["caller_name"] = caller.displayName()
		reqBody["caller_id"] = caller.ClientID
	}
	if leaseTTLMs > 0 {
		reqBody["lease_ttl_ms"] = leaseTTLMs
	}
	payload, _ := json.Marshal(reqBody)
	_, body, lerr := a.link.call(ctx, a.httpClient, a.localRPCURL, http.MethodPost, payload)
	if lerr != nil {
		return nil, linkPhoneError(lerr)
	}
	var rpcResp struct {
		OK        bool            `json:"ok"`
		Result    json.RawMessage `json:"result"`
		Error     string          `json:"error"`
		ErrorCode string          `json:"error_code"`
	}
	if err := json.Unmarshal(body, &rpcResp); err != nil {
		return nil, &phoneError{outcomeUnknown, "bridge_bad_response", "phone bridge sent an unreadable answer"}
	}
	if !rpcResp.OK {
		// The bridge only answers ok:false for requests it refused to run.
		if rpcResp.Error == "" {
			rpcResp.Error = "phone bridge refused the request"
		}
		if rpcResp.ErrorCode == "" {
			rpcResp.ErrorCode = "bridge_error"
		}
		return nil, &phoneError{outcomeNotSent, rpcResp.ErrorCode, rpcResp.Error}
	}
	return rpcResp.Result, nil
}

const serverVersion = "0.5.0"

// mcpInstructions is sent once at initialize; keep it within 150 words.
const mcpInstructions = "DroidPod drives a real Android phone. " +
	"Input tools return `outcome`: `sent` (delivered once), `not_sent` (rejected before delivery; fix the `error_code`/`hint`, then retry) or `unknown` (may have been delivered: check the screen or `phone_status.last_actions` first, never blindly resend). " +
	"Screens come as a compact tree, one line per node: `[node_id] Class \"text\" #res_id flags [l,t,r,b]`. " +
	"Input tools already return the settled tree (`return_tree:false` skips it), so do not call `phone_get_tree` after them. " +
	"A `node_id` is valid only for the latest tree; an old one fails with `stale_node` plus a fresh tree. " +
	"Use `phone_wait` instead of polling, and `phone_scroll` with `until_text` to find off-screen items. " +
	"`phone_type` replaces the field text and reports `value_before`. " +
	"`phone_reply_notification` answers without opening the app; an identical reply within 60s is refused unless `allow_duplicate`, and `operation_id` makes retries idempotent."

type toolSpec struct {
	action   string
	mutating bool
	screen   screenUse
}

var toolActions = map[string]toolSpec{
	"phone_status":             {"status", false, screenNone},
	"phone_get_tree":           {"get_tree", false, screenRead},
	"phone_screenshot":         {"screenshot", false, screenRead},
	"phone_wait":               {"wait", false, screenRead},
	"phone_list_apps":          {"list_apps", false, screenNone},
	"phone_notifications":      {"get_notifications", false, screenNone},
	"phone_click":              {"click", true, screenControl},
	"phone_type":               {"type", true, screenControl},
	"phone_scroll":             {"scroll", true, screenControl},
	"phone_global_action":      {"global_action", true, screenControl},
	"phone_open_app":           {"open_app", true, screenControl},
	"phone_open_url":           {"open_url", true, screenControl},
	"phone_reply_notification": {"reply_notification", true, screenNone},
}

// readOnlyTools is the tool list for a token without the control scope.
func readOnlyTools() []map[string]any {
	var out []map[string]any
	for _, tool := range mcpTools {
		name, _ := tool["name"].(string)
		if spec, ok := toolActions[name]; ok && !spec.mutating {
			out = append(out, tool)
		}
	}
	return out
}

func schema(required []string, props map[string]any) map[string]any {
	s := map[string]any{"type": "object", "properties": props}
	if len(required) > 0 {
		s["required"] = required
	}
	return s
}

func prop(typ, desc string) map[string]any {
	p := map[string]any{"type": typ}
	if desc != "" {
		p["description"] = desc
	}
	return p
}

func enumProp(desc string, values ...string) map[string]any {
	p := prop("string", desc)
	p["enum"] = values
	return p
}

var returnTreeProp = prop("boolean", "Default true: wait for the screen to settle and return the fresh tree. false returns immediately without one.")

var mcpTools = []map[string]any{
	{
		"name":        "phone_status",
		"description": "Phone state: screen_on, is_locked, ime_visible, screen_size, foreground_package, top windows, service health (accessibility_enabled, notification_listener_enabled, battery_optimization_ignored, post_notifications_granted, plus issues[] with code and user_action only when a permission or setup check needs user attention), sensitive_app_active (the foreground app is protected by Sensitive App Guard and cannot be read or touched), screen_lease (present while a client holds the screen lease, with owner, mine, in_flight and expires_in_ms), and last_actions (the 5 most recent inputs with their outcome). Read last_actions after an `unknown` outcome before retrying.",
		"inputSchema": schema(nil, map[string]any{}),
	},
	{
		"name":        "phone_get_tree",
		"description": "The current screen as a compact tree, one line per node: [node_id] Class \"text\" desc=\"…\" hint=\"…\" #res_id flags [left,top,right,bottom]. Labels inside a clickable row are folded into that row's line. Password values are never shown. node_ids are valid only until the next tree is returned, and every input tool returns one, so this is rarely needed right after an input.",
		"inputSchema": schema(nil, map[string]any{
			"format":           enumProp("compact (default) or json (one object per node).", "compact", "json"),
			"only_interactive": prop("boolean", "Default true: interactive or labeled nodes only. false also lists bare containers."),
			"max_nodes":        prop("integer", "Default 120 (10-300). Over the cap, text-only nodes are dropped first and truncated=true."),
		}),
	},
	{
		"name":        "phone_screenshot",
		"description": "Visual fallback: a JPEG of the screen, for when the tree is empty or not enough (canvas, WebView, images). To click a point seen in the image, pass its image pixel to phone_click with coord_space:\"screenshot\".",
		"inputSchema": schema(nil, map[string]any{
			"max_width": prop("integer", "Max width in pixels (default 540, max 1080)."),
			"quality":   prop("integer", "JPEG quality 30-95 (default 75)."),
		}),
	},
	{
		"name":        "phone_click",
		"description": "Click one target, delivered exactly once. Select by node_id (preferred), text (text or description; an exact match wins), res_id, or x/y. When several distinct targets match nothing is clicked: the result is not_sent / ambiguous_selector with candidates[].node_id to choose from. Returns the settled screen with window_changed and app_changed, which describe what the click led to and are not errors.",
		"inputSchema": schema(nil, map[string]any{
			"node_id":     prop("integer", "node_id from the latest tree."),
			"text":        prop("string", "Visible text or content description. Can be combined with res_id."),
			"res_id":      prop("string", "Resource id, short (\"send\") or full (\"pkg:id/send\")."),
			"x":           prop("integer", ""),
			"y":           prop("integer", ""),
			"coord_space": enumProp("What x/y are measured in: screen pixels (default) or pixels of the last phone_screenshot image.", "screen", "screenshot"),
			"long_click":  prop("boolean", ""),
			"return_tree": returnTreeProp,
		}),
	},
	{
		"name":        "phone_type",
		"description": "Set the text of the focused input field, or of node_id (any Unicode text). Existing text is replaced and reported as value_before; append:true adds to it instead. Reports value and value_matches; password fields are typed into but never read back. submit:true then triggers the field's IME action (search/go/send/done), and text may be omitted to submit only. A multiline chat box has no IME action: you get submit_sent:false with submit_reason:\"no_ime_action\", so click the app's send button. With no field focused the result is not_sent / no_focused_field with candidates.",
		"inputSchema": schema(nil, map[string]any{
			"text":        prop("string", "Text to enter. Optional when submit is true."),
			"node_id":     prop("integer", "Input field from the latest tree. Default: the focused field."),
			"append":      prop("boolean", "Add to the existing text instead of replacing it."),
			"submit":      prop("boolean", "Trigger the field's IME action after typing."),
			"return_tree": returnTreeProp,
		}),
	},
	{
		"name":        "phone_scroll",
		"description": "Scroll by direction (\"down\" reveals content further down), optionally inside the scrollable node_id. With until_text it keeps scrolling until that text is visible (found:true, match.node_id), the list ends (reached_end) or max_scrolls / the 12s budget runs out (budget_exhausted); text inside input fields does not count. Or swipe between screen coordinates with x1,y1,x2,y2.",
		"inputSchema": schema(nil, map[string]any{
			"direction":   enumProp("Default down.", "down", "up", "left", "right"),
			"node_id":     prop("integer", "Scrollable node from the latest tree. Default: the largest one."),
			"until_text":  prop("string", "Stop as soon as this text (or description) is visible."),
			"exact":       prop("boolean", "With until_text: require an exact match (case-insensitive) instead of a substring match. Default false."),
			"max_scrolls": prop("integer", "With until_text: default 8, max 25."),
			"x1":          prop("integer", "Coordinate swipe start x; use with y1, x2, y2 instead of direction."),
			"y1":          prop("integer", ""),
			"x2":          prop("integer", ""),
			"y2":          prop("integer", ""),
			"duration_ms": prop("integer", "Coordinate swipe duration (default 300, max 3000)."),
			"return_tree": returnTreeProp,
		}),
	},
	{
		"name":        "phone_wait",
		"description": "Wait up to timeout_ms until every given condition holds, then return the screen: text is visible, text_gone is no longer visible, package is the foreground app. Set exact:true to require exact (case-insensitive) text matching instead of substring matching. matched:false with budget_exhausted:true means it timed out. Use this instead of polling phone_get_tree. Text inside input fields does not count.",
		"inputSchema": schema(nil, map[string]any{
			"text":        prop("string", "Text or description that must be visible."),
			"text_gone":   prop("string", "Text or description that must have disappeared."),
			"exact":       prop("boolean", "Require an exact match (case-insensitive) for text / text_gone instead of a substring match. Default false."),
			"package":     prop("string", "Package that must be in the foreground."),
			"timeout_ms":  prop("integer", "Default 5000, max 10000."),
			"return_tree": prop("boolean", "Default true. false returns only matched / waited_ms."),
		}),
	},
	{
		"name":        "phone_global_action",
		"description": "System action: back, home, recents, notifications (open the shade) or wake. wake reports honestly whether the screen came on and cannot unlock a locked phone.",
		"inputSchema": schema([]string{"action"}, map[string]any{
			"action":      enumProp("", "back", "home", "recents", "notifications", "wake"),
			"return_tree": returnTreeProp,
		}),
	},
	{
		"name":        "phone_list_apps",
		"description": "List installed launchable apps (name and package), optionally filtered by query.",
		"inputSchema": schema(nil, map[string]any{
			"query": prop("string", ""),
		}),
	},
	{
		"name":        "phone_open_app",
		"description": "Launch an app by package or display name (e.g. \"com.android.chrome\" or \"Chrome\") and wait for it: launched tells whether it reached the foreground. Wakes the screen first; a locked phone gives not_sent / device_locked, several matching apps give ambiguous_app with candidates, and an app covered by Sensitive App Guard gives blocked_app.",
		"inputSchema": schema([]string{"app"}, map[string]any{
			"app":         prop("string", ""),
			"return_tree": returnTreeProp,
		}),
	},
	{
		"name":        "phone_open_url",
		"description": "Open an http(s) URL with the phone's default handler and return the resulting screen. App schemes (e.g. geo: or spotify:) need allow_deep_link:true; intent:, file: and content: URLs are always refused.",
		"inputSchema": schema([]string{"url"}, map[string]any{
			"url":             prop("string", ""),
			"allow_deep_link": prop("boolean", "Allow a non-http(s) app scheme."),
			"return_tree":     returnTreeProp,
		}),
	},
	{
		"name":        "phone_notifications",
		"description": "Recent notifications, captured in real time even with the screen off (chat messages included). Replyable ones carry a reply_key bound to that conversation. Notifications from apps covered by Sensitive App Guard are left out.",
		"inputSchema": schema(nil, map[string]any{
			"package_filter": prop("string", ""),
			"limit":          prop("integer", "Default 30, max 100."),
			"only_replyable": prop("boolean", ""),
		}),
	},
	{
		"name":        "phone_reply_notification",
		"description": "Reply through a notification's inline reply (RemoteInput) without opening the app or the screen. If the reply_key no longer names the same conversation the result is not_sent / notification_changed or notification_gone: read phone_notifications again. The same message to the same conversation within 60s is refused (duplicate_suspected) unless allow_duplicate. Pass a unique operation_id so a retry returns the first result instead of sending twice; an id is yours alone and stands for one message, so reusing it for another message gives not_sent / operation_id_conflict. app_acknowledged tells whether the app updated its notification within 2s of delivery.",
		"inputSchema": schema([]string{"reply_key", "message"}, map[string]any{
			"reply_key":       prop("string", "From phone_notifications."),
			"message":         prop("string", ""),
			"operation_id":    prop("string", "Idempotency key chosen by the caller."),
			"allow_duplicate": prop("boolean", "Send even if this exact message just went to the same conversation."),
		}),
	},
}

// errorHints tell the agent what to do next for each error_code.
var errorHints = map[string]string{
	"busy":                           "Another client or input is using the phone. Wait briefly (see retry_after_ms or phone_status), then retry.",
	"stale_node":                     "Use a node_id from the screen attached to this result.",
	"ambiguous_selector":             "Pick one of candidates[].node_id and call again with node_id.",
	"no_match":                       "Check the attached screen for the exact text, or scroll with until_text.",
	"reached_end":                    "Already at the end in this direction; scroll the other way or look elsewhere.",
	"obscured":                       "Another window covers that point. Dismiss it or wait, then retry.",
	"device_locked":                  "DroidPod cannot unlock the phone. Ask the user to unlock it.",
	"screen_off":                     "Call phone_global_action with action \"wake\" first.",
	"wake_failed":                    "Ask the user to turn the screen on.",
	"no_focused_field":               "Pass one of candidates[].node_id as node_id, or click the field first.",
	"no_ime_action":                  "Click the app's send or search button instead of submit.",
	"node_disabled":                  "The control is disabled; something else on screen must be completed first.",
	"notification_changed":           "Call phone_notifications again and use the new reply_key.",
	"notification_gone":              "Call phone_notifications again; open the app if the conversation has no notification.",
	"not_replyable":                  "Open the app to reply instead.",
	"duplicate_suspected":            "Pass allow_duplicate:true only if repeating the message is intended.",
	"in_flight":                      "Repeat the same call shortly to get the first call's result.",
	"ambiguous_app":                  "Call again with one of candidates[].package.",
	"app_not_found":                  "Use phone_list_apps to find the package.",
	"deep_link_not_allowed":          "Pass allow_deep_link:true if opening an app link is intended.",
	"accessibility_disabled":         "Ask the user to enable DroidPod under Settings > Accessibility.",
	"notification_listener_disabled": "Ask the user to enable notification access for DroidPod.",
	"bridge_unreachable":             "Nothing was sent. The phone app is restarting; retry in a few seconds.",
	"insufficient_scope":             "Nothing was sent. This connection can only read. To control the phone, the user has to remove the DroidPod server from this client, add it again and approve it with the phone:control scope.",
	"bridge_unverified":              "Nothing was sent. The phone app is restarting; retry in a few seconds. If it keeps failing, ask the user to open the DroidPod app.",
	"blocked_app":                    "This app is protected by Sensitive App Guard in the DroidPod settings on the phone, so its screen is neither read nor touched. Leave it with phone_global_action home or phone_open_app; only the user can change the setting.",
	"operation_id_conflict":          "Nothing was sent. This operation_id was already used for a different reply. Use a new operation_id for each new message, and repeat an id only to retry the very same call.",
	"blocked_notification":           "A notification from an app protected by Sensitive App Guard is showing (notification shade, lock screen or a banner), so no screenshot is taken. phone_get_tree still reads this screen with that notification left out. Close the shade or wait for the banner to go, then retry.",
	"protected_ui":                   "Leave this screen with phone_global_action home or phone_open_app. Its tree can still be read with phone_get_tree; the pairing code is never included.",
	"paused":                         "DroidPod is paused on the phone. Ask the user to tap Resume in the DroidPod app.",
}

// hiddenProtectedNote explains rows that are missing from a tree: content of a
// protected app shown outside its own windows, such as its notifications.
const hiddenProtectedNote = "content of an app protected by Sensitive App Guard (such as its notifications) is on this screen and was left out of the tree."

// blockedScreenNote replaces the tree of a screen an input led into but that
// Sensitive App Guard does not let the client see.
const blockedScreenNote = "this screen belongs to an app protected by Sensitive App Guard and is not shown. Leave it with phone_global_action home or phone_open_app."

const unknownHint = "The input may have been delivered. Check the screen and phone_status.last_actions before retrying."

func addHint(m map[string]any, code string) {
	if _, has := m["hint"]; has {
		return
	}
	if h, ok := errorHints[code]; ok {
		m["hint"] = h
	} else if m["outcome"] == outcomeUnknown {
		m["hint"] = unknownHint
	}
}

// compactJSON marshals without indentation or HTML escaping: tool results are
// read by a model, where every byte of padding is paid for in tokens.
func compactJSON(v any) []byte {
	var b bytes.Buffer
	enc := json.NewEncoder(&b)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(v); err != nil {
		return []byte("null")
	}
	return bytes.TrimRight(b.Bytes(), "\n")
}

var (
	leadKeys = []string{"outcome", "error_code", "error", "hint"}
	tailKeys = []string{"candidates", "screen"}
)

// marshalResult writes the verdict first and the bulky parts last.
func marshalResult(m map[string]any) string {
	placed := map[string]bool{}
	for _, k := range leadKeys {
		placed[k] = true
	}
	for _, k := range tailKeys {
		placed[k] = true
	}
	var middle []string
	for k := range m {
		if !placed[k] {
			middle = append(middle, k)
		}
	}
	sort.Strings(middle)

	var b bytes.Buffer
	b.WriteByte('{')
	first := true
	for _, group := range [][]string{leadKeys, middle, tailKeys} {
		for _, k := range group {
			v, ok := m[k]
			if !ok {
				continue
			}
			if !first {
				b.WriteByte(',')
			}
			first = false
			b.Write(compactJSON(k))
			b.WriteByte(':')
			b.Write(compactJSON(v))
		}
	}
	b.WriteByte('}')
	return b.String()
}

func field(v any) string {
	if v == nil {
		return "?"
	}
	return fmt.Sprint(v)
}

// renderScreen prints a compact screen: one metadata line, one windows line,
// then the tree the phone already formatted, one node per line.
func renderScreen(sc map[string]any) string {
	var b strings.Builder
	fmt.Fprintf(&b, "screen: package=%s", field(sc["package"]))
	if tp, _ := sc["tree_package"].(string); tp != "" {
		fmt.Fprintf(&b, " tree_package=%s", tp)
	}
	fmt.Fprintf(&b, " screen_on=%s is_locked=%s ime_visible=%s truncated=%s nodes=%s",
		field(sc["screen_on"]), field(sc["is_locked"]), field(sc["ime_visible"]),
		field(sc["truncated"]), field(sc["node_count"]))
	if om, ok := sc["omitted"]; ok {
		fmt.Fprintf(&b, " omitted=%s", field(om))
	}
	hidden, hasHidden := sc["hidden_protected"]
	if hasHidden {
		fmt.Fprintf(&b, " hidden_protected=%s", field(hidden))
	}
	screenErr, _ := sc["error"].(string)
	if screenErr != "" {
		fmt.Fprintf(&b, " error=%s", screenErr)
	}
	if ws, _ := sc["windows"].([]any); len(ws) > 0 {
		b.WriteString("\nwindows:")
		for i, raw := range ws {
			w, _ := raw.(map[string]any)
			if w == nil {
				continue
			}
			if i > 0 {
				b.WriteString(" |")
			}
			fmt.Fprintf(&b, " %s", field(w["type"]))
			if pkg, _ := w["package"].(string); pkg != "" {
				fmt.Fprintf(&b, " %s", pkg)
			}
			if title, _ := w["title"].(string); title != "" {
				fmt.Fprintf(&b, " %q", title)
			}
			if bounds, ok := w["bounds"]; ok {
				b.WriteByte(' ')
				b.Write(compactJSON(bounds))
			}
			if w["active"] == true {
				b.WriteString(" active")
			}
		}
	}
	if tree, _ := sc["tree"].(string); tree != "" {
		b.WriteByte('\n')
		b.WriteString(tree)
	}
	if screenErr == "blocked_app" {
		b.WriteString("\nnote: " + blockedScreenNote)
	}
	if hasHidden {
		b.WriteString("\nnote: " + hiddenProtectedNote)
	}
	return b.String()
}

// renderToolResult turns a bridge result into the tool's text. A result that
// carries an error_code is a tool error.
func renderToolResult(raw json.RawMessage) (string, bool) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var m map[string]any
	if err := dec.Decode(&m); err != nil || m == nil {
		var buf bytes.Buffer
		if json.Compact(&buf, raw) == nil {
			return buf.String(), false
		}
		return string(raw), false
	}
	isError := false
	if code, _ := m["error_code"].(string); code != "" {
		isError = true
		addHint(m, code)
	}
	screenText := ""
	if sc, ok := m["screen"].(map[string]any); ok {
		if f, _ := sc["format"].(string); f == "json" {
			delete(sc, "format")
		} else {
			screenText = renderScreen(sc)
			delete(m, "screen")
		}
	}
	var parts []string
	if len(m) > 0 {
		parts = append(parts, marshalResult(m))
	}
	if screenText != "" {
		parts = append(parts, screenText)
	}
	return strings.Join(parts, "\n"), isError
}

func textResult(id any, text string, isError bool) map[string]any {
	result := map[string]any{
		"content": []map[string]any{{"type": "text", "text": text}},
	}
	if isError {
		result["isError"] = true
	}
	return map[string]any{"jsonrpc": "2.0", "id": id, "result": result}
}

// errorResult reports an RPC that failed before the phone produced a result.
func errorResult(id any, mutating bool, err error) map[string]any {
	var pe *phoneError
	if !errors.As(err, &pe) {
		pe = &phoneError{outcomeUnknown, "bridge_error", err.Error()}
	}
	m := map[string]any{"error_code": pe.Code, "error": pe.Msg}
	if mutating {
		m["outcome"] = pe.Outcome
	}
	addHint(m, pe.Code)
	return textResult(id, marshalResult(m), true)
}

func leaseBusyResult(id any, mutating bool, c *leaseConflict) map[string]any {
	m := map[string]any{
		"error_code":     "busy",
		"error":          formatConflictMessage(c),
		"busy_by":        c.OwnerName,
		"retry_after_ms": c.RetryAfterMs,
	}
	if mutating {
		m["outcome"] = outcomeNotSent
	}
	if c.InFlight {
		m["in_flight"] = true
	}
	addHint(m, "busy")
	return textResult(id, marshalResult(m), true)
}

func injectScreenLease(raw json.RawMessage, snap *leaseSnapshot) json.RawMessage {
	if snap == nil {
		return raw
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var m map[string]any
	if err := dec.Decode(&m); err != nil || m == nil {
		return raw
	}
	m["screen_lease"] = snap
	out, err := json.Marshal(m)
	if err != nil {
		return raw
	}
	return out
}

func (a *App) handleRPC(ctx context.Context, msg map[string]any) map[string]any {
	id := msg["id"]
	method, _ := msg["method"].(string)
	params, _ := msg["params"].(map[string]any)
	if params == nil {
		params = map[string]any{}
	}

	switch method {
	case "notifications/initialized", "notifications/cancelled":
		return nil
	case "ping":
		return map[string]any{"jsonrpc": "2.0", "id": id, "result": map[string]any{}}
	case "initialize":
		proto, _ := params["protocolVersion"].(string)
		if proto == "" {
			proto = "2025-03-26"
		}
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"result": map[string]any{
				"protocolVersion": proto,
				"capabilities":    map[string]any{"tools": map[string]any{"listChanged": false}},
				"serverInfo":      map[string]any{"name": "droidpod", "version": serverVersion},
				"instructions":    mcpInstructions,
			},
		}
	case "tools/list":
		tools := mcpTools
		if caller, ok := callerFromContext(ctx); ok && !scopeAllowsControl(caller.Scope) {
			tools = readOnlyTools()
		}
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"result":  map[string]any{"tools": tools},
		}
	case "tools/call":
		name, _ := params["name"].(string)
		args, _ := params["arguments"].(map[string]any)
		spec, ok := toolActions[name]
		if !ok {
			return map[string]any{
				"jsonrpc": "2.0",
				"id":      id,
				"error":   map[string]any{"code": -32601, "message": "Unknown tool: " + name},
			}
		}
		caller, hasCaller := callerFromContext(ctx)
		if hasCaller {
			log.Printf("[MCP] tools/call %s (client=%s)", name, caller.ClientID)
		} else {
			log.Printf("[MCP] tools/call %s", name)
		}
		// A token approved for reading only never reaches a tool that changes
		// something, whatever the client lists or calls.
		if hasCaller && spec.mutating && !scopeAllowsControl(caller.Scope) {
			log.Printf("[MCP] tools/call %s rejected: read-only scope (client=%s)", name, caller.ClientID)
			return errorResult(id, true, &phoneError{outcomeNotSent, "insufficient_scope",
				"this connection was approved for " + scopeRead + " only, so it cannot use " + name})
		}
		var leaseTTLMs int64
		if !hasCaller {
			caller = rpcCaller{}
		}
		if a.lease != nil && hasCaller && spec.screen != screenNone {
			release, ttl, conflict := a.lease.acquire(caller, name, spec.screen)
			if conflict != nil {
				log.Printf("[MCP] tools/call %s rejected: busy (client=%s, owner=%s)", name, caller.ClientID, conflict.OwnerID)
				return leaseBusyResult(id, spec.mutating, conflict)
			}
			leaseTTLMs = ttl.Milliseconds()
			defer release()
		}
		res, err := a.callPhoneRPCWithMeta(ctx, spec.action, args, caller, leaseTTLMs)
		if err != nil {
			return errorResult(id, spec.mutating, err)
		}
		if name == "phone_status" && a.lease != nil {
			if snap := a.lease.snapshot(caller.ClientID); snap != nil {
				res = injectScreenLease(res, snap)
			}
		}
		if name == "phone_screenshot" {
			var shot struct {
				MimeType     string `json:"mime_type"`
				Base64       string `json:"base64"`
				ScreenWidth  int    `json:"screen_width"`
				ScreenHeight int    `json:"screen_height"`
				ImageWidth   int    `json:"image_width"`
				ImageHeight  int    `json:"image_height"`
			}
			if err := json.Unmarshal(res, &shot); err == nil && shot.Base64 != "" {
				if shot.MimeType == "" {
					shot.MimeType = "image/jpeg"
				}
				meta := compactJSON(map[string]any{
					"screen_width":  shot.ScreenWidth,
					"screen_height": shot.ScreenHeight,
					"image_width":   shot.ImageWidth,
					"image_height":  shot.ImageHeight,
					"note":          "phone_click x/y are screen pixels; pass coord_space:\"screenshot\" to use image pixels.",
				})
				return map[string]any{
					"jsonrpc": "2.0",
					"id":      id,
					"result": map[string]any{
						"content": []map[string]any{
							{"type": "image", "data": shot.Base64, "mimeType": shot.MimeType},
							{"type": "text", "text": string(meta)},
						},
					},
				}
			}
		}
		text, isError := renderToolResult(res)
		return textResult(id, text, isError)
	default:
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"error":   map[string]any{"code": -32601, "message": "Method not found: " + method},
		}
	}
}
