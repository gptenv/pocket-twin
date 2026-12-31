#!/usr/bin/env bash
set -euo pipefail
sdk=${ANDROID_HOME:?}
bt="$sdk/build-tools/36.0.0"
android="$sdk/platforms/android-36/android.jar"
out=${1:?Directory}
mkdir -p "$out/classes" "$out/dex"
# Recompile the app class signatures for the instrumentation, without including
# target classes in the test APK. Android loads the installed target code.
"$bt/aapt2" compile --dir app/src/main/res -o "$out/res.zip"
"$bt/aapt2" link -I "$android" --manifest app/src/main/AndroidManifest.xml --java "$out/generated" -o "$out/res.apk" "$out/res.zip"
find app/src/main/java "$out/generated" -name '*.java' -print0 | xargs -0 javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$android" -classpath "$bt/core-lambda-stubs.jar" -d "$out/classes"
mkdir -p "$out/test"
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$android" -classpath "$bt/core-lambda-stubs.jar:$out/classes" -d "$out/test" tools/native/test/NativeSmoke.java
jar cf "$out/test.jar" -C "$out/test" .
"$bt/d8" --debug --min-api 31 --lib "$android" --output "$out/dex" "$out/test.jar"
"$bt/aapt2" link -I "$android" --manifest tools/native/test/AndroidManifest.xml -o "$out/test-raw.apk"
(cd "$out/dex" && zip -q "$out/test-raw.apk" classes.dex)
"$bt/zipalign" -f 4 "$out/test-raw.apk" "$out/test-aligned.apk"
export DEBUG_PASS=android
"$bt/apksigner" sign --ks build/debug.p12 --ks-key-alias androiddebugkey --ks-pass env:DEBUG_PASS --key-pass env:DEBUG_PASS --out "$out/test.apk" "$out/test-aligned.apk"
