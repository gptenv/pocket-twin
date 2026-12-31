#!/usr/bin/env bash
# Boot a real disposable Linux kernel and observe evdev; no Android accounts or downloads.
set -euo pipefail
cd "$(dirname "$0")/../.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
kernel=$(find /boot -maxdepth 1 -name 'vmlinuz-*-generic' | sort -V | tail -1)
: "${kernel:?Install linux-image-generic first}"
version=${kernel#/boot/vmlinuz-}
sudo cp "$kernel" "$tmp/kernel"
sudo chmod 644 "$tmp/kernel"
root="$tmp/initrd"
mkdir -p "$root"/{bin,dev,proc,sys,modules}
cp "$(command -v busybox)" "$root/bin/busybox"
cc -static -O2 -Wall -Wextra -Werror tools/ci/guest-input.c -o "$root/bin/probe"
cat > "$root/init" <<'INIT'
#!/bin/busybox sh
/bin/busybox mount -t devtmpfs devtmpfs /dev
/bin/busybox mount -t proc proc /proc
/bin/busybox mount -t sysfs sysfs /sys
/bin/busybox sh /modules/load
/bin/probe
/bin/busybox poweroff -f
INIT
chmod +x "$root/init"
# Generate an ordered, minimal module load list. Modules already built into
# the selected kernel do not need to be copied.
touch "$root/modules/load"
declare -A copied
for module in evdev virtio_pci virtio_input uhci_hcd ehci_pci xhci_pci usbhid hid_generic atkbd i8042; do
    deps=$(modprobe -S "$version" --show-depends "$module") || {
        echo "Could not find kernel module $module; checking whether other modules suffice"
        continue
    }
    while read -r kind source extra; do
        [[ "$kind" == insmod ]] || continue
        [[ -v copied["$source"] ]] && continue
        copied["$source"]=1
        name=$(basename "$source"); name=${name%.zst}; name=${name%.xz}; name=${name%.gz}
        case "$source" in
            *.zst) zstd -q -d -c "$source" > "$root/modules/$name";;
            *.xz) xz -d -c "$source" > "$root/modules/$name";;
            *.gz) gzip -d -c "$source" > "$root/modules/$name";;
            *) cp "$source" "$root/modules/$name";;
        esac
        printf '/bin/busybox insmod /modules/%s || echo "module %s failed"\n' "$name" "$name" >> "$root/modules/load"
    done <<< "$deps"
done
(cd "$root" && find . -print0 | cpio --null -o --format=newc 2>/dev/null | gzip -1 > "$tmp/initrd.gz")
python3 tools/ci/guest-input.py "$tmp/kernel" "$tmp/initrd.gz"
