#!/usr/bin/env bash
set -euo pipefail

# Auto-detect JDK 11+ (respects existing JAVA_HOME)
if [ -z "${JAVA_HOME:-}" ]; then
  for candidate in \
    "/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home" \
    "/usr/local/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home" \
    "/usr/lib/jvm/java-17-openjdk-amd64" \
    "/usr/lib/jvm/java-17-openjdk-arm64"; do
    if [ -d "$candidate" ]; then
      export JAVA_HOME="$candidate"
      break
    fi
  done
fi
[ -n "${JAVA_HOME:-}" ] && export PATH="$JAVA_HOME/bin:$PATH"

# Auto-detect Android SDK
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK_ROOT" ]; then
  for candidate in \
    "$HOME/Library/Android/sdk" \
    "/opt/homebrew/share/android-commandlinetools" \
    "/usr/local/share/android-commandlinetools" \
    "$HOME/Android/Sdk" \
    "/usr/lib/android-sdk"; do
    if [ -d "$candidate/platforms" ]; then
      SDK_ROOT="$candidate"
      break
    fi
  done
fi

PLATFORM="${ANDROID_PLATFORM_JAR:-${SDK_ROOT:-}/platforms/android-34/android.jar}"
if [ ! -f "$PLATFORM" ] && [ -n "$SDK_ROOT" ] && [ -d "$SDK_ROOT/platforms" ]; then
  PLATFORM="$(ls -1 "$SDK_ROOT"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1 || true)"
fi
if [ -z "$PLATFORM" ] || [ ! -f "$PLATFORM" ]; then
  echo "ERROR: android.jar not found. Please set ANDROID_HOME (with platforms;android-34)." >&2
  exit 1
fi

ROOT="$(cd "$(dirname "$0")" && pwd)"

if [ ! -d "$ROOT/phone-app/build/obj" ] || [ ! -d "$ROOT/watch-app/build/obj" ]; then
  echo "Build outputs missing; running build-all.sh first..."
  bash "$ROOT/build-all.sh"
fi

echo "=== Verifying open-source APK has no bundled seed config ==="
if [ -f "$ROOT/phone-app/YuyiPhone.apk" ]; then
  if unzip -l "$ROOT/phone-app/YuyiPhone.apk" | grep -iq "yuyi_seed_config"; then
    echo "FAIL: YuyiPhone.apk unexpectedly contains yuyi_seed_config!" >&2
    exit 1
  fi
  echo "PASS: YuyiPhone.apk contains no yuyi_seed_config."
fi

TEST_OUT="$ROOT/tests/build"
rm -rf "$TEST_OUT"
mkdir -p "$TEST_OUT/stubs" "$TEST_OUT/classes"

echo "=== Compiling JVM regression tests ==="
javac -encoding UTF-8 -source 11 -target 11 \
  -d "$TEST_OUT/stubs" \
  $(find "$ROOT/tests/stubs" -name '*.java')

CP="$TEST_OUT/stubs:$ROOT/phone-app/build/obj:$ROOT/watch-app/build/obj:$PLATFORM"
javac -encoding UTF-8 -source 11 -target 11 \
  -cp "$CP" \
  -d "$TEST_OUT/classes" \
  "$ROOT/tests/YuyiRegressionTest.java"

echo "=== Running JVM regression tests ==="
java -cp "$TEST_OUT/classes:$CP" YuyiRegressionTest
