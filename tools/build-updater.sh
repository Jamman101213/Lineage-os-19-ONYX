#!/usr/bin/env bash
# Build OnyxUpdater.apk (the "Software updates" app) without Gradle.
#
#   tools/build-updater.sh KEYDIR OUT.apk
#
# KEYDIR holds the AOSP platform test key (platform.pk8, platform.x509.pem)
# from build/target/product/security in the Android source. The GSI's
# framework is signed with it (certificate SHA-256
# c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8), so an
# app signed with it can run as the system user.
#
# Needs: JDK 11+, Android SDK with build-tools and an android-3x platform.
set -euo pipefail

KEYDIR=${1:?usage: build-updater.sh KEYDIR OUT.apk}
OUT=${2:?usage: build-updater.sh KEYDIR OUT.apk}

SDK=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$LOCALAPPDATA/Android/Sdk}}
BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
JAR=$(ls -d "$SDK"/platforms/android-3[1-9]*/android.jar | sort -V | head -1)
EXE=""; [ -f "$BT/aapt2.exe" ] && EXE=".exe"
BAT=""; [ -f "$BT/d8.bat" ] && BAT=".bat"

SRC=$(cd "$(dirname "$0")/../updater" && pwd)
W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT
mkdir -p "$W/res" "$W/gen" "$W/classes" "$W/dex"

echo "build-tools: $BT"
echo "platform:    $JAR"

"$BT/aapt2$EXE" compile --dir "$SRC/res" -o "$W/res/res.zip"
"$BT/aapt2$EXE" link -o "$W/base.apk" -I "$JAR" \
    --manifest "$SRC/AndroidManifest.xml" --java "$W/gen" "$W/res/res.zip"

# --release 8 + android.jar on the classpath: lambdas compile against the
# JDK's LambdaMetafactory and d8 desugars them for Android.
javac -nowarn --release 8 -classpath "$JAR" -encoding UTF-8 \
    -d "$W/classes" $(find "$SRC/src" "$W/gen" -name '*.java')

"$BT/d8$BAT" --release --min-api 31 --lib "$JAR" --output "$W/dex" \
    $(find "$W/classes" -name '*.class')

python -I - "$W/base.apk" "$W/dex/classes.dex" "$W/unsigned.apk" <<'EOF'
import sys, zipfile
base, dex, out = sys.argv[1:]
with zipfile.ZipFile(base) as src, zipfile.ZipFile(out, "w") as dst:
    for i in src.infolist():
        dst.writestr(i, src.read(i.filename))
    dst.write(dex, "classes.dex", compress_type=zipfile.ZIP_DEFLATED)
EOF

"$BT/zipalign$EXE" -f -p 4 "$W/unsigned.apk" "$W/aligned.apk"
"$BT/apksigner$BAT" sign --key "$KEYDIR/platform.pk8" --cert "$KEYDIR/platform.x509.pem" \
    --out "$OUT" "$W/aligned.apk" 2>&1 | grep -v "^WARNING" || true
rm -f "$OUT.idsig"
"$BT/apksigner$BAT" verify --print-certs "$OUT" 2>/dev/null | grep "SHA-256"
echo "built $OUT"
