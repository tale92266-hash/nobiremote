#!/usr/bin/env bash
# Manual APK build (aapt2 + javac + d8 + zipalign + apksigner) for BOTH apps:
#   NobiRemote Admin  (com.nobi.nobiremote.admin)  — main phone
#   From My Heart     (com.nobi.nobiremote.plugin) — gift phone
# v1.5: notification flood fix (own-app exclusion, dedupe, single shade id).
# The Gradle build (./gradlew :app:assembleAdminDebug :app:assemblePluginDebug)
# is the primary route; this script exists for environments where the Gradle
# daemon cannot run. Produces complete, unshrunk debug APKs signed with the
# fixed NobiRemote key (same key for both apps).
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/workspace/tools/android-sdk}"
JAVA_HOME="${JAVA_HOME:-$HOME/workspace/tools/jdk-17.0.21+9}"
BUILD_TOOLS="$SDK/build-tools/35.0.0"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
SIGNING_DIR="$PROJECT_DIR/../NobiRemote-signing"
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

# Merge src/main/AndroidManifest.xml (common) with src/<variant>/AndroidManifest.xml
# (per-app permissions/components, label/icon override) into one manifest.
merge_manifest() {
    local variant="$1" package="$2" out="$3"
    python3 - "$PROJECT_DIR" "$variant" "$package" "$out" <<'PY'
import sys, copy
import xml.etree.ElementTree as ET
project, variant, package, out = sys.argv[1:5]
A = 'http://schemas.android.com/apk/res/android'
T = 'http://schemas.android.com/tools'
ET.register_namespace('android', A)
ET.register_namespace('tools', T)
main = ET.parse(f'{project}/app/src/main/AndroidManifest.xml')
flav = ET.parse(f'{project}/app/src/{variant}/AndroidManifest.xml')
mroot, froot = main.getroot(), flav.getroot()
mroot.set('package', package)
mapp = mroot.find('application')
fapp = froot.find('application')
# Flavor application attrs (label/icon/roundIcon) override the common ones.
for k, v in fapp.attrib.items():
    if k.startswith(f'{{{T}}}'):
        continue
    mapp.set(k, v)
# Flavor permissions/features go before <application>; components inside it.
app_index = list(mroot).index(mapp)
for child in list(froot):
    if child.tag == 'application':
        for comp in list(child):
            mapp.append(copy.deepcopy(comp))
    else:
        mroot.insert(app_index, copy.deepcopy(child))
        app_index += 1
# Expand relative component names: classes live in com.nobi.nobiremote while
# the manifest package is the per-app applicationId.
for el in mroot.iter():
    if el.tag in ('activity', 'service', 'receiver', 'provider'):
        name = el.get(f'{{{A}}}name')
        if name and name.startswith('.'):
            el.set(f'{{{A}}}name', 'com.nobi.nobiremote' + name)
# Strip tools:* attributes (aapt2 does not need merger directives).
for el in mroot.iter():
    for k in list(el.attrib):
        if k.startswith(f'{{{T}}}'):
            del el.attrib[k]
main.write(out, encoding='utf-8', xml_declaration=True)
PY
}

build_variant() {
    local variant="$1" package="$2" out_name="$3" version_code="$4" version_name="$5"
    local work="$PROJECT_DIR/app/build/manual-$variant"
    local out_apk="$PROJECT_DIR/$out_name"
    rm -rf "$work"
    mkdir -p "$work/compiled" "$work/gen" "$work/classes" "$work/dex"

    echo "== [$variant] aapt2 compile =="
    "$BUILD_TOOLS/aapt2" compile --dir "$PROJECT_DIR/app/src/main/res" \
        -o "$work/compiled/res.zip"

    echo "== [$variant] aapt2 link =="
    merge_manifest "$variant" "$package" "$work/AndroidManifest.xml"
    "$BUILD_TOOLS/aapt2" link \
        -I "$ANDROID_JAR" \
        --manifest "$work/AndroidManifest.xml" \
        --java "$work/gen" \
        --custom-package com.nobi.nobiremote \
        --min-sdk-version 24 \
        --target-sdk-version 35 \
        --version-code "$version_code" \
        --version-name "$version_name" \
        -o "$work/unsigned.apk" \
        "$work/compiled/res.zip"

    echo "== [$variant] javac =="
    find "$PROJECT_DIR/app/src/main/java" "$PROJECT_DIR/app/src/$variant/java" \
        "$work/gen" -name '*.java' > "$work/sources.txt"
    "$JAVA_HOME/bin/javac" -encoding UTF-8 -source 17 -target 17 \
        -cp "$ANDROID_JAR" -d "$work/classes" @"$work/sources.txt"

    echo "== [$variant] d8 =="
    find "$work/classes" -name '*.class' > "$work/classes.txt"
    "$BUILD_TOOLS/d8" --lib "$ANDROID_JAR" --min-api 24 \
        --output "$work/dex" @"$work/classes.txt"

    echo "== [$variant] package + sign (fixed NobiRemote key) =="
    cp "$work/unsigned.apk" "$work/with-dex.apk"
    (cd "$work/dex" && zip -q "$work/with-dex.apk" classes.dex)
    "$BUILD_TOOLS/zipalign" -p -f 4 "$work/with-dex.apk" "$work/aligned.apk"
    "$BUILD_TOOLS/apksigner" sign \
        --ks "$SIGNING_DIR/nobiremote.p12" \
        --ks-type PKCS12 \
        --ks-key-alias nobiremote \
        --ks-pass "file:$SIGNING_DIR/nobiremote.p12.pass.txt" \
        --out "$out_apk" \
        "$work/aligned.apk"

    echo "== [$variant] verify =="
    "$BUILD_TOOLS/apksigner" verify --print-certs "$out_apk" | head -2
    "$BUILD_TOOLS/aapt2" dump badging "$out_apk" | awk 'NR <= 5'
    ls -l "$out_apk"
    sha256sum "$out_apk"
    echo "APK: $out_apk"
}

build_variant admin  com.nobi.nobiremote.admin  NobiRemote-Admin-v1.5.apk 5 1.5
build_variant plugin com.nobi.nobiremote.plugin NobiRemote-Plugin-v1.5.apk 6 1.5
