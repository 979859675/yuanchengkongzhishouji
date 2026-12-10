# DroidPod

**Turn an Android phone into a self-contained remote MCP server. No PC, no cloud relay, no root.**

[![CI](https://github.com/HyunSeob/droidpod/actions/workflows/ci.yml/badge.svg)](https://github.com/HyunSeob/droidpod/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/HyunSeob/droidpod?sort=semver)](https://github.com/HyunSeob/droidpod/releases)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
![Android 9+](https://img.shields.io/badge/Android-9%2B%20%C2%B7%20arm64-3DDC84)
![MCP](https://img.shields.io/badge/MCP-Streamable%20HTTP%20%2B%20OAuth%202.0-8A2BE2)

DroidPod is one APK. Install it, sign in to Tailscale once, and the phone itself answers at
`https://droidpod.<your-tailnet>.ts.net/mcp` as a public HTTPS [Model Context Protocol](https://modelcontextprotocol.io) server.
Claude, ChatGPT, Meta Muse or any other MCP client can then read the screen, tap, type, scroll, open apps and
answer notifications on that phone, with the screen off and nothing else running anywhere.

<p align="center">
  <img src="docs/screenshots/droidpod-live.png" width="300" alt="The DroidPod app: LIVE badge, MCP URL, pairing code, connected clients and the Sensitive App Guard switch">
  &nbsp;&nbsp;
  <img src="docs/screenshots/oauth-consent.png" width="300" alt="The consent page a client sees, asking for the 6-digit pairing code">
</p>

> **Status: early (v0.4.0).** It works end to end, but it has been verified on a single device
> (see [Tested on](#tested-on)). Expect rough edges on other phones.

## Why

Remote phone automation usually needs a computer in the loop: `adb` over USB, a relay server, a rooted
device or a Shizuku/Termux setup that dies on reboot. DroidPod puts every moving part inside the app:

- **Standalone.** An embedded Tailscale node (`tsnet`) opens a [Funnel](https://tailscale.com/kb/1223/funnel)
  and provisions its own Let's Encrypt certificate on the device. No port forwarding, no VPS, no PC.
- **Built for agents, not for humans with a mouse.** Screens come back as a compact text tree instead of
  screenshots, every input reports whether it was delivered, and ambiguous targets are refused rather than guessed.
- **Locked down by default.** OAuth 2.0 with a pairing code only you can see, a kill switch, one-tap revoke,
  and a guard that keeps agents out of banking, 2FA and password-manager apps.
- **Survives real life.** Comes back after reboots, app updates and process kills.

## Architecture

```
MCP client (Claude / ChatGPT / Meta Muse / ...)
  │  HTTPS · Streamable HTTP MCP · OAuth 2.0 (PKCE S256, dynamic client registration)
  ▼
Tailscale Funnel edge (:443)          relays the encrypted TCP stream; TLS ends on the phone
  │  WireGuard / DERP
  ▼
Android phone ── one APK (me.hyunseob.droidpod)
  ├─ libtsfunnel.so          Go: tsnet + Funnel + ACME, OAuth server, MCP server
  │     ├─ 127.0.0.1:18787   → RPC to the app (per-launch shared secret)
  │     └─ 127.0.0.1:18788   ← control from the app: clients, revoke, pause
  └─ BridgeService           foreground service, supervises libtsfunnel.so
        ├─ PhoneAccessibilityService   screen tree, click / type / scroll / wait, screenshot
        └─ NotificationBridgeService   live notifications, inline (RemoteInput) replies
```

## Quick start

You need an arm64 phone on Android 9 or newer and a free [Tailscale](https://tailscale.com) account.
A spare phone is strongly recommended; see [Security and privacy](#security-and-privacy).

### 1. Install the APK

Download `droidpod-<version>.apk` from [Releases](https://github.com/HyunSeob/droidpod/releases) (check it
against `SHA256SUMS.txt`), or [build it yourself](#build-from-source), and install it. Android will ask you
to allow installs from your browser or file manager.

### 2. Allow restricted settings (Android 13+)

Android blocks Accessibility and Notification access for apps installed outside the Play Store until you
lift the restriction by hand:

1. Open DroidPod and tap **Open App Info** in the Setup card (or long-press the app icon → **App info**).
2. Open the **⋮** menu in the top right and choose **Allow restricted settings**, then confirm with your PIN.

If the menu entry is missing, try to switch on DroidPod under Accessibility once, dismiss the
"Restricted setting" dialog, and look again. The entry only appears after Android has blocked you once.

### 3. Grant the permissions

The Setup card in the app is a checklist with a button for each step:

| Step | Why DroidPod needs it |
| --- | --- |
| **Notifications** | Shows the status notification that keeps the server alive |
| **Accessibility service** | Reads the screen and performs taps, typing and scrolling |
| **Notification access** | Reads notifications and sends inline replies |
| **Battery optimization** | Stops Android from freezing the server in the background |
| **Tailscale & Funnel** | Puts the phone online (next step) |

### 4. Sign in to Tailscale and enable Funnel (once per tailnet)

Tap **Open Tailscale Login** and add the phone to your tailnet. Then, in the
[Tailscale admin console](https://login.tailscale.com/admin):

1. **DNS → MagicDNS:** enable it.
2. **DNS → HTTPS Certificates:** enable them.
3. **Access controls:** allow Funnel for the phone by adding a node attribute to the policy file:

   ```json
   "nodeAttrs": [
     { "target": ["autogroup:member"], "attr": ["funnel"] }
   ]
   ```

While something is missing the app shows **FUNNEL SETUP** with a button that opens the right page.
When everything is in place the badge turns **LIVE** and the MCP URL appears. The first certificate can
take a minute.

### 5. Connect a client

Add the **MCP URL** from the app as a remote MCP server (often called a *custom connector*):

- **Claude** (claude.ai, desktop, mobile): Settings → Connectors → *Add custom connector*, paste the URL.
- **Claude Code:** `claude mcp add --transport http droidpod https://droidpod.<your-tailnet>.ts.net/mcp`
- **ChatGPT:** enable developer mode under Settings → Apps & Connectors, then create a connector with the URL.
- **Meta Muse and other clients:** anywhere that accepts a remote (Streamable HTTP) MCP server with OAuth.

Menu names move around between app versions; look for "connector" or "remote MCP server".

The client opens DroidPod's consent page in your browser. Type the **6-digit pairing code** shown in the
app and tap **Approve and connect**. That is the whole login: there is no account and no password.

To check that it works, ask the agent something like *"What is on my phone's screen right now?"*

## Security and privacy

DroidPod gives whoever holds a token the ability to operate your phone. Treat it accordingly.

**What protects the endpoint**

- **OAuth 2.0 only.** `/mcp` accepts nothing but access tokens issued through the authorization-code flow
  (PKCE S256 and dynamic client registration, as MCP clients use them). There is no static API key or
  admin token.
- **Pairing code.** Approving a client requires the 6-digit code displayed in the app, compared in constant
  time. After 5 wrong attempts pairing locks for 30 seconds, doubling on each further failure up to
  15 minutes. The limit is global, so spreading guesses across addresses does not help. Regenerating the
  code takes effect immediately and does not disconnect approved clients.
- **The code never reaches an agent.** It is redacted from every screen tree, DroidPod's own screen cannot be
  screenshotted, tapped or typed into through MCP, and on Android 13+ it is left out of the recents
  thumbnail. A connected agent therefore cannot read the code and hand it to someone else.
- **Revoke All.** One button (with confirmation) deletes every client registration, access token, refresh
  token and pending approval. Tokens stop working on the next request.
- **Pause.** A kill switch in the top card: while paused, `/mcp` answers `503 server_paused`, no new client
  can be approved, no token is issued or refreshed, and the app refuses local commands as a second layer.
  It stays paused across restarts and reboots until you tap **Resume**.
- **Loopback control plane.** The app and the embedded server talk over `127.0.0.1` with a random secret
  generated at every app start. None of it is reachable through the Funnel.

**What protects your data on the phone**

- **Sensitive App Guard (on by default).** Common banking, wallet, payment, crypto, 2FA and
  password-manager apps are off limits: an agent cannot launch them, read or screenshot their screens, tap
  or type in them, or see or answer their notifications. Calls fail with `blocked_app`. The package list is
  in [`SensitiveApps.java`](android-app/src/me/hyunseob/droidpod/SensitiveApps.java); it is a safety net,
  not a guarantee. **An app that is not on the list is not protected.** Pull requests that extend it are
  welcome.
- **Password masking.** Password fields are flagged `password` and their contents are never read back, not
  even their length. Agents can still type into them.
- **Narrow launch surface.** `phone_open_url` opens `http(s)` only unless a deep link is explicitly allowed,
  and never `intent:`, `file:` or `content:` URLs. A locked phone is never unlocked.

**What you should know before relying on it**

- **Use a dedicated spare phone.** Everything outside the guard list (messages, mail, photos, browser
  sessions, the Settings app) is fully visible and operable. Text on screen is also untrusted input to the
  agent: a web page or a chat message can try to steer it (prompt injection). The safest setup is a phone
  that only holds the accounts you are willing to hand to an agent.
- **The endpoint is public.** Funnel exposes the hostname to the internet, and the certificate puts
  `droidpod.<your-tailnet>.ts.net` in public Certificate Transparency logs. Authentication is what protects
  it, not obscurity. Without a token, `/health` reveals only `{"ok":true,"service":"droidpod"}`.
- **TLS ends on the phone.** Tailscale's Funnel servers relay the encrypted stream and do not hold the
  certificate key. No DroidPod server exists; nothing is sent to the author.
- **Tokens** live in the app's private storage. Access tokens expire after 30 days and are renewed with a
  refresh token until you revoke them.
- **Accessibility is powerful.** The service can see everything on screen. That is the feature, and the
  reason the guard, the pause switch and the spare-phone advice exist.

To report a vulnerability, please open a private security advisory on GitHub rather than a public issue.

## MCP tools

13 tools. Results are compact text: a one-line JSON verdict, then (for anything that shows the screen) one
line per node.

| Tool | What it does |
| --- | --- |
| `phone_status` | Screen / lock / keyboard state, `screen_size`, `foreground_package`, top windows, service health, `sensitive_app_active`, and `last_actions` (the 5 most recent inputs with their outcome) |
| `phone_get_tree` | The current screen as a compact tree (`format: "json"` for one object per node). `only_interactive`, `max_nodes` |
| `phone_screenshot` | Visual fallback for canvases, WebViews and images: a JPEG plus the real screen dimensions. Android 11+ |
| `phone_wait` | Wait up to 10 s for `text`, `text_gone` and/or `package`, then return the screen. Use instead of polling |
| `phone_click` | Click by `node_id`, `text`, `res_id`, or `x`/`y` (`coord_space: "screenshot"` for image pixels); `long_click`. Never delivered twice |
| `phone_type` | Set the text of the focused field or of `node_id` (any Unicode); `append`, `submit` (the field's IME action) |
| `phone_scroll` | Scroll by `direction`, keep going `until_text` is visible, or swipe between coordinates |
| `phone_global_action` | `back`, `home`, `recents`, `notifications`, `wake` |
| `phone_list_apps` | Installed launchable apps, optionally filtered by `query` |
| `phone_open_app` | Launch by package or display name; `launched` reports whether it reached the foreground |
| `phone_open_url` | Open an `http(s)` URL (app schemes need `allow_deep_link: true`; `intent:`, `file:`, `content:` are refused) |
| `phone_notifications` | Notifications captured in real time, screen on or off; replyable ones carry a `reply_key` |
| `phone_reply_notification` | Answer through a notification's inline reply without opening the app; `operation_id`, `allow_duplicate` |

### The outcome contract

Every tool that changes something on the phone returns one of three outcomes:

| `outcome` | Meaning | What the agent should do |
| --- | --- | --- |
| `sent` | Delivered exactly once | Continue; the settled screen is attached |
| `not_sent` | Rejected before anything reached the phone; comes with `error_code` and `hint` | Fix the cause, then retry safely |
| `unknown` | May have been delivered (cancelled gesture, slow app, lost connection) | Inspect the screen or `phone_status.last_actions` first. Never resend blindly |

Only one input runs at a time; a concurrent one gets `not_sent` / `busy` at once instead of queueing behind it.

### The screen tree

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

### Safety behaviors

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
  makes retries idempotent; `app_acknowledged` says whether the app updated its notification within 2 s.
- **Protections:** `blocked_app` (Sensitive App Guard), `protected_ui` (DroidPod's own screen) and, over
  HTTP, `503 server_paused` are refusals by design. Each `hint` says how to move on; none of them can be
  switched off through MCP.

## Build from source

Requirements: Go (the version in [`tsfunnel/go.mod`](tsfunnel/go.mod); older toolchains download it
automatically), JDK 17, and the Android SDK with `platforms;android-36` and `build-tools;36.0.0` (any
installed version from 34 up is picked automatically). No Gradle.

```bash
# 1. Test, then cross-compile the embedded server. CGO must stay off.
cd tsfunnel
go vet ./... && go test -race ./...
CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -ldflags="-s -w" -o libtsfunnel.so .

# 2. Build and sign the APK → android-app/build/droidpod.apk
cd ../android-app
./build.sh

# 3. Install (keeps the Tailscale login and all settings on updates)
adb install -r build/droidpod.apk
```

`build.sh` finds the SDK through `ANDROID_HOME` / `ANDROID_SDK_ROOT` (falling back to
`~/Library/Android/sdk` on macOS and `~/Android/Sdk` on Linux) and the JDK through `JAVA_HOME` (falling
back to Homebrew's `openjdk@17` on macOS and the `javac` on your `PATH` elsewhere).

**Signing.** Without further configuration the APK is signed with a debug key that `build.sh` creates in
`android-app/debug.keystore`. Android only installs an update over an app signed with the same key, so keep
that file. To sign with your own key:

```bash
KEYSTORE_PATH=/path/to/release.keystore KEYSTORE_PASS=... KEY_ALIAS=... KEY_PASS=... ./build.sh
```

**CI and releases.** [`ci.yml`](.github/workflows/ci.yml) vets, tests and builds the APK on every push and
pull request to `main`. [`release.yml`](.github/workflows/release.yml) runs on `v*` tags and publishes the
APK with `SHA256SUMS.txt`. With the repository secrets `ANDROID_KEYSTORE_B64` (the keystore, base64),
`ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD` it ships `droidpod-<tag>.apk`
signed with that key; without them it ships `droidpod-<tag>-debug.apk`, signed with a throwaway key that
cannot be updated in place.

## Tested on

| | |
| --- | --- |
| **Device** | POCO X3 Pro |
| **OS** | Android 17 (API 37), AOSP-based crDroid |
| **How** | Every tool and protection exercised over the public Funnel endpoint with a scripted OAuth 2.0 + MCP client |

That is the only configuration verified so far. Things to expect elsewhere:

- **Battery managers.** MIUI / HyperOS, One UI, ColorOS and others kill background apps far more
  aggressively than AOSP. Besides the in-app battery step you may need the vendor's own switches
  (autostart, "no restrictions", locking the app in recents). [dontkillmyapp.com](https://dontkillmyapp.com)
  lists them per manufacturer.
- **Waking the screen** from a background service works on the tested ROM; some devices refuse it, in
  which case tools answer `wake_failed`.
- **arm64 only.** There is no x86 or 32-bit build, so most emulators will not run it.
- **Older Android.** The minimum is Android 9; screenshots need Android 11, and reading a field's IME action
  needs Android 13. Versions below 17 are untested.

Reports from other devices, good or bad, are very welcome.

## Known limitations

- A field whose input type is `VISIBLE_PASSWORD` is masked too, which also hides a few non-secret fields
  that use it to disable autocorrect.
- `last_actions`, `operation_id` results and the 60 s duplicate guard live in memory and reset when the app
  process restarts.
- Client registration is open (as dynamic registration requires); registrations that never complete
  pairing are kept until the next **Revoke All**. Only clients that hold a token count as connected.
- Sensitive App Guard works by package name. It does not recognize a bank's website in a browser.

## License

[MIT](LICENSE) © 2026 HyunSeob

DroidPod embeds [Tailscale](https://github.com/tailscale/tailscale) (BSD-3-Clause) and is not affiliated
with Tailscale Inc., Anthropic, OpenAI or Meta.
