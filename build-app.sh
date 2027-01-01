#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# 1. Environment & Toolchain Setup (Linux)
# ==============================================================================
ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
BUILD_TOOLS_VER="$(ls -1 "$ANDROID_SDK_ROOT/build-tools" | sort -V | tail -n 1)"
PLATFORM_VER="$(ls -1 "$ANDROID_SDK_ROOT/platforms" | sort -V | tail -n 1)"
NDK_VER="$(ls -1 "$ANDROID_SDK_ROOT/ndk" 2>/dev/null | sort -V | tail -n 1 || true)"

BUILD_TOOLS="$ANDROID_SDK_ROOT/build-tools/$BUILD_TOOLS_VER"
ANDROID_JAR="$ANDROID_SDK_ROOT/platforms/$PLATFORM_VER/android.jar"

if [[ ! -f "$ANDROID_JAR" ]]; then
    echo "ERROR: android.jar not found under $ANDROID_SDK_ROOT/platforms"
    exit 1
fi

# ==============================================================================
# 2. Project Paths
# ==============================================================================
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$ROOT_DIR/App"
PROBE_SRC_DIR="$ROOT_DIR/Probe"
MANIFEST="$APP_DIR/AndroidManifest.xml"
RES_DIR="$APP_DIR/res"
ASSETS_DIR="$APP_DIR/assets"
JAVA_SRC_DIR="$APP_DIR/src"
NATIVE_SRC_DIR="$APP_DIR/jni"
PREBUILT_LIBS_DIR="$ROOT_DIR/lib"      # Prebuilt ADTH .so files in lib/armeabi-v7a/

BUILD_DIR="$ROOT_DIR/build"
GEN_DIR="$BUILD_DIR/gen"
OBJ_DIR="$BUILD_DIR/obj"
APK_STAGE_DIR="$BUILD_DIR/apk"
UNALIGNED_APK="$BUILD_DIR/X1TV-unaligned.apk"
ALIGNED_APK="$BUILD_DIR/X1TV-aligned.apk"
FINAL_APK="$ROOT_DIR/build/X1TV.apk"

KEYSTORE="${DEBUG_KEYSTORE:-$HOME/.android/debug.keystore}"
KEY_ALIAS="androiddebugkey"
KEY_PASS="android"

# Target ABI: Must match the ADTH .so libraries (armeabi-v7a for 32-bit ARM)
TARGET_ABI="${TARGET_ABI:-armeabi-v7a}"
CLANG_TARGET="armv7a-linux-androideabi24"

# ==============================================================================
# 3. Clean & Prepare Build Directories
# ==============================================================================
rm -rf "$BUILD_DIR" "$FINAL_APK"
mkdir -p "$GEN_DIR" "$OBJ_DIR" "$APK_STAGE_DIR/lib/$TARGET_ABI"

# ==============================================================================
# 4. Compile Resources with aapt2
# ==============================================================================
echo "[1/6] Compiling resources..."
COMPILED_RES="$BUILD_DIR/res.zip"
"$BUILD_TOOLS/aapt2" compile --dir "$RES_DIR" -o "$COMPILED_RES"

AAPT2_LINK_ARGS=(
    link
    -o "$UNALIGNED_APK"
    -I "$ANDROID_JAR"
    --manifest "$MANIFEST"
    --java "$GEN_DIR"
    --auto-add-overlay
)

if [[ -d "$ASSETS_DIR" ]]; then
    AAPT2_LINK_ARGS+=(-A "$ASSETS_DIR")
fi

"$BUILD_TOOLS/aapt2" "${AAPT2_LINK_ARGS[@]}" "$COMPILED_RES"

# ==============================================================================
# 5. Compile Java Sources & Convert to DEX
# ==============================================================================
echo "[2/6] Compiling Java sources..."
mapfile -t JAVA_FILES < <(find "$JAVA_SRC_DIR" "$PROBE_SRC_DIR" "$GEN_DIR" -name "*.java")

javac \
    --release 11 \
    -classpath "$ANDROID_JAR" \
    -d "$OBJ_DIR" \
    "${JAVA_FILES[@]}"

echo "[3/6] Dexing bytecode with d8..."
mapfile -t CLASS_FILES < <(find "$OBJ_DIR" -name "*.class")
"$BUILD_TOOLS/d8" \
    --lib "$ANDROID_JAR" \
    --output "$APK_STAGE_DIR" \
    "${CLASS_FILES[@]}"

# ==============================================================================
# 6. Build & Stage Native Libraries (.so)
# ==============================================================================
echo "[4/6] Building and staging native libraries ($TARGET_ABI)..."

# 6a. Copy prebuilt ADTH native libraries (e.g., lib/armeabi-v7a/libendeavour-sl3000-jni.so)
if [[ -d "$PREBUILT_LIBS_DIR/$TARGET_ABI" ]]; then
    cp -f "$PREBUILT_LIBS_DIR/$TARGET_ABI/"*.so "$APK_STAGE_DIR/lib/$TARGET_ABI/"
fi

# 6b. Compile X1TV's native C sources (App/jni/*.c including adth_mate.c, engine.c, jni.c)
mapfile -t JNI_C_FILES < <(find "$NATIVE_SRC_DIR" -name "*.c" ! -name "cli.c" 2>/dev/null || true)

if [[ ${#JNI_C_FILES[@]} -gt 0 ]]; then
    if [[ -z "$NDK_VER" ]]; then
        echo "ERROR: Android NDK not found under $ANDROID_SDK_ROOT/ndk"
        exit 1
    fi
    NDK_TOOLCHAIN="$ANDROID_SDK_ROOT/ndk/$NDK_VER/toolchains/llvm/prebuilt/linux-x86_64/bin"
    OUT_SO="$APK_STAGE_DIR/lib/$TARGET_ABI/libx1tv.so"

    "$NDK_TOOLCHAIN/${CLANG_TARGET}-clang" \
        -shared -fPIC -O2 \
        -I"$NATIVE_SRC_DIR" \
        -I"$ROOT_DIR/HDTVMate" \
        "${JNI_C_FILES[@]}" \
        -llog -lz -lm -landroid \
        -o "$OUT_SO"

    # Linux-compatible file size check
    SO_SIZE="$(stat -c %s "$OUT_SO")"
    if [[ "$SO_SIZE" -lt 1024 ]]; then
        echo "ERROR: $OUT_SO is truncated ($SO_SIZE bytes); run the build again"
        exit 1
    fi

   # Verify critical JNI and shim symbols are defined (not 'U' undefined)
if ! nm -D "$OUT_SO" | grep -Eq "[[:space:]]T[[:space:]]+x1e_open$"; then
    echo "ERROR: x1e_open is missing from $OUT_SO"
    exit 1
fi
if ! nm -D "$OUT_SO" | grep -Eq "[[:space:]]T[[:space:]]+bdc_mate_open_fd$"; then
    echo "ERROR: bdc_mate_open_fd is missing from $OUT_SO"
    exit 1
fi

fi

# ==============================================================================
# 7. Package, Zipalign & Sign APK
# ==============================================================================
echo "[5/6] Packaging DEX and native .so libraries into APK..."
(
    cd "$APK_STAGE_DIR"
    zip -q "$UNALIGNED_APK" classes*.dex

    if compgen -G "lib/$TARGET_ABI/*.so" > /dev/null; then
        zip -0 -r -q "$UNALIGNED_APK" lib/
    fi
)

echo "[6/6] Aligning and signing APK..."
"$BUILD_TOOLS/zipalign" -f -p 4 "$UNALIGNED_APK" "$ALIGNED_APK"

if [[ ! -f "$KEYSTORE" ]]; then
    echo "Generating missing debug keystore at $KEYSTORE..."
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkey -v -keystore "$KEYSTORE" \
        -storepass "$KEY_PASS" -alias "$KEY_ALIAS" -keypass "$KEY_PASS" \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US"
fi

"$BUILD_TOOLS/apksigner" sign \
    --ks "$KEYSTORE" \
    --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "pass:$KEY_PASS" \
    --key-pass "pass:$KEY_PASS" \
    --out "$FINAL_APK" \
    "$ALIGNED_APK"

echo "SUCCESS: Built and signed $FINAL_APK"
