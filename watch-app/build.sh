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
    if [ -d "$candidate/build-tools" ]; then
      SDK_ROOT="$candidate"
      break
    fi
  done
fi

if [ -z "$SDK_ROOT" ] || [ ! -d "$SDK_ROOT/build-tools" ]; then
  echo "ERROR: Android SDK not found. Please set ANDROID_HOME (with build-tools & android-34 platform)." >&2
  exit 1
fi

BT_VER="${ANDROID_BUILD_TOOLS:-}"
if [ -z "$BT_VER" ]; then
  if [ -d "$SDK_ROOT/build-tools/34.0.0" ]; then
    BT_VER="34.0.0"
  else
    BT_VER="$(ls -1 "$SDK_ROOT/build-tools" | sort -V | tail -n 1)"
  fi
fi
BT="$SDK_ROOT/build-tools/$BT_VER"

PLATFORM="${ANDROID_PLATFORM_JAR:-$SDK_ROOT/platforms/android-34/android.jar}"
if [ ! -f "$PLATFORM" ]; then
  PLATFORM="$(ls -1 "$SDK_ROOT"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1 || true)"
fi
if [ -z "$PLATFORM" ] || [ ! -f "$PLATFORM" ]; then
  echo "ERROR: android.jar not found under $SDK_ROOT/platforms/. Install platforms;android-34." >&2
  exit 1
fi

PROJ_DIR="$(cd "$(dirname "$0")" && pwd)"
BUILD="$PROJ_DIR/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/obj" "$BUILD/dex" "$BUILD/res_flat"

echo "[1/5] Compiling watch resources with aapt2 ($BT_VER)..."
"$BT/aapt2" compile --dir "$PROJ_DIR/res" -o "$BUILD/res_flat/res.zip"
"$BT/aapt2" link \
  -I "$PLATFORM" \
  --manifest "$PROJ_DIR/AndroidManifest.xml" \
  --java "$BUILD/gen" \
  -o "$BUILD/unaligned.apk" \
  "$BUILD/res_flat/res.zip"

echo "[2/5] Compiling watch Java sources..."
LIBS_CP="$PROJ_DIR/libs/wear-ongoing.jar:$PROJ_DIR/libs/versionedparcelable.jar:$PROJ_DIR/libs/core.jar:$PROJ_DIR/libs/collection-1.0.0.jar:$PROJ_DIR/libs/annotation-1.1.0.jar"
javac -encoding UTF-8 -source 11 -target 11 \
  -classpath "$PLATFORM:$LIBS_CP" \
  -d "$BUILD/obj" \
  $(find "$PROJ_DIR/src" "$BUILD/gen" -name '*.java')

echo "[3/5] Converting bytecode to DEX with d8..."
"$BT/d8" \
  --lib "$PLATFORM" \
  --min-api 26 \
  --output "$BUILD/dex" \
  $(find "$BUILD/obj" -name '*.class') \
  "$PROJ_DIR/libs/wear-ongoing.jar" \
  "$PROJ_DIR/libs/versionedparcelable.jar" \
  "$PROJ_DIR/libs/core.jar" \
  "$PROJ_DIR/libs/collection-1.0.0.jar" \
  "$PROJ_DIR/libs/annotation-1.1.0.jar"

echo "[4/5] Packaging and aligning APK..."
(cd "$BUILD/dex" && zip -u "$BUILD/unaligned.apk" classes*.dex >/dev/null)
"$BT/zipalign" -f 4 "$BUILD/unaligned.apk" "$BUILD/aligned.apk"

KEYSTORE="${YUYI_KEYSTORE:-$PROJ_DIR/debug-watch.keystore}"
STORE_PASS="${YUYI_STORE_PASS:-android}"
KEY_PASS="${YUYI_KEY_PASS:-android}"
KEY_ALIAS="${YUYI_KEY_ALIAS:-yuyiwatch}"

if [ ! -f "$KEYSTORE" ]; then
  echo "Generating local debug keystore at $KEYSTORE ..."
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -storepass "$STORE_PASS" -keypass "$KEY_PASS" \
    -alias "$KEY_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=YuyiWatchDebug,O=YuyiOpenSource,C=CN" >/dev/null 2>&1
fi

echo "[5/5] Signing watch APK..."
"$BT/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass "pass:$STORE_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --ks-key-alias "$KEY_ALIAS" \
  --out "$PROJ_DIR/YuyiWatch.apk" \
  "$BUILD/aligned.apk"

ls -lh "$PROJ_DIR/YuyiWatch.apk"
echo "BUILD SUCCESS: $PROJ_DIR/YuyiWatch.apk"
