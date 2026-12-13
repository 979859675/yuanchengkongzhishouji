# Product

<!-- impeccable:product-schema 1 -->

## Platform

android

## Users

Developers and power users turning a spare or personal Android phone into an always-on remote device for AI agents (Claude, ChatGPT, Claude Code, Meta Muse, or any Streamable HTTP MCP client).

Primary usage pattern: **set-and-forget headless appliance**. The user opens the app intensively once to survive sideloading, Android 13+ restricted settings, system permissions, Tailscale login/Funnel setup, and initial client pairing—then leaves the phone plugged in on a desk or in a drawer. Subsequent visits are infrequent and surgical: pairing a new client, checking why an agent cannot reach the phone, hitting Pause or Revoke All, or adjusting network mode / webhook settings.

## Product Purpose

Turn one stock Android phone into a 100% self-contained remote MCP server via a single APK—with no PC, no USB `adb`, no cloud relay, no root, and no Shizuku—so AI agents can read the screen tree, tap, type, scroll, open apps, read/reply to notifications, and receive outbound notification webhooks even with the screen off.

Success means:
1. A first-time sideloading user gets from APK install to `LIVE` and first paired MCP client without getting stuck on Android 13+ restricted settings or Tailscale Funnel admin steps.
2. When opened weeks later, the owner sees server health, endpoint URL, 6-digit pairing code, and emergency controls (`Pause` / `Revoke All`) within a glance.
3. The OAuth consent page in the browser feels unmistakably like the same trusted device and prevents accidental or unauthorized pairing.

## Positioning

Every moving part lives inside one Android APK (`me.hyunseob.droidpod`): an embedded Tailscale `tsnet` node with on-device ACME Let's Encrypt TLS, an OAuth 2.0 server (PKCE S256 or Device Flow + dynamic client registration + 6-digit pairing code), a 13-tool agent-first Accessibility/Notification MCP bridge, and an outbound signed notification webhook sender that survives reboots and updates.

## Operating Context

- **Surfaces in scope:**
  - Android launcher icon & adaptive icon (including Android 13+ monochrome themed icon).
  - `MainActivity.java` — on-device setup, live status/pairing, access & protection controls, network mode (`Public Funnel` vs `Tailnet Only`), hostname, and notification webhook configuration.
  - `tsfunnel/authorize.go` — browser OAuth consent page where the user enters the 6-digit pairing code to approve an MCP client.
  - GitHub `README.md` branding header/icon and refreshed screenshots (`docs/screenshots/`) for public MIT open-source launch.
- **Physical scene:** Frequently viewed on a spare Android phone sitting on a desk or charger in daylight or dim rooms, often held with one hand while reading the 6-digit pairing code into a laptop or another phone's browser.
- **Recovery reality:** Sideloaded APK on Android 9+ (minSdk 28, targetSdk 36, verified on POCO X3 Pro / Android 17 API 37). Must guide users cleanly through Android's "Allow restricted settings" hurdle and Tailscale admin console steps.

## Capabilities and Constraints

- **No Gradle build:** `android-app/build.sh` compiles directly with Android SDK `aapt2`, `javac` (Java 11), `d8`, `zipalign`, and `apksigner`. Zero AndroidX, Material Components library, or Kotlin dependencies. Standard Android framework views, XML resources (`res/drawable`, `res/mipmap`, `res/values`, `res/values-night`, vector drawables, adaptive icons) work natively through `aapt2`.
- **OAuth page size constraint:** `tsfunnel/authorize.go` assembles HTML directly with `strings.Builder` + `html.EscapeString` (no `html/template`, which adds ~7 MB to the Go Android binary) and serves self-contained inline CSS/SVG with no external network dependencies.
- **English-only:** All app UI strings, OAuth web copy, error messages, and docs are English.
- **Security invariants (non-negotiable):**
  - No static credentials; OAuth 2.0 with PKCE S256 or Device Flow; `Revoke All` revokes 100% of remote access.
  - Persistent `Pause` kill switch (`KEY_PAUSED` / `DROIDPOD_PAUSED=1`).
  - Pairing code never reaches remote clients (`IMPORTANT_FOR_ACCESSIBILITY_NO`, `PhoneAccessibilityService.ownSafe` redaction, `protected_ui` blocks remote screenshots/input on DroidPod screens, `setRecentsScreenshotEnabled(false)` on API 33+).
  - Webhook URL and signing secret use password-type masking and redaction, never logged.
  - Sensitive App Guard (`SensitiveApps.java`) on by default.
  - No personal tailnet domains, device serials, or non-English strings committed to repo files or screenshots.
- **Device testing constraint:** Update via `adb install -r` (never `am force-stop`, which disables the Accessibility service).

## Brand Commitments

- **Direction:** Intuition-first category standard (`Canon`, benchmarked against Tailscale, Cloudflare WARP, and Bitwarden). Prioritize 0.5-second glanceability, zero decorative metaphor, clean `Home` / `Settings` top navigation, and familiar Android utility controls.
- **Name & Tone:** `DroidPod` — concise, factual, English-only utility copy with zero hype.

## Evidence on Hand

- Released `v0.7.1` Android APK (version code 7) + Go `tsfunnel` server. GitHub Actions CI runs `go vet`, `go test -race`, the plain-JVM app tests (`android-app/test.sh`), and the Robolectric screen and service tests (`android-app/test-robolectric.sh`).
- Verified on one physical device only (`POCO X3 Pro`, Android 17 / API 37).
- Shipped: adaptive launcher icon (`@mipmap/ic_launcher`, `ic_launcher_round`, including the Android 13+ monochrome themed-icon layer `@drawable/ic_launcher_monochrome`); README branding and a GitHub Pages landing page with an install and connect flow (`docs/index.html`, `docs/install.html`); separated first-run Setup vs headless-appliance `Home` / `Settings` IA.
- Reference screenshots live in `docs/screenshots/`.
- No fabricated user counts, testimonials, or unverified device compatibility claims.

## Product Principles

1. **First-five-minutes clarity over daily-driver ornament:** Sideloading, restricted settings, permissions, and Tailscale setup are the real hurdle; make setup unmissable and step-by-step, then get out of the way once live.
2. **Appliance-grade legibility at arm's length:** Once live, health (`LIVE` / `PAUSED` / `SETUP NEEDED`), MCP URL, 6-digit pairing code, and kill switch must read immediately without scrolling or decoding jargon.
3. **One device, two surfaces, one trust contract:** The Android app and the browser OAuth consent page must unmistakably belong to the same system so users feel confident approving phone control.
4. **Honest native craft within zero-dependency constraints:** Respect Android interaction patterns (Back behavior, 48dp touch targets, edge-to-edge insets, sp scaling, system theme support) using pure Android SDK resources and views.
