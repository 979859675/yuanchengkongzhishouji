package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"sort"
	"strings"
)

// errorHints tell the agent what to do next for each error_code.
var errorHints = map[string]string{
	"busy":                              "Another client or input is using the phone. Wait briefly (see retry_after_ms or phone_status), then retry.",
	"stale_node":                        "Use a node_id from the screen attached to this result.",
	"ambiguous_selector":                "Pick one of candidates[].node_id and call again with node_id.",
	"no_match":                          "Check the attached screen for the exact text, or scroll with until_text.",
	"reached_end":                       "Already at the end in this direction; scroll the other way or look elsewhere.",
	"obscured":                          "Another window covers that point. Dismiss it or wait, then retry.",
	"device_locked":                     "DroidPod cannot unlock the phone. Ask the user to unlock it.",
	"screen_off":                        "Call phone_global_action with action \"wake\" first.",
	"wake_failed":                       "Ask the user to turn the screen on.",
	"no_focused_field":                  "Pass one of candidates[].node_id as node_id, or click the field first.",
	"no_ime_action":                     "Click the app's send or search button instead of submit.",
	"node_disabled":                     "The control is disabled; something else on screen must be completed first.",
	"notification_changed":              "Call phone_notifications again and use the new reply_key.",
	"notification_gone":                 "Call phone_notifications again; open the app if the conversation has no notification.",
	"not_replyable":                     "Open the app to reply instead.",
	"duplicate_suspected":               "Pass allow_duplicate:true only if repeating the message is intended.",
	"in_flight":                         "Repeat the same call shortly to get the first call's result.",
	"ambiguous_app":                     "Call again with one of candidates[].package.",
	"app_not_found":                     "Use phone_list_apps to find the package.",
	"deep_link_not_allowed":             "Pass allow_deep_link:true if opening an app link is intended.",
	"accessibility_disabled":            "Ask the user to enable DroidPod under Settings > Accessibility.",
	"accessibility_service_unavailable": "Android still grants the accessibility permission, but the service is not connected. Wait briefly; if it persists, check battery/background restrictions before changing the permission.",
	"notification_listener_disabled":    "Ask the user to enable notification access for DroidPod.",
	"notification_listener_unavailable": "Android still grants notification access, but the listener is not connected. Wait briefly for Android to rebind it; do not toggle the permission unless Settings shows it is off.",
	"bridge_unreachable":                "Nothing was sent. The phone app is restarting; retry in a few seconds.",
	"insufficient_scope":                "Nothing was sent. This connection can only read. To control the phone, the user has to remove the DroidPod server from this client, add it again and approve it with the phone:control scope.",
	"bridge_unverified":                 "Nothing was sent. The phone app is restarting; retry in a few seconds. If it keeps failing, ask the user to open the DroidPod app.",
	"blocked_app":                       "This app is protected by Sensitive App Guard in the DroidPod settings on the phone, so its screen is neither read nor touched. Leave it with phone_global_action home or phone_open_app; only the user can change the setting.",
	"operation_id_conflict":             "Nothing was sent. This operation_id was already used for a different reply. Use a new operation_id for each new message, and repeat an id only to retry the very same call.",
	"blocked_notification":              "A notification from an app protected by Sensitive App Guard is showing (notification shade, lock screen or a banner), so no screenshot is taken. phone_get_tree still reads this screen with that notification left out. Close the shade or wait for the banner to go, then retry.",
	"protected_ui":                      "Leave this screen with phone_global_action home or phone_open_app. Its tree can still be read with phone_get_tree; the pairing code is never included.",
	"paused":                            "DroidPod is paused on the phone. Ask the user to tap Resume in the DroidPod app.",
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
