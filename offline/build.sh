#!/usr/bin/env bash
# Requires Android SDK 35 + build tools 35.0.0, JDK 17+, Pillow, ffmpeg, curl, zip and unzip.
set -euo pipefail
src="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
out="${1:-$PWD/Kumtas-Yakut-Cevrimdisi.apk}"
sdk="${ANDROID_HOME:?Set ANDROID_HOME}"
platform="$sdk/platforms/android-35/android.jar"
tools="$sdk/build-tools/35.0.0"
python3 "$src/tools/inputs.py" "$work"
tar -xzf "$work/three.tgz" -C "$work"
python3 "$src/tools/prepare.py" "$work/site" "$work/model" "$work/package" "$work/assets/local"
cp -r "$src/src/main/assets/." "$work/assets/"
mkdir -p "$work/classes" "$work/dex"
unzip -p "$work/sherpa.aar" classes.jar > "$work/sherpa.jar"
javac --release 8 -classpath "$platform:$work/sherpa.jar:$work/kotlin.jar" -d "$work/classes" "$src/src/main/java/tr/com/kumtas/yakut/offline/MainActivity.java"
jar cf "$work/activity.jar" -C "$work/classes" .
"$tools/d8" --release --min-api 24 --lib "$platform" --output "$work/dex" "$work/activity.jar" "$work/sherpa.jar" "$work/kotlin.jar"
"$tools/aapt2" compile --dir "$src/../app/src/main/res" -o "$work/res.zip"
"$tools/aapt2" link -I "$platform" --manifest "$src/src/main/AndroidManifest.xml" -A "$work/assets" -0 onnx -0 mp3 -0 mp4 -o "$work/base.apk" "$work/res.zip"
mkdir -p "$work/entries/lib/arm64-v8a"
for file in libonnxruntime.so libsherpa-onnx-jni.so; do
    unzip -p "$work/sherpa.aar" "jni/arm64-v8a/$file" > "$work/entries/lib/arm64-v8a/$file"
done
cp "$work/dex/classes.dex" "$work/entries/"
(cd "$work/entries" && zip -qr "$work/base.apk" lib classes.dex)
"$tools/zipalign" -p 4 "$work/base.apk" "$work/aligned.apk"
keystore="${YAKUT_TEST_KEYSTORE:-$HOME/.android/yakut-offline-test.jks}"
if [[ ! -f "$keystore" ]]; then
    mkdir -p "$(dirname "$keystore")"
    keytool -genkeypair -alias yakut -keystore "$keystore" -keyalg RSA -keysize 3072 -validity 3650 -dname 'CN=Kumtas Yakut Test' -storepass android -keypass android
fi
"$tools/apksigner" sign --ks "$keystore" --ks-pass pass:android --key-pass pass:android --out "$out" "$work/aligned.apk"
"$tools/apksigner" verify --verbose "$out"
