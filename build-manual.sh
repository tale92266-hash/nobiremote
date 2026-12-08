#!/usr/bin/env bash
# Manual APK build (aapt2 + javac + d8 + zipalign + apksigner).
# The Gradle build (./gradlew :app:assembleDebug) is the primary route; this
# script exists for environments where the Gradle daemon cannot run.
# Produces a complete, unshrunk debug APK signed with the fixed NobiRemote key.
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/workspace/tools/android-sdk}"
JAVA_HOME="${JAVA_HOME:-$HOME/workspace/tools/jdk-17.0.21+9}"
BUILD_TOOLS="$SDK/build-tools/35.0.0"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
SIGNING_DIR="$PROJECT_DIR/../NobiRemote-signing"
WORK="$PROJECT_DIR/app/build/manual"
OUT_DIR="$PROJECT_DIR/app/build/outputs/apk/debug"
OUT_APK="$OUT_DIR/app-debug.apk"

export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"
rm -rf "$WORK"
mkdir -p "$WORK/compiled" "$WORK/gen" "$WORK/classes" "$WORK/dex" "$OUT_DIR"

echo "== aapt2 compile =="
"$BUILD_TOOLS/aapt2" compile --dir "$PROJECT_DIR/app/src/main/res" \
    -o "$WORK/compiled/res.zip"

echo "== aapt2 link =="
# AGP injects the package from the Gradle namespace; aapt2 needs it in the
# manifest, so link against a temp copy with the package attribute added.
sed 's|<manifest |<manifest package="com.nobi.nobiremote" |' \
    "$PROJECT_DIR/app/src/main/AndroidManifest.xml" > "$WORK/AndroidManifest.xml"
"$BUILD_TOOLS/aapt2" link \
    -I "$ANDROID_JAR" \
    --manifest "$WORK/AndroidManifest.xml" \
    --java "$WORK/gen" \
    --custom-package com.nobi.nobiremote \
    --min-sdk-version 24 \
    --target-sdk-version 35 \
    --version-code 2 \
    --version-name 1.1 \
    -o "$WORK/unsigned.apk" \
    "$WORK/compiled/res.zip"

echo "== javac =="
find "$PROJECT_DIR/app/src/main/java" "$WORK/gen" -name '*.java' > "$WORK/sources.txt"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 17 -target 17 \
    -cp "$ANDROID_JAR" -d "$WORK/classes" @"$WORK/sources.txt"

echo "== d8 =="
find "$WORK/classes" -name '*.class' > "$WORK/classes.txt"
"$BUILD_TOOLS/d8" --lib "$ANDROID_JAR" --min-api 24 \
    --output "$WORK/dex" @"$WORK/classes.txt"

echo "== package =="
cp "$WORK/unsigned.apk" "$WORK/with-dex.apk"
(cd "$WORK/dex" && zip -q "$WORK/with-dex.apk" classes.dex)
"$BUILD_TOOLS/zipalign" -p -f 4 "$WORK/with-dex.apk" "$WORK/aligned.apk"

echo "== sign (fixed NobiRemote key) =="
"$BUILD_TOOLS/apksigner" sign \
    --ks "$SIGNING_DIR/nobiremote.p12" \
    --ks-type PKCS12 \
    --ks-key-alias nobiremote \
    --ks-pass "file:$SIGNING_DIR/nobiremote.p12.pass.txt" \
    --out "$OUT_APK" \
    "$WORK/aligned.apk"

echo "== verify =="
"$BUILD_TOOLS/apksigner" verify --print-certs "$OUT_APK"
"$BUILD_TOOLS/aapt2" dump badging "$OUT_APK" | awk 'NR <= 5'
ls -l "$OUT_APK"
sha256sum "$OUT_APK"
echo "APK: $OUT_APK"
