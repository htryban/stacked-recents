#!/bin/sh
# Builds the LSPosed module APK. No Gradle: JDK 17+, aapt2, d8, zipalign, apksigner.
#   ANDROID_JAR  platform android.jar for javac/d8 (API 34+)
#   AAPT_JAR     android.jar for aapt2 linking (older aapt2 can't parse newer resource tables)
#   D8_JAR       d8.jar from build-tools
#   KEYSTORE     signing key (generated on first build); keep it, updates must use the same key
set -eu
cd "$(dirname "$0")"
ANDROID_JAR=${ANDROID_JAR:-/opt/android-sdk/android-36/android.jar}
AAPT_JAR=${AAPT_JAR:-/opt/android-sdk/android-11/android.jar}
D8_JAR=${D8_JAR:-/opt/android-sdk/android-16/lib/d8.jar}
KEYSTORE=${KEYSTORE:-$HOME/.android/freeformunlock.jks}
OUT=build
rm -rf "$OUT"; mkdir -p "$OUT/stubs" "$OUT/classes" "$OUT/dex" "$OUT/gen"
if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android -alias key \
        -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Stacked Recents" >/dev/null 2>&1
fi
aapt2 compile --dir app/res -o "$OUT/app-res.zip"
aapt2 link -I "$AAPT_JAR" --manifest app/AndroidManifest.xml --java "$OUT/gen" -o "$OUT/app.apk" "$OUT/app-res.zip"
javac -nowarn --release 17 -cp "$ANDROID_JAR" -d "$OUT/stubs" $(find app/stubs app/libxposed-api -name '*.java')
javac -Xlint:-options --release 17 -cp "$ANDROID_JAR:$OUT/stubs" -d "$OUT/classes" \
    $(find app/src "$OUT/gen" -name '*.java')
java -cp "$D8_JAR" com.android.tools.r8.D8 --release --min-api 34 --lib "$ANDROID_JAR" --classpath "$OUT/stubs" \
    --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
(cd "$OUT/dex" && zip -q ../app.apk classes.dex)
(cd app/meta && zip -qr ../../"$OUT"/app.apk META-INF)
zipalign -f -p 4 "$OUT/app.apk" "$OUT/aligned.apk"
apksigner sign --ks "$KEYSTORE" --ks-pass pass:android --ks-key-alias key --v4-signing-enabled false \
    --out "$OUT/StackedRecents.apk" "$OUT/aligned.apk"
echo "Built $OUT/StackedRecents.apk"
