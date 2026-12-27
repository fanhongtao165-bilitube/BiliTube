#!/bin/bash
# Build BiliTubeTV.apk without Gradle, using the portable Android SDK in
# ~/workspace/apps/android-sdk (JDK 17 + platform android-34 +
# build-tools 34). Rerun this after changing src/ or assets/.
set -euo pipefail
cd "$(dirname "$0")"

SDK="$HOME/workspace/apps/android-sdk"
export JAVA_HOME="$SDK/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$SDK/build-tools/android-14"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
BUILD=build
rm -rf "$BUILD"
mkdir -p "$BUILD/classes" "$BUILD/dex"

echo "== resources"
"$BT/aapt2" compile --dir res -o "$BUILD/res.zip"
"$BT/aapt2" link -o "$BUILD/base.apk" -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml -A assets "$BUILD/res.zip" \
  --min-sdk-version 24 --target-sdk-version 34

echo "== java"
find src -name '*.java' > "$BUILD/sources.txt"
"$JAVA_HOME/bin/javac" -source 8 -target 8 -encoding UTF-8 \
  -bootclasspath "$ANDROID_JAR:$BT/core-lambda-stubs.jar" \
  -d "$BUILD/classes" @"$BUILD/sources.txt"

echo "== dex"
"$BT/d8" --lib "$ANDROID_JAR" --min-api 24 --output "$BUILD/dex" \
  $(find "$BUILD/classes" -name '*.class')
(cd "$BUILD/dex" && zip -q ../base.apk classes.dex)

echo "== align + sign"
"$BT/zipalign" -f 4 "$BUILD/base.apk" "$BUILD/aligned.apk"
if [ ! -f bilitube.keystore ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore bilitube.keystore \
    -alias bilitube -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass bilitube -keypass bilitube \
    -dname "CN=BiliTube, O=Personal, C=CN"
fi
"$BT/apksigner" sign --ks bilitube.keystore \
  --ks-pass pass:bilitube --key-pass pass:bilitube \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out ../BiliTubeTV.apk "$BUILD/aligned.apk"
"$BT/apksigner" verify --print-certs ../BiliTubeTV.apk | head -3
"$BT/aapt" dump badging ../BiliTubeTV.apk | head -5
ls -la ../BiliTubeTV.apk
echo "OK: $(pwd)/../BiliTubeTV.apk"
