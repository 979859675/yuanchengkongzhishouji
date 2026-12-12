<p align="center">
  <img src="docs/assets/droidpod-icon.png" width="96" alt="DroidPod app icon">
</p>

<h1 align="center">DroidPod</h1>

<p align="center"><strong>Give your cloud agent a real Android phone. One APK. No PC, VPS or root.</strong></p>

<p align="center">
  <a href="https://github.com/HyunSeob/droidpod/actions/workflows/ci.yml"><img src="https://github.com/HyunSeob/droidpod/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <a href="https://github.com/HyunSeob/droidpod/releases"><img src="https://img.shields.io/github/v/release/HyunSeob/droidpod?sort=semver" alt="Release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="License: MIT"></a>
  <img src="https://img.shields.io/badge/Android-9%2B%20%C2%B7%20arm64-3DDC84" alt="Android 9+ arm64">
  <img src="https://img.shields.io/badge/MCP-Streamable%20HTTP%20%2B%20OAuth%202.0-8A2BE2" alt="MCP Streamable HTTP + OAuth 2.0">
</p>

Connect a spare phone to a cloud agent like Muse or Grok Bot using a remote MCP connector.
The agent can open native apps, read the screen and reply to notifications. It can wake the
display on supported devices, but you must unlock a locked phone yourself.

<p align="center">
  <a href="https://hyunseob.github.io/droidpod/install.html"><img src="docs/assets/install-qr.png" width="164" alt="Scan on Android to install DroidPod"></a><br>
  <strong>Scan on Android</strong> · <a href="https://hyunseob.github.io/droidpod/install.html">Install & connect</a> · <a href="https://github.com/HyunSeob/droidpod/releases/latest">GitHub Releases</a>
</p>

**Want your agent to guide you?** Paste this into a chat that can read [the setup skill](SKILL.md).

```text
Read https://github.com/HyunSeob/droidpod/blob/main/SKILL.md and help me connect my Android phone one step at a time. I’ll enter the pairing code only on the consent page.
```

The phone hosts its own HTTPS MCP server. Public Funnel (default) lets cloud agents reach it
through Tailscale. OAuth protects access. Use [Tailnet Only](#network-mode-public-funnel-or-tailnet-only)
for clients inside your tailnet. The phone can also [forward notifications to a webhook](#notification-webhook).

<p align="center">
  <img src="docs/screenshots/droidpod-live.png" width="240" alt="DroidPod Home: Live status banner, Pause control, 6-digit pairing code, MCP URL, connected clients and Sensitive App Guard">
  &nbsp;&nbsp;
  <img src="docs/screenshots/droidpod-settings.png" width="240" alt="DroidPod Settings: Public Funnel vs Tailnet Only switch, Tailscale hostname, and Notification webhook configuration">
  &nbsp;&nbsp;
  <img src="docs/screenshots/oauth-consent.png" width="240" alt="Browser OAuth consent page asking for the 6-digit pairing code">
</p>

> **Early release (v0.7.0).** Device testing is limited to [one phone](#tested-on).
> Expect rough edges on other devices.

## Why

Remote phone automation usually needs a computer in the loop: `adb` over USB, a relay server, a rooted
device or a Shizuku/Termux setup that dies on reboot. DroidPod puts every moving part inside the app:

- **Standalone.** An embedded Tailscale node (`tsnet`) opens a [Funnel](https://tailscale.com/kb/1223/funnel)
  and provisions its own Let's Encrypt certificate on the device. No port forwarding, no VPS, no PC.
- **Built for agents, not for humans with a mouse.** Screens come back as a compact text tree instead of
  screenshots, every input reports whether it was delivered, and ambiguous targets are refused rather than guessed.
- **Locked down by default.** OAuth 2.0 (PKCE S256 or Device Flow) with a pairing code only you can see, a kill switch,
  one-tap revoke, and a guard that keeps agents out of banking, 2FA and password-manager apps.
- **Public or private, your choice.** One switch moves the endpoint between the public internet (Funnel) and
  your own tailnet.
- **Survives real life.** Comes back after reboots, app updates and process kills.

## Architecture

```
MCP client (Claude / ChatGPT / Meta Muse / ...)
  │  HTTPS · Streamable HTTP MCP · OAuth 2.0 (PKCE S256 or Device Flow, dynamic client registration)
  ▼
Tailscale Funnel edge (:443)          relays the encrypted TCP stream; TLS ends on the phone
  │  WireGuard / DERP                 (Tailnet Only mode skips the edge: tailnet devices connect directly)
  ▼
Android phone ── one APK (me.hyunseob.droidpod)
  ├─ libtsfunnel.so          Go: tsnet + Funnel + ACME, OAuth server, MCP server, webhook sender
  │     ├─ 127.0.0.1:18787   → RPC to the app
  │     └─ 127.0.0.1:18788   ← control from the app: clients, revoke, pause, webhook deliveries
  │        (both sealed with a per-launch secret that never travels: other apps on the phone
  │         can neither call them nor pose as either end)
  └─ BridgeService           foreground service, supervises libtsfunnel.so
        ├─ PhoneAccessibilityService   screen tree, click / type / scroll / wait, screenshot
        └─ NotificationBridgeService   live notifications, inline (RemoteInput) replies, webhook push
```

## Quick start

You need an arm64 phone on Android 9 or newer and a free [Tailscale](https://tailscale.com) account.
A spare phone is strongly recommended; see [Security and privacy](#security-and-privacy).

### 1. Install the APK

> **Upgrading from v0.5.0?** Install v0.6.0 or later for security fixes.

Download `droidpod-<version>.apk` from [Releases](https://github.com/HyunSeob/droidpod/releases) (check it
against `SHA256SUMS.txt`), or [build it yourself](#build-from-source), and install it. Android will ask you
to allow installs from your browser or file manager.

### 2. Allow restricted settings (Android 13+)

Android blocks Accessibility and Notification access for apps installed outside the Play Store until you
lift the restriction by hand:

1. Open DroidPod and tap **Open App Info** in the setup prompt (or long-press the app icon → **App info**).
2. Open the **⋮** menu in the top right and choose **Allow restricted settings**, then confirm with your PIN.

If the menu entry is missing, try to switch on DroidPod under Accessibility once, dismiss the
"Restricted setting" dialog, and look again. The entry only appears after Android has blocked you once.

### 3. Grant the permissions

The first-run setup flow walks through five checks one step at a time and moves to **Home** automatically once all five are ready (re-accessible anytime under **Settings → System checks**):

| Step | Why DroidPod needs it |
| --- | --- |
| **Notifications** | Shows the status notification that keeps the server alive |
| **Accessibility service** | Reads the screen and performs taps, typing and scrolling |
| **Notification access** | Reads notifications and sends inline replies |
| **Battery optimization** | Stops Android from freezing the server in the background |
| **Tailscale & Funnel** | Puts the phone online (next step). Reads **Tailscale (Tailnet only)** in that mode |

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

Step 3 is only needed for the default **Public Funnel** mode. If the clients you use all run on devices of
your own tailnet, switch to **Tailnet Only** instead and skip it; see
[Network mode](#network-mode-public-funnel-or-tailnet-only).

### 5. Connect a client

On your computer, open [Connect your agent](https://hyunseob.github.io/droidpod/install.html#connect).
Once Live, read **Device** and **Tailnet** under **MCP URL** on your phone. Match both names on
the page, including suffixes like `-1`. The browser builds the URL locally. Check it against the
phone, then choose **Copy setup prompt** for chat or **Copy URL** for connector settings.
If your agent is on the same phone, you can copy the prompt directly from DroidPod.
Keep the pairing code out of chat. If the client cannot register servers in chat or the button
is unavailable, add the **MCP URL** from the app as a remote MCP server (often called a *custom connector*):

- **Claude** (claude.ai, desktop, mobile): Settings → Connectors → *Add custom connector*, paste the URL.
- **Claude Code:** `claude mcp add --transport http droidpod https://droidpod.<your-tailnet>.ts.net/mcp`
- **ChatGPT:** enable developer mode under Settings → Apps & Connectors, then create a connector with the URL.
- **Meta Muse and other clients:** anywhere that accepts a remote (Streamable HTTP) MCP server with OAuth.

Menu names move around between app versions; look for "connector" or "remote MCP server".

The client opens DroidPod's consent page in your browser. Type the **6-digit pairing code** shown in the
app and tap **Approve and connect**. That is the whole login: there is no account and no password.

#### Connecting without a localhost callback (v0.7.0+)

If Dots, Pickle or another agent shows a blocked localhost page, ask it to call `phone_status` first.
If that works, keep the connection. Otherwise, an agent that can make authenticated HTTP requests
and retain credentials can follow the [Device Flow instructions](SKILL.md#device-flow-for-direct-http-clients-rfc-8628).
A built-in connector must implement this grant to use it.

Open the verification link on the same HTTPS host as the phone’s MCP URL. Match the request code
(e.g. `ABCD-EFGH-JKLM`) against the one your agent shows. Review the permissions and enter the
**six-digit phone code** only on that page. Decline unexpected requests. Return to the agent after
approval. It checks for a token every five seconds and has ten minutes to finish. No local callback
is needed. Device Flow defaults to read-only. To allow taps or replies, explicitly request
`phone:control` when pairing and review the new permissions.

### 6. Verify the connection

After pairing, tap **Copy first prompt** and paste it into the paired agent. It asks the agent
to call `phone_status` and suggest three tasks. With control access, unlock the phone and ask
*"Open Calculator on my phone, calculate 123 × 456 and read back the result."* Expect **56,088**.

## Network mode: Public Funnel or Tailnet Only

The **Settings → Network** card in the app has a two-way switch. Both modes serve the same MCP URL with the same
Let's Encrypt certificate, provisioned on the phone; they differ in who can open a connection to it.

| | **Public Funnel** (default) | **Tailnet Only** |
| --- | --- | --- |
| Reachable from | The whole internet, through Tailscale Funnel | Only devices signed in to your tailnet |
| Pick it for | Cloud-hosted clients: Claude, ChatGPT and Meta Muse connectors call the phone from their own servers | Clients that run on your own machines: Claude Code, Cursor, scripts, a home server |
| Tailscale setup | MagicDNS, HTTPS certificates and the `funnel` node attribute | MagicDNS and HTTPS certificates. No Funnel policy needed |
| Exposure | Hostname is public; OAuth and the pairing code are what protect it | No public listener at all. OAuth and the pairing code still apply inside the tailnet |

Switching saves the choice and restarts the embedded server, which takes a few seconds; connected clients
keep their tokens. In Tailnet Only mode DroidPod opens no Funnel listener and clears any Funnel setting left
on its node, so the public side is closed, not merely unused. A cloud connector cannot reach a phone in
Tailnet Only mode: it is not a device of your tailnet.

The hostname still appears in public Certificate Transparency logs in both modes, because the certificate
is a public one.

## Notification webhook

DroidPod can push each new notification to an HTTP endpoint of yours the moment it arrives, so an agent or
automation does not have to poll `phone_notifications`. Set it up under **Settings → Notification webhook**:

- **Webhook URL.** `https://…` or `http://…`. Leave it empty to turn the webhook off.
- **Signing secret** (optional). When set, every delivery is signed with it.
- **Apps** (optional). A comma-separated list of package names, such as `com.whatsapp, com.kakao.talk`;
  an entry ending in `.*` covers everything below it. Blank means every app that Sensitive App Guard allows.
- **Save** stores the three fields. **Send Test** saves them too, sends a `test` event and shows the
  receiver's answer in the status line (`Last test: 200 OK`, or the error).

**Public and tailnet URLs both work.** Deliveries are sent by DroidPod's embedded server, which is itself a
node of your tailnet. A URL that points at another device of your tailnet
(`http://my-server.<your-tailnet>.ts.net:8080/hook`, a bare MagicDNS name, or a `100.64.0.0/10` /
`fd7a:115c:a1e0::/48` address) travels through the tailnet, without the Tailscale app being installed on
the phone. Any other URL is sent over the open internet.

### What a delivery looks like

```http
POST /hook HTTP/1.1
Content-Type: application/json
User-Agent: DroidPod/0.7.0
X-DroidPod-Event: notification
X-DroidPod-Signature: sha256=3f6c…  (only when a signing secret is set)

{"event":"notification","id":"0|com.example.chat|7|null|10123","package":"com.example.chat","app":"Example Chat","title":"Ada","text":"Lunch at noon?","timestamp":1800000123,"replyable":true,"reply_key":"0|com.example.chat|7|null|10123~1a2b3c4d"}
```

| Field | Meaning |
| --- | --- |
| `event` | `notification`, or `test` for the **Send Test** button |
| `id` | Android's key for the notification. An update of the same notification keeps its `id` |
| `package`, `app` | Package name and display name of the app that posted it |
| `title`, `text` | The notification's title and (expanded) text; `text` is cut off after 4,000 characters |
| `room` | Conversation or group title. Present only when the notification has one |
| `timestamp` | When it was posted, in Unix seconds |
| `replyable` | Whether it offers an inline reply |
| `reply_key` | Present when `replyable`. Pass it to `phone_reply_notification` to answer through MCP |

A test event is `{"event":"test","service":"droidpod","timestamp":1800000000}`.

### Verifying the signature

`X-DroidPod-Signature` is `sha256=` followed by the hex HMAC-SHA256 of the **raw request body**, keyed with
the signing secret. Compute it over the bytes you received, before parsing them, and compare in constant time:

```python
import hashlib, hmac

def is_from_droidpod(secret: str, raw_body: bytes, signature_header: str) -> bool:
    expected = "sha256=" + hmac.new(secret.encode(), raw_body, hashlib.sha256).hexdigest()
    return hmac.compare_digest(expected, signature_header or "")
```

Use a signing secret whenever the URL is reachable by anyone but you, and prefer `https://` for anything
outside your tailnet: the body is the content of your notifications.

### What is and is not sent

- **Nothing while paused.** The **Pause** switch stops notification webhooks along with everything else.
  Notifications that arrive during a pause are not sent later. (**Send Test** still works: it carries no
  phone content and only you can press it.)
- **Nothing from protected apps.** With Sensitive App Guard on, notifications from the guarded banking,
  wallet, 2FA and password-manager apps never leave the phone.
- **Nothing from DroidPod itself**, and nothing outside the **Apps** list when one is set.
- **No repeats.** A notification that is re-posted with the same content is sent once, and progress
  notifications (downloads, uploads) are skipped.
- **Never to the phone itself.** Only `http` and `https` URLs are accepted, and loopback and unspecified
  addresses (`localhost`, `127.0.0.0/8`, `::1`, `0.0.0.0`, `::`) are refused, both as written and after DNS
  resolution, so a webhook cannot be aimed at DroidPod's own internal ports. Redirects are not followed.
- **Best effort.** Each delivery gets 8 seconds and one attempt; anything but a `2xx` answer counts as
  failed and is shown in the status line. At most 64 deliveries wait in line, and a burst beyond that is
  dropped rather than delayed.

The webhook URL and the signing secret are settings of the phone's owner: a connected MCP client can neither
read nor change them, since DroidPod's own screen is off limits to remote input and both fields are masked
in its screen tree. Neither is written to the device log.

## Security and privacy

DroidPod gives whoever holds a token the ability to operate your phone. Treat it accordingly.

**What protects the endpoint**

- **OAuth 2.0 only.** `/mcp` accepts nothing but access tokens issued through the authorization-code flow or [Device Flow](https://www.rfc-editor.org/rfc/rfc8628.html)
  with dynamic client registration, as MCP clients use it. There is no static API key or admin token.
- **PKCE S256 is mandatory for authorization codes.** An authorization request must carry a `code_challenge` with
  `code_challenge_method=S256`; a missing challenge, a missing method, `plain` or anything else is answered
  with `400` before the pairing form is even shown. The token endpoint then requires the matching
  `code_verifier`. A client that intercepts an authorization code cannot redeem it. The server metadata
  advertises `S256` only.
- **Pairing code.** Approving a client requires the 6-digit code displayed in the app, compared in constant
  time. After 5 wrong attempts pairing locks for 30 seconds, doubling on each further failure up to
  15 minutes. The limit is global, so spreading guesses across addresses does not help, and it is stored, so
  a restart does not reset it. Because it is global, wrong codes from anyone lock pairing for you too:
  the app shows the lockout under the code, and **Unlock** lifts it and clears the count. Someone who keeps
  sending wrong codes can lock it again, so unlock right before you enter the code. Regenerating the code
  takes effect immediately and does not disconnect approved clients.
- **Bounded requests.** Everything on the public listener is limited before a token is needed: request
  bodies (64 KB for OAuth, 1 MB for an MCP request), 30 seconds for a body to arrive, 10 seconds for the
  headers, 256 open connections, and idle connections are closed after 2 minutes. The MCP event stream and
  running tool calls have no time limit.
- **Scopes are enforced.** A client asks for `phone:read`, `phone:control` or both, and the consent page says
  in words what it will be able to do. A token approved for `phone:read` alone can read the screen, apps and
  notifications; the tools that tap, type, scroll, open apps or links, or reply are left out of its tool list
  and answer `insufficient_scope` without anything being sent to the phone. `phone:control` includes reading.
  A client that asks for no scope, as most MCP clients do, gets both.
- **The code never reaches an agent.** It is redacted from every screen tree, DroidPod's own screen cannot be
  screenshotted, tapped or typed into through MCP, and on Android 13+ it is left out of the recents
  thumbnail. A connected agent therefore cannot read the code and hand it to someone else.
- **Revoke All.** One button (with confirmation) deletes every client registration, access token, refresh
  token and pending approval. Tokens stop working on the next request.
- **Pause.** A kill switch in the top card: while paused, `/mcp` answers `503 server_paused`, no new client
  can be approved, no token is issued or refreshed, and the app refuses local commands as a second layer.
  It stays paused across restarts and reboots until you tap **Resume**.
- **Loopback control plane.** The app and the embedded server talk over `127.0.0.1` with a random secret
  generated at every app start. None of it is reachable through the Funnel or the tailnet, and the webhook
  sender refuses to connect to loopback addresses.
- **Tailnet Only mode.** If no cloud client needs the phone, take it off the public internet altogether:
  see [Network mode](#network-mode-public-funnel-or-tailnet-only).

**What protects your data on the phone**

- **Sensitive App Guard (on by default).** Common banking, wallet, payment, crypto, 2FA and
  password-manager apps are off limits: an agent cannot launch them, read or screenshot their screens, tap
  or type in them, or see or answer their notifications. Calls fail with `blocked_app`. The package list is
  in [`SensitiveApps.java`](android-app/src/me/hyunseob/droidpod/SensitiveApps.java); it is a safety net,
  not a guarantee. **An app that is not on the list is not protected.** Pull requests that extend it are
  welcome. A protected app also shows up outside its own windows, and the guard follows it there as far
  as it can tell: text of its notifications is left out of the tree of the notification shade, the lock
  screen and heads-up banners (`hidden_protected` counts the rows), and a screenshot is refused while such
  a notification is visible (`blocked_notification`) or while a large preview named after the app is on
  screen, such as its card on the recents screen (`blocked_app`). Notifications are recognized by their
  text, which needs notification access, so a notification with a fully custom layout can slip through.
- **No backups.** DroidPod's data (the Tailscale node key, the paired clients' token hashes, the pairing
  code, the webhook secret) is kept out of cloud backups and device-to-device transfers. On a new or
  restored phone DroidPod starts empty: set it up and pair your clients again.
- **Password masking.** Password fields are flagged `password` and their contents are never read back, not
  even their length. Agents can still type into them.
- **Narrow launch surface.** `phone_open_url` opens `http(s)` only unless a deep link is explicitly allowed,
  and never `intent:`, `file:` or `content:` URLs. A locked phone is never unlocked.

**What you should know before relying on it**

- **Use a dedicated spare phone.** Everything outside the guard list (messages, mail, photos, browser
  sessions, the Settings app) is fully visible and operable. Text on screen is also untrusted input to the
  agent: a web page or a chat message can try to steer it (prompt injection). The safest setup is a phone
  that only holds the accounts you are willing to hand to an agent.
- **The endpoint is public in the default mode.** Funnel exposes the hostname to the internet, and the
  certificate puts `droidpod.<your-tailnet>.ts.net` in public Certificate Transparency logs. Authentication
  is what protects it, not obscurity. Without a token, `/health` reveals only
  `{"ok":true,"service":"droidpod"}`. Tailnet Only mode removes the public listener.
- **TLS ends on the phone.** Tailscale's Funnel servers relay the encrypted stream and do not hold the
  certificate key. No DroidPod server exists; nothing is sent to the author.
- **A webhook sends notification content off the phone,** to the URL you configured and nowhere else. It is
  off until you enter a URL. See [Notification webhook](#notification-webhook) for exactly what is sent.
- **Tokens** live in the app's private storage, as SHA-256 hashes: the state file holds nothing that can be
  presented to the server, for tokens and client secrets alike. The file is written atomically and synced,
  and a file that cannot be read is kept under another name instead of being overwritten. Access tokens expire after 30 days and are renewed with a
  refresh token. Every refresh hands out a new refresh token and retires the one that was used (it keeps
  working for 60 seconds, in case the answer was lost). A refresh token that is not used for 90 days expires,
  so a client that has been away that long has to be paired again. Expired tokens are deleted. A client
  registered with a `client_secret` has to send it to the token endpoint.
- **Accessibility is powerful.** The service can see everything on screen. That is the feature, and the
  reason the guard, the pause switch and the spare-phone advice exist.

To report a vulnerability, please open a private security advisory on GitHub rather than a public issue.

## MCP tools

13 tools. Results are compact text: a one-line JSON verdict, then (for anything that shows the screen) one
line per node.

| Tool | What it does |
| --- | --- |
| `phone_status` | Screen / lock / keyboard state, `screen_size`, `foreground_package`, top windows, service health (`battery_optimization_ignored`, `post_notifications_granted`, `issues[]` when setup needs attention), `network_mode`, `sensitive_app_active`, and `last_actions` (the 5 most recent inputs with their outcome) |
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
  makes retries idempotent, belongs to the client that chose it and stands for one message (another
  message under the same id is refused with `operation_id_conflict`); `app_acknowledged` says whether the app updated its notification within 2 s.
- **Protections:** `blocked_app` and `blocked_notification` (Sensitive App Guard), `protected_ui` (DroidPod's own screen) and, over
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
| **How** | Every tool and protection exercised over the public Funnel endpoint with a scripted OAuth 2.0 + MCP client; both network modes switched back and forth; webhook deliveries received and signature-checked on another tailnet device |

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
- Client registration is open (as dynamic registration requires). At most 50 registrations that never
  completed pairing are kept; beyond that the oldest are dropped, so a client that registered long ago
  without pairing may have to register again. Paired clients are never dropped, and only they count as
  connected.
- Webhook deliveries are not retried, and the last-delivery status line is not kept across app restarts.
- Sensitive App Guard works by package name. It does not recognize a bank's website in a browser.

## License

[MIT](LICENSE) © 2026 HyunSeob

DroidPod embeds [Tailscale](https://github.com/tailscale/tailscale) (BSD-3-Clause) and is not affiliated
with Tailscale Inc., Anthropic, OpenAI or Meta.
