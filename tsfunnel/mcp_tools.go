package main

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
		"description": "Phone state: screen_on, is_locked, ime_visible, screen_size, foreground_package, top windows, service health (accessibility_enabled and notification_listener_enabled report Android's persisted grants; accessibility_connected and notification_listener_connected report live service bindings; battery_optimization_ignored, post_notifications_granted, plus issues[] with code and user_action only when a permission or setup check needs user attention), sensitive_app_active (the foreground app is protected by Sensitive App Guard and cannot be read or touched), screen_lease (present while a client holds the screen lease, with owner, mine, in_flight and expires_in_ms), and last_actions (the 5 most recent inputs with their outcome). Read last_actions after an `unknown` outcome before retrying.",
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
