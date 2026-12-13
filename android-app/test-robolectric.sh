#!/usr/bin/env bash
# Runs the tests of the app code that needs the Android framework (the
# activity and the services) on a plain JVM under Robolectric: no emulator,
# no device. android-app/test.sh covers the code that needs no framework.
#
# Needs what build.sh needs (Android SDK, JDK 17 or newer) and Maven, which
# only downloads the test libraries listed in test-robolectric/pom.xml. The
# first run also downloads the Android framework jar Robolectric runs on.
# Nothing here goes into the APK.
#
# Environment (all optional):
#   ANDROID_HOME / ANDROID_SDK_ROOT   Android SDK location
#   JAVA_HOME                         JDK 17 or newer
#   GOLDEN_UPDATE=1                   record what the app does now as the
#                                     expected output (test-robolectric/golden)
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
TESTS="$DIR/test-robolectric"
OUT="$DIR/build/robolectric"

die() {
  echo "ERROR: $*" >&2
  exit 1
}

# ---- JDK, Maven ----------------------------------------------------------------
if [ -z "${JAVA_HOME:-}" ] && [ "$(uname -s)" = "Darwin" ]; then
  for candidate in \
    /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
    /usr/local/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
    "$(/usr/libexec/java_home -v 17 2>/dev/null || true)"; do
    if [ -n "$candidate" ] && [ -x "$candidate/bin/javac" ]; then
      JAVA_HOME="$candidate"
      break
    fi
  done
fi
if [ -n "${JAVA_HOME:-}" ]; then
  [ -x "$JAVA_HOME/bin/javac" ] || die "JAVA_HOME=$JAVA_HOME has no bin/javac."
  export JAVA_HOME
  export PATH="$JAVA_HOME/bin:$PATH"
fi
command -v javac >/dev/null 2>&1 || die "javac not found. Install JDK 17 or set JAVA_HOME."
command -v mvn >/dev/null 2>&1 || die "mvn not found. Install Maven; it is only used to download the test libraries."
command -v unzip >/dev/null 2>&1 || die "unzip not found."

# ---- Android SDK: the same choice build.sh makes ---------------------------------
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ]; then
  case "$(uname -s)" in
    Darwin) SDK="$HOME/Library/Android/sdk" ;;
    *) SDK="$HOME/Android/Sdk" ;;
  esac
fi
[ -d "$SDK" ] || die "Android SDK not found at $SDK. Set ANDROID_HOME."

pick_version() {
  local dir="$1" preferred="$2" minimum="$3" strip="${4:-}"
  [ -d "$dir" ] || return 0
  local all
  all="$(ls -1 "$dir" | sed "s/^$strip//" | grep -E '^[0-9]+(\.[0-9]+)*$' | sort -t. -k1,1n -k2,2n -k3,3n || true)"
  local best
  best="$(echo "$all" | awk -F. -v p="$preferred" '$1 == p' | tail -n 1)"
  if [ -z "$best" ]; then
    best="$(echo "$all" | awk -F. -v m="$minimum" '$1 >= m' | tail -n 1)"
  fi
  [ -n "$best" ] && echo "$strip$best"
  return 0
}

BT_VERSION="$(pick_version "$SDK/build-tools" 36 34)"
[ -n "$BT_VERSION" ] || die "No build-tools 34 or newer in $SDK/build-tools."
AAPT2="$SDK/build-tools/$BT_VERSION/aapt2"
[ -x "$AAPT2" ] || die "$AAPT2 is missing."
PLATFORM="$(pick_version "$SDK/platforms" 36 34 android-)"
[ -n "$PLATFORM" ] || die "No platform android-34 or newer in $SDK/platforms."
ANDROID_JAR="$SDK/platforms/$PLATFORM/android.jar"
[ -f "$ANDROID_JAR" ] || die "$ANDROID_JAR is missing."

rm -rf "$OUT/gen" "$OUT/classes" "$OUT/test-classes" "$OUT/config"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/test-classes" "$OUT/config/com/android/tools" "$OUT/lib"

# ---- Test libraries ------------------------------------------------------------
# Downloaded once per version of the list; the stamp is the list itself.
if ! cmp -s "$TESTS/pom.xml" "$OUT/lib/pom.stamp"; then
  echo "[1/4] downloading the test libraries..."
  rm -rf "$OUT/lib"
  mkdir -p "$OUT/lib"
  mvn -q -B -f "$TESTS/pom.xml" dependency:copy-dependencies -DoutputDirectory="$OUT/lib"
  # An .aar is a zip with the library's classes in classes.jar.
  for aar in "$OUT/lib"/*.aar; do
    [ -f "$aar" ] || continue
    unzip -q -o "$aar" classes.jar -d "$OUT/lib/aar-tmp"
    mv "$OUT/lib/aar-tmp/classes.jar" "${aar%.aar}.jar"
    rm -rf "$OUT/lib/aar-tmp" "$aar"
  done
  cp "$TESTS/pom.xml" "$OUT/lib/pom.stamp"
else
  echo "[1/4] test libraries are up to date."
fi

# ---- The app, as build.sh compiles it ---------------------------------------------
echo "[2/4] aapt2 + javac (app)..."
"$AAPT2" compile --dir "$DIR/res" -o "$OUT/res.zip"
"$AAPT2" link \
  -o "$OUT/resources.ap_" \
  -I "$ANDROID_JAR" \
  --manifest "$DIR/AndroidManifest.xml" \
  --java "$OUT/gen" \
  "$OUT/res.zip"
find "$DIR/src" "$OUT/gen" -name "*.java" > "$OUT/sources.txt"
javac -encoding UTF-8 -source 11 -target 11 -Xlint:-options \
  -classpath "$ANDROID_JAR" -d "$OUT/classes" @"$OUT/sources.txt"

# ---- The tests -------------------------------------------------------------------
echo "[3/4] javac (tests)..."
find "$TESTS/src" -name "*.java" > "$OUT/test-sources.txt"
javac -encoding UTF-8 -Xlint:-options \
  -classpath "$OUT/classes:$ANDROID_JAR:$OUT/lib/*" -d "$OUT/test-classes" @"$OUT/test-sources.txt"

# Tells Robolectric where the app's manifest and compiled resources are; with
# Gradle, the Android plugin writes this file.
cat > "$OUT/config/com/android/tools/test_config.properties" <<CONFIG
android_resource_apk=$OUT/resources.ap_
android_merged_manifest=$DIR/AndroidManifest.xml
android_custom_package=me.hyunseob.droidpod
CONFIG

echo "[4/4] running the tests..."
# Every class named *Test is a test class.
CLASSES="$(cd "$TESTS/src" && find . -name "*Test.java" | sed -e 's|^\./||' -e 's|\.java$||' -e 's|/|.|g' | sort)"
[ -n "$CLASSES" ] || die "No *Test.java under $TESTS/src."
# android.jar comes last: Robolectric runs the code on its own copy of the
# framework, and JUnit only needs the SDK's stubs to read the test classes.
# golden/ holds what the tests recorded the app doing; GOLDEN_UPDATE=1 records
# it again. contract/ is what the app and tsfunnel agree on.
UPDATE=false
[ "${GOLDEN_UPDATE:-}" = "1" ] && UPDATE=true
# shellcheck disable=SC2086
java -Dfile.encoding=UTF-8 \
  -Dgolden.dir="$TESTS/golden" -Dgolden.update="$UPDATE" -Dcontract.dir="$DIR/../contract" \
  -cp "$OUT/config:$TESTS/resources:$OUT/test-classes:$OUT/classes:$OUT/lib/*:$ANDROID_JAR" \
  org.junit.runner.JUnitCore $CLASSES
