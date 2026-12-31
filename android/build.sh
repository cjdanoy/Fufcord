#!/usr/bin/env bash
# Builds Fufcord.apk with nothing but the Android SDK command-line tools (no Gradle).
# Needs: ANDROID_HOME, a JDK, and a PKCS12 keystore at android/key.p12 (password in KS_PASS).
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Android SDK not found}}"
BT="$SDK/build-tools/$(ls "$SDK/build-tools" | sort -V | tail -1)"
PLAT="$SDK/platforms/$(ls "$SDK/platforms" | grep -E '^android-[0-9]+$' | sort -V | tail -1)/android.jar"
VER="$(tr -d '[:space:]' < VERSION)"
CODE="${GITHUB_RUN_NUMBER:-1}"
echo "build-tools: $BT"; echo "platform: $PLAT"; echo "version: $VER ($CODE)"

rm -rf out && mkdir -p out/obj out/dex
"$BT/aapt2" compile --dir res -o out/res.zip
"$BT/aapt2" link -o out/base.apk -I "$PLAT" --manifest AndroidManifest.xml out/res.zip \
  --min-sdk-version 26 --target-sdk-version 34 --version-code "$CODE" --version-name "$VER"

javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 -bootclasspath "$PLAT" -d out/obj $(find src -name '*.java')
"$BT/d8" --lib "$PLAT" --min-api 26 --output out/dex $(find out/obj -name '*.class')
(cd out/dex && zip -q ../base.apk classes.dex)

"$BT/zipalign" -f 4 out/base.apk out/aligned.apk
"$BT/apksigner" sign --ks key.p12 --ks-pass env:KS_PASS --out out/Fufcord.apk out/aligned.apk
"$BT/apksigner" verify --print-certs out/Fufcord.apk | head -3
ls -l out/Fufcord.apk
