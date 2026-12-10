# DroidPod — Project Instructions

## Overview
- **Goal:** Android phone as a 100% standalone Remote MCP server (`me.hyunseob.droidpod`) with embedded Tailscale `tsnet` Funnel + OAuth 2.0 (PKCE/DCR) + Accessibility tree + Notification/RemoteInput bridge.
- **No PC / No Cloud Relay / No Root / No Shizuku:** Everything runs inside one Android APK (`android-app/` + `tsfunnel/`).

## Key Android 17 / `tsnet` Implementation Notes (Already Verified on POCO X3 Pro, API 37)
1. **Android `netlink_route_socket` SELinux denial:** Always build `tsfunnel` with `CGO_ENABLED=0 GOOS=android GOARCH=arm64` and keep `netmon.RegisterInterfaceGetter(...)` in `tsfunnel/main.go`.
2. **Android ACME TLS certs (`ListenFunnel`):** Tailscale's `ipn/localapi/cert.go` is disabled on `GOOS=android`. `tsfunnel/main.go` explicitly calls `localapi.Register("cert/", ...)` backed by `h.LocalBackend().GetCertPEMWithValidity(...)` so Let's Encrypt certs provision automatically on-device.
3. **DNS & CA Certs on Android:** `setupAndroidNetworkEnv()` sets pure-Go DNS (`1.1.1.1` / `8.8.8.8`) and `SSL_CERT_DIR` (`/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts`).
4. **APK Packaging:** Keep `android:extractNativeLibs="true"` in `AndroidManifest.xml`, bundle `lib/arm64-v8a/libtsfunnel.so` uncompressed (`zip -0`), and keep `android:canTakeScreenshot="true"` in `res/xml/accessibility_service_config.xml`.

## Security Invariants (keep these true)
1. **No static credentials:** `/mcp` and authenticated `/health` accept only OAuth tokens issued through the pairing-code flow. Never add an admin token or bypass; `Revoke All` must revoke 100% of remote access.
2. **Loopback only:** the app ↔ `tsfunnel` links (`127.0.0.1:18787` RPC, `127.0.0.1:18788` control) require `X-Local-Secret` and must never be routed through the Funnel handler.
3. **Pause is persistent:** `KEY_PAUSED` in `SharedPreferences` is the source of truth. It is passed to `tsfunnel` as `DROIDPOD_PAUSED=1` on every launch and enforced again in `BridgeService.dispatch`.
4. **Pairing code never reaches a client:** every string read from DroidPod's own windows goes through `PhoneAccessibilityService.ownSafe`, and screenshots / inputs on DroidPod's own screen are refused (`protected_ui`). `uiautomator` and this service both see views marked not important for accessibility, so that flag alone hides nothing.
5. **Sensitive App Guard:** all trees are built in `PhoneAccessibilityService.capture`, which blanks protected apps; new screen-reading or input paths must call `guardScreen`. Add packages in `SensitiveApps.java`.
6. **English only:** UI strings, tool descriptions, error messages and docs are English.

## Build Commands
- Tests: `cd tsfunnel && go vet ./... && go test -race ./...`
- Go binary: `cd tsfunnel && CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -ldflags="-s -w" -o libtsfunnel.so .`
- APK: `./android-app/build.sh` (finds the SDK via `ANDROID_HOME` / `ANDROID_SDK_ROOT` and the JDK via `JAVA_HOME`, with macOS and Linux defaults; signs with `KEYSTORE_PATH` / `KEYSTORE_PASS` / `KEY_ALIAS` / `KEY_PASS`, or a local debug key).
- Versions live in three places that the release workflow checks against the tag: `versionName` / `versionCode` in `AndroidManifest.xml` and `serverVersion` in `tsfunnel/mcp.go`.
- Note: Do NOT commit `android-app/build/`, `android-app/debug.keystore`, or `tsfunnel/libtsfunnel.so`.

## Device Testing Notes
- `adb shell uiautomator dump` suspends other accessibility services while it runs. DroidPod's service drops out for a moment (the Setup card briefly shows it as off) and rebinds afterwards; wait a few seconds before calling MCP tools.
- Do not `am force-stop` the app on a test device: Android disables its accessibility service. Use `adb install -r` to update in place.
