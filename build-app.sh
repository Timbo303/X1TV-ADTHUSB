#!/bin/bash
# SPDX-License-Identifier: GPL-2.0-only
# Builds X1 TV (build/X1TV.apk): native engine with the NDK, Java with javac + d8,
# resources with aapt2. No Gradle and no libraries.
set -euo pipefail
cd "$(dirname "$0")"
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-"$HOME/Library/Android/sdk"}}
tools="$sdk/build-tools/${BUILD_TOOLS:-36.0.0}"
android="$sdk/platforms/android-34/android.jar"
# The NDK: ANDROID_NDK_ROOT, else the newest one the SDK manager installed.
ndk=${ANDROID_NDK_ROOT:-$(ls -d "$sdk"/ndk/* 2>/dev/null | sort -V | tail -1)}
cc="$ndk/toolchains/llvm/prebuilt/darwin-x86_64/bin/armv7a-linux-androideabi28-clang"
[[ -x "$cc" ]] || { echo "NDK clang not found at $cc" >&2; exit 1; }
if [[ -x "/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/java" ]]; then
    export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
fi
export PATH="$JAVA_HOME/bin:$tools:$PATH"
mkdir -p build
out="$PWD/build"
work=$(mktemp -d "$out/app.XXXXXX")
trap 'rm -rf -- "$work"' EXIT
export TMPDIR="$work"
export JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=\"$work\""
mkdir -p "$work/lib/armeabi-v7a" "$work/classes" "$work/dex" "$work/res"

# Native engine.
"$cc" -O2 -std=gnu11 -fPIC -shared -DBDC_X1_NATIVE -Wall -Wno-switch -Wno-enum-compare -Wno-unused-value \
    -Wno-unused-function -Wno-unused-variable -Wno-unused-but-set-variable \
    -Wno-incompatible-pointer-types-discards-qualifiers -Wno-sign-compare -Wno-sometimes-uninitialized -Wno-uninitialized \
    -ffunction-sections -fdata-sections -Wl,--gc-sections -Wl,-z,max-page-size=16384 \
    HDTVMate/hdtvmate.c App/jni/engine.c App/jni/lls.c App/jni/l1.c App/jni/route.c App/jni/mp4.c App/jni/jni.c \
    -llog -lz -lm -o "$work/lib/armeabi-v7a/libx1tv.so"
"${cc%/*}/llvm-strip" --strip-unneeded "$work/lib/armeabi-v7a/libx1tv.so"
# exFAT can leave a truncated library after linking or stripping in place: never package one.
[[ $(stat -f %z "$work/lib/armeabi-v7a/libx1tv.so") -gt 65536 ]] || { echo "libx1tv.so is truncated; run the build again" >&2; exit 1; }

# Engine bench for a root adb shell (build/x1tv-cli; not part of the APK).
"$cc" -O2 -std=gnu11 -fPIE -pie -DBDC_X1_NATIVE -DX1_CLI -w \
    HDTVMate/hdtvmate.c App/jni/engine.c App/jni/lls.c App/jni/l1.c App/jni/route.c App/jni/mp4.c App/jni/cli.c \
    -lz -lm -o "$work/x1tv-cli"
cp "$work/x1tv-cli" "$out/x1tv-cli"   # Linking in place on the exFAT SSD can leave a zero-filled file.

# Resources and manifest.
find App/res -name '._*' -delete
aapt2 compile --dir App/res -o "$work/res.zip"
aapt2 link -I "$android" --manifest App/AndroidManifest.xml -o "$work/raw.apk" "$work/res.zip"

# Java.
javac --release 8 -encoding UTF-8 -Xlint:-options -classpath "$android" -d "$work/classes" \
    Probe/Signaling.java $(find App/src -name '*.java' -not -name '._*')
find "$work/classes" -name '._*' -delete
(cd "$work/classes" && jar cf "$work/classes.jar" .)
d8 --release --min-api 28 --lib "$android" --output "$work/dex" "$work/classes.jar"

(cd "$work/dex" && zip -q -0 "$work/raw.apk" classes.dex)
(cd "$work" && zip -q -0 raw.apk lib/armeabi-v7a/libx1tv.so)
zipalign -f -p 4 "$work/raw.apk" "$work/aligned.apk"
# RELEASE_KEYSTORE signs with that key (alias x1tv; apksigner asks for its password).
# Otherwise the debug key, for local builds.
if [ -n "${RELEASE_KEYSTORE:-}" ]; then
    apksigner sign --ks "$RELEASE_KEYSTORE" --ks-key-alias x1tv --out "$work/X1TV.apk" "$work/aligned.apk"
else
    apksigner sign --ks "${DEBUG_KEYSTORE:-$HOME/.android/debug.keystore}" --ks-pass pass:android \
        --ks-key-alias androiddebugkey --out "$work/X1TV.apk" "$work/aligned.apk"
fi
mv -f "$work/X1TV.apk" "$out/X1TV.apk"
printf "Built %s (%d KB)\n" "$out/X1TV.apk" $(( $(stat -f %z "$out/X1TV.apk") / 1024 ))
