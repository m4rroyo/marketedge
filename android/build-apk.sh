#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"
: "${ANDROID_BUILD_TOOLS:?Set the absolute path to Android SDK build-tools 35.0.0}"
: "${ANDROID_PLATFORM_JAR:?Set the absolute path to the Android API 35 android.jar}"
build="$root/android/build"
key="${MARKETEDGE_ANDROID_KEYSTORE:-$build/local-signing.jks}"
mkdir -p "$build"
work="$(mktemp -d "$build/work.XXXXXX")"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/dex"

"$ANDROID_BUILD_TOOLS/aapt2" compile --dir android/res -o "$work/resources.zip"
version_flags=()
if [[ -n "${MARKETEDGE_VERSION_CODE:-}" ]]; then
    version_flags+=(--version-code "$MARKETEDGE_VERSION_CODE" --replace-version)
fi
"$ANDROID_BUILD_TOOLS/aapt2" link --manifest android/AndroidManifest.xml -I "$ANDROID_PLATFORM_JAR" \
    "${version_flags[@]}" -o "$work/resources.apk" "$work/resources.zip"
if [[ -n "${MARKETEDGE_ECJ_JAR:-}" ]]; then
    java -jar "$MARKETEDGE_ECJ_JAR" -source 8 -target 8 -classpath "$ANDROID_PLATFORM_JAR" \
        -d "$work/classes" android/src/*.java
else
    javac --release 8 -classpath "$ANDROID_PLATFORM_JAR" -d "$work/classes" android/src/*.java
fi
(cd "$work/classes" && zip -qr "$work/classes.jar" .)
"$ANDROID_BUILD_TOOLS/d8" --min-api 26 --lib "$ANDROID_PLATFORM_JAR" --output "$work/dex" "$work/classes.jar"
cp "$work/resources.apk" "$work/unsigned.apk"
(cd "$work/dex" && zip -q "$work/unsigned.apk" classes.dex)
"$ANDROID_BUILD_TOOLS/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"

if [[ -z "${MARKETEDGE_ANDROID_KEYSTORE:-}" ]]; then
    export MARKETEDGE_ANDROID_STOREPASS=android
    if [[ ! -f "$key" ]]; then
        keytool -genkeypair -keystore "$key" -storepass:env MARKETEDGE_ANDROID_STOREPASS \
            -alias marketedge -dname "CN=MarketEdge Local Build" -keyalg RSA -keysize 2048 -validity 10000
    fi
fi
"$ANDROID_BUILD_TOOLS/apksigner" sign --ks "$key" --ks-key-alias "${MARKETEDGE_ANDROID_KEY_ALIAS:-marketedge}" \
    --ks-pass env:MARKETEDGE_ANDROID_STOREPASS --out "$build/MarketEdge.apk" "$work/aligned.apk"
"$ANDROID_BUILD_TOOLS/apksigner" verify --verbose "$build/MarketEdge.apk"
"$ANDROID_BUILD_TOOLS/aapt2" dump badging "$build/MarketEdge.apk" | sed -n '1,12p'
