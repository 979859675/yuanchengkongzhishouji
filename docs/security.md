[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Security and privacy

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
  With no explicit scope, the authorization-code flow grants both scopes. Device Flow defaults to read-only.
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
  see [Network mode](setup.md#network-mode-public-funnel-or-tailnet-only).

**What protects your data on the phone**

- **Sensitive App Guard (on by default).** Common banking, wallet, payment, crypto, 2FA and
  password-manager apps are off limits: an agent cannot launch them, read or screenshot their screens, tap
  or type in them, or see or answer their notifications. Calls fail with `blocked_app`. The package list is
  in [`SensitiveApps.java`](../android-app/src/me/hyunseob/droidpod/SensitiveApps.java); it is a safety net,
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
  off until you enter a URL. See [Notification webhook](webhook.md) for exactly what is sent.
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
