[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Set up DroidPod

## Quick start

You need an arm64 phone on Android 9 or newer and a free [Tailscale](https://tailscale.com) account.
A spare phone is strongly recommended; see [Security and privacy](security.md).

### 1. Install the APK

> **Upgrading from v0.5.0?** Install v0.6.0 or later for security fixes.

Download `droidpod-<version>.apk` from [Releases](https://github.com/HyunSeob/droidpod/releases) (check it
against `SHA256SUMS.txt`), or [build it yourself](development.md#build-from-source), and install it. Android will ask you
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
app and tap **Approve and connect**. No separate DroidPod account or password is needed.

#### Connecting without a localhost callback (v0.7.0+)

If Dots, Pickle or another agent shows a blocked localhost page, ask it to call `phone_status` first.
If that works, keep the connection. Otherwise, an agent that can make authenticated HTTP requests
and retain credentials can follow the [Device Flow instructions](agent-setup.md#device-flow-for-direct-http-clients-rfc-8628).
A built-in connector must implement this grant to use it.

Open the verification link on the same HTTPS host as the phone’s MCP URL. Match the request code
(e.g. `ABCD-EFGH-JKLM`) against the one your agent shows. Review the permissions and enter the
**six-digit phone code** only on that page. Decline unexpected requests. Return to the agent after
approval. It checks for a token every five seconds and has ten minutes to finish. No local callback
is needed. Device Flow defaults to read-only. To allow taps or replies, explicitly request
`phone:control` when pairing and review the new permissions.

### 6. Verify the connection

After pairing, tap **Copy first prompt** and paste it into the paired agent. It asks the agent
to call `phone_status` and suggest three tasks. The agent can wake the display on supported
devices, but you must unlock a locked phone yourself. With control access, unlock the phone and ask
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
