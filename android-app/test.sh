#!/usr/bin/env bash
# Runs the tests of the app code that needs nothing from the Android SDK, on
# a plain JVM: no emulator, no SDK, no test framework. Then, when Go is
# installed, lets tsfunnel's tests talk to the Java end of the local link.
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
OUT="$DIR/build/jvm-test"
PKG="$DIR/src/me/hyunseob/droidpod"

command -v javac >/dev/null 2>&1 || { echo "javac not found. Install JDK 17." >&2; exit 1; }

rm -rf "$OUT"
mkdir -p "$OUT"
# Only the sources that import nothing from android.* can be listed here.
javac -encoding UTF-8 -Xlint:-options -d "$OUT" \
  "$PKG/Alerts.java" \
  "$PKG/BridgeState.java" \
  "$PKG/GuardText.java" \
  "$PKG/LocalLink.java" \
  "$PKG/MainUi.java" \
  "$PKG/OperationLog.java" \
  "$PKG/SafeUrls.java" \
  "$PKG/SetupExtras.java" \
  "$PKG/StatusIssues.java" \
  "$PKG/TsEvents.java" \
  $(find "$DIR/test" -name "*.java")
java -ea -cp "$OUT" me.hyunseob.droidpod.Tests

if command -v go >/dev/null 2>&1; then
  (cd "$DIR/../tsfunnel" && DROIDPOD_LINK_JAVA_CP="$OUT" go test -count=1 -run 'TestLocalLinkJavaInterop' -v .)
else
  echo "go not found: skipped the Go <-> Java local link check."
fi
