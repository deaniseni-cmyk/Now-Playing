#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
SDK="$HOME/workspace/nowplaying/sdk"
BT="$SDK/build-tools/34.0.0"
AJ="$SDK/platforms/android-33/android.jar"
OUT="$HOME/workspace/your_files/NowPlaying-1.7-beta.apk"

rm -rf build
mkdir -p build/gen build/classes build/dex "$HOME/workspace/your_files"

"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/unsigned.apk -I "$AJ" \
  --manifest AndroidManifest.xml -A assets --java build/gen \
  --min-sdk-version 21 --target-sdk-version 33 build/res.zip

find src build/gen -name '*.java' > build/sources.txt
javac -encoding UTF-8 -source 8 -target 8 -cp "$AJ" -d build/classes @build/sources.txt
find build/classes -name '*.class' > build/classes.txt
"$BT/d8" --lib "$AJ" --min-api 21 --output build/dex @build/classes.txt
(cd build/dex && zip -q ../unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk

if [ ! -f signing-password.txt ]; then
  python3 -c "import secrets; print(secrets.token_urlsafe(24))" > signing-password.txt
  chmod 600 signing-password.txt
fi
if [ ! -f nowplaying.keystore ]; then
  keytool -genkeypair -keystore nowplaying.keystore -alias nowplaying \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$(cat signing-password.txt)" -keypass "$(cat signing-password.txt)" \
    -dname "CN=Now Playing, O=Dean" >/dev/null 2>&1
  chmod 600 nowplaying.keystore
fi

"$BT/apksigner" sign --ks nowplaying.keystore --ks-key-alias nowplaying \
  --ks-pass "pass:$(cat signing-password.txt)" --key-pass "pass:$(cat signing-password.txt)" \
  --out "$OUT" build/aligned.apk
"$BT/apksigner" verify --verbose "$OUT"
"$BT/aapt2" dump badging "$OUT" | grep -E "^(package|sdkVersion|targetSdkVersion|application-label:)"
ls -lh "$OUT"
