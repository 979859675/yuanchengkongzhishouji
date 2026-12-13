[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Developing DroidPod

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

## Android tests

From the repository root, run `./android-app/test.sh` for JVM and local link tests.
Run `./android-app/test-robolectric.sh` for the activity and service tests. The second
command also requires Maven and the Android build prerequisites below.

## Build from source

Requirements: Go (the version in [`tsfunnel/go.mod`](../tsfunnel/go.mod); older toolchains download it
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

**32-bit ARM (`armeabi-v7a`) devices.** For spare phones running a 32-bit Android build, cross-compile
`tsfunnel` with an Android NDK clang (`android/arm` requires CGO external linking) and pass
`TARGET_ABI=armeabi-v7a` to `build.sh` (which checks that `libtsfunnel.so` matches `TARGET_ABI`):

```bash
cd tsfunnel
CGO_ENABLED=1 GOOS=android GOARCH=arm GOARM=7 \
  CC=<ndk>/toolchains/llvm/prebuilt/<host>/bin/armv7a-linux-androideabi28-clang \
  go build -ldflags="-s -w" -o libtsfunnel.so .

cd ../android-app
TARGET_ABI=armeabi-v7a ./build.sh
```

**Signing.** Without further configuration the APK is signed with a debug key that `build.sh` creates in
`android-app/debug.keystore`. Android only installs an update over an app signed with the same key, so keep
that file. To sign with your own key:

```bash
KEYSTORE_PATH=/path/to/release.keystore KEYSTORE_PASS=... KEY_ALIAS=... KEY_PASS=... ./build.sh
```

**CI and releases.** [`ci.yml`](../.github/workflows/ci.yml) vets, tests and builds the APK on every push and
pull request to `main`. [`release.yml`](../.github/workflows/release.yml) runs on `v*` tags and publishes the
APK with `SHA256SUMS.txt`. With the repository secrets `ANDROID_KEYSTORE_B64` (the keystore, base64),
`ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD` it ships `droidpod-<tag>.apk`
signed with that key; without them it ships `droidpod-<tag>-debug.apk`, signed with a throwaway key that
cannot be updated in place.
