#!/usr/bin/env bash
# Build on Linux with a JDK and the official Android SDK, without remote build plugins.
set -euo pipefail
cd "$(dirname "$0")/.."
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
: "${sdk:?Set ANDROID_HOME to the Android SDK directory}"
bt="$sdk/build-tools/36.0.0"
android="$sdk/platforms/android-36/android.jar"
version=${VERSION_CODE:-1}
[[ $version =~ ^[1-9][0-9]{0,8}$ ]] || { echo 'Invalid VERSION_CODE' >&2; exit 1; }
src=app/src/main
mkdir -p out build
temp=$(mktemp -d "$PWD/build/apk.XXXXXXXX")
trap 'rm -rf "$temp"' EXIT
bash tools/build-viewer.sh "$temp/lib"
bundle=${POCKET_NATIVE_BUNDLE:?Set POCKET_NATIVE_BUNDLE to the verified native engine bundle}
for abi in arm64-v8a x86_64; do
    test -s "$bundle/lib/$abi/libpt_qemu_system_aarch64.so"
    cp "$bundle/lib/$abi/"*.so "$temp/lib/$abi/"
done
mkdir -p "$temp/assets/native-firmware"
cp -a "$bundle/assets/." "$temp/assets/native-firmware/"
# Do not ship the historical Termux/Python control runtime in the native app.

"$bt/aapt2" compile --dir "$src/res" -o "$temp/res.zip"

sign() {
    local input=$1 dest=$2 path=$3 alias=$4 pass=$5
    "$bt/apksigner" sign --ks "$path" --ks-key-alias "$alias" \
        --ks-pass "env:$pass" --key-pass "env:$pass" --v4-signing-enabled false \
        --out "$dest" "$input"
    "$bt/apksigner" verify --verbose --print-certs "$dest"
}

assemble() {
    local variant=$1 dir="$temp/$1" dest
    local -a flags=()
    mkdir -p "$dir"/{generated,classes,dex}
    if [[ $variant == debug ]]; then
        flags+=(--debug-mode --rename-manifest-package org.gptenv.pockettwin.debug)
    fi
    "$bt/aapt2" link -I "$android" --manifest "$src/AndroidManifest.xml" -A "$temp/assets" \
        --version-code "$version" --version-name "0.3.$version" --replace-version \
        --java "$dir/generated" -o "$dir/raw.apk" "${flags[@]}" "$temp/res.zip"
    find "$src/java" "$dir/generated" -name '*.java' ! -name LaunchResult.java ! -name LaunchMessage.java -print0 | \
        xargs -0 javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$android" \
            -classpath "$bt/core-lambda-stubs.jar" -d "$dir/classes"
    jar cf "$dir/code.jar" -C "$dir/classes" .
    "$bt/d8" "--$variant" --min-api 31 --lib "$android" --output "$dir/dex" "$dir/code.jar"
    python3 - "$dir" <<'PY'
import pathlib, sys, zipfile
base = pathlib.Path(sys.argv[1])
with zipfile.ZipFile(base / 'raw.apk', 'a', compression=zipfile.ZIP_DEFLATED) as apk:
    for path in sorted((base / 'dex').glob('classes*.dex')):
        apk.write(path, path.name)
    for path in sorted((base.parent / 'lib').glob('*/*.so')):
        apk.write(path, path.relative_to(base.parent).as_posix(), compress_type=zipfile.ZIP_DEFLATED)
PY
    "$bt/zipalign" -P 16 -f 4 "$dir/raw.apk" "$dir/aligned.apk"
    if [[ $variant == debug ]]; then
        export DEBUG_PASS=android
        if [[ ! -e build/debug.p12 ]]; then
            keytool -genkeypair -noprompt -storetype PKCS12 -keystore build/debug.p12 \
                -storepass:env DEBUG_PASS -alias androiddebugkey -keyalg RSA -keysize 2048 \
                -validity 10000 -dname 'CN=Pocket Twin Debug'
        fi
        dest=out/pocket-twin-debug.apk
        sign "$dir/aligned.apk" "$dest" build/debug.p12 androiddebugkey DEBUG_PASS
    elif [[ -n ${POCKET_KEYSTORE:-} || -n ${POCKET_KEY_PASSWORD:-} ]]; then
        : "${POCKET_KEYSTORE:?Set POCKET_KEYSTORE to the keystore file}"
        : "${POCKET_KEY_PASSWORD:?Missing keystore password}"
        dest=out/pocket-twin-release.apk
        sign "$dir/aligned.apk" "$dest" "$POCKET_KEYSTORE" pockettwin POCKET_KEY_PASSWORD
    else
        dest=out/pocket-twin-release-unsigned.apk
        cp "$dir/aligned.apk" "$dest"
        echo 'No production key supplied. Release APK is unsigned and cannot be installed yet.'
    fi
    "$bt/zipalign" -c -P 16 4 "$dest"
    (cd out && sha256sum "$(basename "$dest")" > "$(basename "$dest").sha256")
    echo "Built $dest"
}

case "${1:-both}" in
    debug) assemble debug ;;
    release) assemble release ;;
    both) assemble debug; assemble release ;;
    *) echo 'Usage: bash tools/build.sh [debug|release|both]' >&2; exit 2 ;;
esac
