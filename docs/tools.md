[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# MCP tools

13 tools. Results are compact text: a one-line JSON verdict, then (for anything that shows the screen) one
line per node.

| Tool | What it does |
| --- | --- |
| `phone_status` | Screen / lock / keyboard state, `screen_size`, `foreground_package`, top windows, persisted permission grants (`accessibility_enabled`, `notification_listener_enabled`) separately from live service connections (`accessibility_connected`, `notification_listener_connected`), battery state, `issues[]` when setup needs attention, `network_mode`, `sensitive_app_active`, and `last_actions` (the 5 most recent inputs with their outcome) |
| `phone_get_tree` | The current screen as a compact tree (`format: "json"` for one object per node). `only_interactive`, `max_nodes` |
| `phone_screenshot` | Visual fallback for canvases, WebViews and images: a JPEG plus the real screen dimensions. Android 11+ |
| `phone_wait` | Wait up to 10 s for `text`, `text_gone` (optional `exact: true`) and/or `package`, then return the screen. Use instead of polling |
| `phone_click` | Click by `node_id`, `text`, `res_id`, or `x`/`y` (`coord_space: "screenshot"` for image pixels); `long_click`. Never delivered twice |
| `phone_type` | Set the text of the focused field or of `node_id` (any Unicode); `append`, `submit` (the field's IME action) |
| `phone_scroll` | Scroll by `direction`, keep going `until_text` is visible (optional `exact: true`), or swipe between coordinates |
| `phone_global_action` | `back`, `home`, `recents`, `notifications`, `wake` |
| `phone_list_apps` | Installed launchable apps, optionally filtered by `query` |
| `phone_open_app` | Launch by package or display name; `launched` reports whether it reached the foreground |
| `phone_open_url` | Open an `http(s)` URL (app schemes need `allow_deep_link: true`; `intent:`, `file:`, `content:` are refused) |
| `phone_notifications` | Notifications captured in real time, screen on or off; replyable ones carry a `reply_key` |
| `phone_reply_notification` | Answer through a notification's inline reply without opening the app; `operation_id`, `allow_duplicate` |

## The outcome contract

Every tool that changes something on the phone returns one of three outcomes:

| `outcome` | Meaning | What the agent should do |
| --- | --- | --- |
| `sent` | Delivered exactly once | Continue; the settled screen is attached |
| `not_sent` | Rejected before anything reached the phone; comes with `error_code` and `hint` | Fix the cause, then retry safely |
| `unknown` | May have been delivered (cancelled gesture, slow app, lost connection) | Inspect the screen or `phone_status.last_actions` first. Never resend blindly |

Only one input runs at a time; a concurrent one gets `not_sent` / `busy` at once instead of queueing behind it.

## The screen tree

```
screen: package=com.android.settings screen_on=true is_locked=false ime_visible=false truncated=false nodes=12
windows: system com.android.systemui [0,0,1080,91] | app com.android.settings "Settings" [0,0,1080,2400] active
[7001] LinearLayout "Search settings" #search_action_bar click [41,112,1039,297]
[7002] ScrollView #main_content_scrollable_container scroll [0,318,1080,2318]
[7004] LinearLayout "Network & internet | Mobile, Wi-Fi, hotspot" click [0,568,1080,766]
```

- One line per node: `[node_id] Class "text" desc="…" hint="…" #res_id flags [left,top,right,bottom]`.
  Labels inside a clickable row are folded into the row (`a | b`).
- `phone_click`, `phone_type`, `phone_scroll`, `phone_open_app`, `phone_open_url` and `phone_global_action`
  wait for the screen to settle and return the new tree with `window_changed` / `app_changed`
  (`return_tree: false` skips both), so there is no need to call `phone_get_tree` after them.
- A `node_id` embeds the generation of the tree it came from and is valid only for the latest tree. An older
  id, a node that left the active window, or a recycled list row fails with `not_sent` / `stale_node` plus a
  fresh tree.
- Hint text is reported as `hint`, never as content.
- If an allowed input lands in a protected app (a tap on its launcher icon, a link), the input is still
  `sent`, but the screen comes back empty with `error=blocked_app`.

## Safety behaviors

- **Click:** several distinct targets for one `text` → `ambiguous_selector` with `candidates[]` instead of
  a guess. A coordinate tap under a heads-up notification, the status bar or another overlay → `obscured`.
  Locked phone → `device_locked`.
- **Type:** only the focused field or an explicit `node_id`; otherwise `no_focused_field` with candidates.
  Existing text is replaced and returned as `value_before`. `submit` runs only a real IME action; a
  multiline chat box answers `submit_sent: false`, `submit_reason: "no_ime_action"` rather than inserting a
  newline, so the agent clicks the app's send button instead.
- **Notification reply:** the `reply_key` is bound to the conversation and re-checked against the live
  notification before sending (`notification_changed` / `notification_gone`). The same message to the same
  conversation within 60 s is refused (`duplicate_suspected`) unless `allow_duplicate`; `operation_id`
  makes retries idempotent, belongs to the client that chose it and stands for one message (another
  message under the same id is refused with `operation_id_conflict`); `app_acknowledged` says whether the app updated its notification within 2 s.
- **Protections:** `blocked_app` and `blocked_notification` (Sensitive App Guard), `protected_ui` (DroidPod's own screen) and, over
  HTTP, `503 server_paused` are refusals by design. Each `hint` says how to move on; none of them can be
  switched off through MCP.
