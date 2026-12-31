#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
out=${1:?Output bundle directory}
mkdir -p "$out"; out=$(realpath "$out")
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
for arch in aarch64 x86_64; do
    abi=$arch; [[ $arch != aarch64 ]] || abi=arm64-v8a
    python3 "$root/tools/native/probe-packages.py" "$work/$arch" "$arch"
    python3 "$root/tools/native/bundle.py" "$work/$arch" "$out/lib/$abi" "$out/assets-$abi"
done
# Firmware from the two builds must match byte-for-byte.
for name in edk2-aarch64-code.fd edk2-arm-vars.fd; do
    cmp "$out/assets-arm64-v8a/$name" "$out/assets-x86_64/$name"
done
mkdir -p "$out/assets"
cp -a "$out/assets-arm64-v8a/." "$out/assets/"
mkdir -p "$out/assets/provenance/x86_64"
cp "$out/assets-x86_64/"{package-lock.json,InRelease,source-owners.json} "$out/assets/provenance/x86_64/"
