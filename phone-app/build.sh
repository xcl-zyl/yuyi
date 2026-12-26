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
mkdir -p "$BUILD/gen" "$BUILD/obj" "$BUILD/dex" "$BUILD/res_flat" "$BUILD/native_pkg"

LIBS_CP="$PLATFORM"
D8_LIBS=()
if [ -d "$PROJ_DIR/libs" ]; then
  for jar in "$PROJ_DIR/libs"/*.jar; do
    [ -f "$jar" ] || continue
    LIBS_CP="$LIBS_CP:$jar"
    D8_LIBS+=("$jar")
  done
fi

echo "[1/5] Compiling phone resources with aapt2 ($BT_VER)..."
"$BT/aapt2" compile --dir "$PROJ_DIR/res" -o "$BUILD/res_flat/res.zip"
ASSETS_ARGS=()
if [ -f "$PROJ_DIR/local-seed.json" ]; then
  mkdir -p "$BUILD/assets_pkg/assets"
  cp "$PROJ_DIR/local-seed.json" "$BUILD/assets_pkg/assets/yuyi_seed_config.json"
  ASSETS_ARGS=(-A "$BUILD/assets_pkg/assets")
  echo "Bundling local-seed.json into APK assets (private build)"
fi
"$BT/aapt2" link \
  -I "$PLATFORM" \
  --manifest "$PROJ_DIR/AndroidManifest.xml" \
  --java "$BUILD/gen" \
  ${ASSETS_ARGS[@]+"${ASSETS_ARGS[@]}"} \
  -o "$BUILD/unaligned.apk" \
  "$BUILD/res_flat/res.zip"

echo "[2/5] Compiling phone Java sources..."
javac -encoding UTF-8 -source 11 -target 11 \
  -classpath "$LIBS_CP" \
  -d "$BUILD/obj" \
  $(find "$PROJ_DIR/src" "$BUILD/gen" -name '*.java')

echo "[3/5] Converting bytecode + libs to DEX with d8..."
"$BT/d8" \
  --lib "$PLATFORM" \
  --min-api 26 \
  --output "$BUILD/dex" \
  $(find "$BUILD/obj" -name '*.class') \
  "${D8_LIBS[@]}"

echo "[4/5] Packaging DEX & native arm64-v8a Sherpa-ONNX JNI libs..."
(cd "$BUILD/dex" && zip -u "$BUILD/unaligned.apk" classes*.dex >/dev/null)
if [ -d "$PROJ_DIR/jniLibs" ]; then
  mkdir -p "$BUILD/native_pkg/lib"
  cp -R "$PROJ_DIR/jniLibs/"* "$BUILD/native_pkg/lib/"
  (cd "$BUILD/native_pkg" && zip -r -u "$BUILD/unaligned.apk" lib >/dev/null)
fi
"$BT/zipalign" -f 4 "$BUILD/unaligned.apk" "$BUILD/aligned.apk"

KEYSTORE="${YUYI_KEYSTORE:-$PROJ_DIR/debug-phone.keystore}"
STORE_PASS="${YUYI_STORE_PASS:-android}"
KEY_PASS="${YUYI_KEY_PASS:-android}"
KEY_ALIAS="${YUYI_KEY_ALIAS:-yuyiphone}"

if [ ! -f "$KEYSTORE" ]; then
  echo "Generating local debug keystore at $KEYSTORE ..."
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -storepass "$STORE_PASS" -keypass "$KEY_PASS" \
    -alias "$KEY_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=YuyiPhoneDebug,O=YuyiOpenSource,C=CN" >/dev/null 2>&1
fi

echo "[5/5] Signing phone APK..."
"$BT/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass "pass:$STORE_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --ks-key-alias "$KEY_ALIAS" \
  --out "$PROJ_DIR/YuyiPhone.apk" \
  "$BUILD/aligned.apk"

ls -lh "$PROJ_DIR/YuyiPhone.apk"
echo "BUILD SUCCESS: $PROJ_DIR/YuyiPhone.apk"
