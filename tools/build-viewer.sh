#!/usr/bin/env bash
# Compile Android's Vulkan presenter. The system supplies the Vulkan loader.
set -euo pipefail
out=${1:?Expected an output directory}
ndk=${POCKET_NDK:-${ANDROID_HOME:?Set ANDROID_HOME}/ndk/28.2.13676358}
bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
for abi in arm64-v8a x86_64; do
    case "$abi" in
        arm64-v8a) target=aarch64-linux-android ;;
        x86_64) target=x86_64-linux-android ;;
        armeabi-v7a) target=armv7a-linux-androideabi ;;
        x86) target=i686-linux-android ;;
    esac
    mkdir -p "$out/$abi"
    "$bin/${target}31-clang" \
        -std=c11 -O3 -Wall -Wextra -Werror -fvisibility=hidden -fPIC -shared \
        -Wl,-z,max-page-size=16384 -Wl,--no-undefined -Wl,-z,relro,-z,now \
        -Wl,-soname,libpocketdisplay.so -Wl,--strip-all \
        app/src/main/cpp/display.c -o "$out/$abi/libpocketdisplay.so" -landroid -ljnigraphics -lvulkan
    "$bin/${target}31-clang" -std=c11 -O2 -Wall -Wextra -Werror -fPIE -pie \
        -Wl,-z,max-page-size=16384 -Wl,-z,relro,-z,now \
        app/src/main/cpp/engine.c -o "$out/$abi/libptlaunch.so"
done
