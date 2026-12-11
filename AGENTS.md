# DroidPod — Project Instructions

## Overview
- **Goal:** Android phone as a 100% standalone Remote MCP server (`me.hyunseob.droidpod`) with embedded Tailscale `tsnet` (Public Funnel or Tailnet-only) + OAuth 2.0 (PKCE S256/DCR) + Accessibility tree + Notification/RemoteInput bridge + outbound notification webhook.
- **No PC / No Cloud Relay / No Root / No Shizuku:** Everything runs inside one Android APK (`android-app/` + `tsfunnel/`).

## Key Android 17 / `tsnet` Implementation Notes (Already Verified on POCO X3 Pro, API 37)
1. **Android `netlink_route_socket` SELinux denial:** Always build `tsfunnel` with `CGO_ENABLED=0 GOOS=android GOARCH=arm64` and keep `netmon.RegisterInterfaceGetter(...)` in `tsfunnel/main.go`.
2. **Android ACME TLS certs (`ListenFunnel` / `ListenTLS`):** Tailscale's `ipn/localapi/cert.go` is disabled on `GOOS=android`. `tsfunnel/main.go` explicitly calls `localapi.Register("cert/", ...)` backed by `h.LocalBackend().GetCertPEMWithValidity(...)` so Let's Encrypt certs provision automatically on-device. Both network modes depend on it.
3. **DNS & CA Certs on Android:** `setupAndroidNetworkEnv()` sets pure-Go DNS (`1.1.1.1` / `8.8.8.8`) and `SSL_CERT_DIR` (`/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts`).
4. **Network mode (`TS_MODE`):** `KEY_NETWORK_MODE` in `SharedPreferences` is passed to `tsfunnel` as `TS_MODE=funnel` (default, `srv.ListenFunnel`) or `TS_MODE=tailnet` (`srv.ListenTLS`, after `disableFunnel` clears any stored Funnel permission). An unknown value is fatal rather than guessed. The UI reads the `READY Funnel listening` / `READY Tailnet-only listening` and `FUNNEL_ERROR=` / `TAILNET_ERROR=` log markers in `BridgeService.handleTsLine`; keep them in sync.
5. **APK Packaging:** Keep `android:extractNativeLibs="true"` in `AndroidManifest.xml`, bundle `lib/arm64-v8a/libtsfunnel.so` uncompressed (`zip -0`), and keep `android:canTakeScreenshot="true"` in `res/xml/accessibility_service_config.xml`.

## Security Invariants (keep these true)
1. **No static credentials:** `/mcp` and authenticated `/health` accept only OAuth tokens issued through the pairing-code flow. Never add an admin token or bypass; `Revoke All` must revoke 100% of remote access. PKCE is S256 only: `/oauth/authorize` rejects a missing challenge or any other method with 400, and `/oauth/token` always requires the verifier. Unpaired client registrations are capped (`maxUnlinkedClients`, oldest pruned); a client holding a token or a pending code is never pruned.
2. **Loopback only, and sealed:** the app ↔ `tsfunnel` links (`127.0.0.1:18787` RPC, `127.0.0.1:18788` control) must never be routed through the Funnel handler. Any app on the phone can connect to a loopback port, or take one while its owner is restarting, so both links go through the local link (`tsfunnel/locallink.go`, `LocalLink.java`; the two must change together): the per-launch `LOCAL_SECRET` is never sent, a request goes only to a listener that first proved it holds the secret, and requests and answers are sealed (AES-256-GCM) and bound to one run of the receiver, one request id and one timestamp. Never add a plain route or a header credential to either port.
3. **Pause is persistent:** `KEY_PAUSED` in `SharedPreferences` is the source of truth. It is passed to `tsfunnel` as `DROIDPOD_PAUSED=1` on every launch and enforced again in `BridgeService.dispatch`.
4. **Pairing code never reaches a client:** every string read from DroidPod's own windows goes through `PhoneAccessibilityService.ownSafe`, and screenshots / inputs on DroidPod's own screen are refused (`protected_ui`). `uiautomator` and this service both see views marked not important for accessibility, so that flag alone hides nothing. The webhook URL and signing secret get the same treatment (`BridgeService.redactOwnSecrets`, password-type fields) and are never logged.
5. **Sensitive App Guard:** all trees are built in `PhoneAccessibilityService.capture`, which blanks protected apps; new screen-reading or input paths must call `guardScreen`. Add packages in `SensitiveApps.java`.
6. **Webhooks only leave through one gate:** `BridgeService.dispatchNotificationWebhook` is the only path from a notification to `POST /control/webhook`, and it holds the rules: nothing while paused, nothing from a `SensitiveApps` package while the guard is on, nothing from DroidPod itself, nothing outside the package filter. `tsfunnel/webhook.go` refuses notification events while paused as a second layer, accepts only `http(s)`, and blocks loopback / unspecified targets both as written and at dial time (`dialContext` dials vetted IPs only, no redirects), so a webhook can never reach `127.0.0.1:18787` or `127.0.0.1:18788`. Logs carry the target host and status only: never the URL path, the secret or notification text.
7. **English only:** UI strings, tool descriptions, error messages and docs are English.

## Build Commands
- Tests: `cd tsfunnel && go vet ./... && go test -race ./...`, then `./android-app/test.sh` (app code that needs no Android SDK, on a plain JVM, plus the Go ↔ Java local link check; needs a JDK only).
- Go binary: `cd tsfunnel && CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -ldflags="-s -w" -o libtsfunnel.so .`
- APK: `./android-app/build.sh` (finds the SDK via `ANDROID_HOME` / `ANDROID_SDK_ROOT` and the JDK via `JAVA_HOME`, with macOS and Linux defaults; signs with `KEYSTORE_PATH` / `KEYSTORE_PASS` / `KEY_ALIAS` / `KEY_PASS`, or a local debug key).
- Versions live in three places that the release workflow checks against the tag: `versionName` / `versionCode` in `AndroidManifest.xml` and `serverVersion` in `tsfunnel/mcp.go`.
- Note: Do NOT commit `android-app/build/`, `android-app/debug.keystore`, or `tsfunnel/libtsfunnel.so`.

## Device Testing Notes
- `adb shell uiautomator dump` suspends other accessibility services while it runs. DroidPod's service drops out for a moment (the Setup card briefly shows it as off) and rebinds afterwards; wait a few seconds before calling MCP tools.
- Do not `am force-stop` the app on a test device: Android disables its accessibility service. Use `adb install -r` to update in place.
