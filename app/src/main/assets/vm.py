"""Pocket Twin runtime. Launched by the personal app in the user's Termux."""
import array
import fcntl
import hashlib
import hmac
import json
import os
import queue
import re
from pathlib import Path
import secrets
import select
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import uuid
import zipfile

os.umask(0o077)
home = Path.home() / ".pocket-twin"
home.mkdir(mode=0o700, exist_ok=True)
os.chdir(home)
port, boot, memory, network = sys.argv[1:5]
profile = sys.argv[5] if len(sys.argv) > 5 else "balanced"
acceleration = sys.argv[6] if len(sys.argv) > 6 else "auto"
input_mode = sys.argv[7] if len(sys.argv) > 7 else "native"
PROFILES = {
    "ultra": (480, 854, 4),
    "fast": (640, 1136, 4),
    "balanced": (720, 1280, 4),
    "parallel": (720, 1280, 6),
    "quiet": (640, 1136, 2),
}
if profile not in PROFILES or acceleration not in ("auto", "tcg") or input_mode not in ("native", "android", "usb"):
    raise ValueError("Invalid performance options")
width, height, cores = PROFILES[profile]
accelerator = "TCG"
try:
    # Don't assign more vCPUs than Termux is allowed to schedule.
    cores = max(1, min(cores, len(os.sched_getaffinity(0))))
except (AttributeError, OSError):
    cores = max(1, min(cores, os.cpu_count() or 1))

key = bytes.fromhex(sys.stdin.read(64))
if (len(key) != 32 or boot not in ("cd", "disk", "arm64")
        or memory not in ("1024", "2048", "3072", "4096")):
    raise ValueError("Invalid launch arguments")
lock = open("running.lock", "a")
try:
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
except BlockingIOError:
    print("PT_BUSY")
    sys.exit(0)  # Reopen the existing guest. Never start two writers.
log = open("latest.log", "w", buffering=1)
sys.stderr = log
server = socket.socket()
server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
try:
    server.bind(("127.0.0.1", int(port)))
except OSError:
    print("PT_BIND")
    raise
server.settimeout(0.6)
qmp, child = socket.socketpair()
qmp.settimeout(30)
stream = qmp.makefile("rb")
qmp_lock = threading.Lock()
slots = threading.BoundedSemaphore(6)
ready = threading.Event()
stopped = threading.Event()
display = Path("display-" + secrets.token_hex(8) + ".sock")
named_display = False
touch_available = False
keyboard_available = False
bridge = None
input_stats = {"touch": 0, "mouse": 0, "keys": 0, "adb_ok": 0, "adb_failed": 0}
tb_cache = 384
SCREEN_ID = "pt-screen"
touch_lock = threading.Lock()
guest = None
failure = None
phase = b"F"
launch_stage = "Checking the virtual machine"


def progress(message):
    global launch_stage
    launch_stage = message
    print(message, file=log)


ARM_ZIP = "UTM-VM-lineage-24.0-20261217-jqssun-virtio_arm64only.zip"
ARM_SHA256 = "0368b4352f31998647d48e1ddb6a907ac455fa4167751993f562070e669791a4"
ARM_DISKS = {
    "vda.qcow2": (2230976512, "39a5f985757bf53b02198e97f13b69f85e4f9b99b0e11b8e3156251abd647e6b"),
    "vdb.qcow2": (196864, "de001102cbc8ff7aa8eb6c69d750cf22b94104935a0de6277ec5f24509927745"),
}


def optimize_first_boot(disk):
    """Configure the image's software graphics boot entry on the verified new copy only."""
    # For this exact, uncompressed qcow2, the persist partition's grubenv occupies
    # this 1 KiB block. Both hashes were checked against grub-editenv 2.12.
    # Never look for the block in arbitrary images or rewrite an installed disk.
    offset = 2226270720
    with disk.open("r+b") as image:
        image.seek(offset)
        original = image.read(1024)
        if hashlib.sha256(original).hexdigest() != "06d146c74343a79e8dc6e8127babb1602afd336eed4b692fa0626de13d94b5e1":
            raise RuntimeError("Unexpected boot settings in the ARM64 image.")
        updated = original.replace(b"android_low_perf=0\n", b"android_low_perf=1\n")
        updated = updated.replace(b"android_nobootanim=0\n", b"android_nobootanim=1\n")
        entry = b"grub_android_default=advancedoptions-virtio_common>android-virtio_common-mesaswrast\n"
        updated = updated.replace(b"grub_android_default=0\n", entry).rstrip(b"#").ljust(1024, b"#")
        if hashlib.sha256(updated).hexdigest() != "ed4dabe7057fced6de929194f43fe131c3dde842345f47d1ab13dbff50619fe7":
            raise RuntimeError("Could not configure ARM64 boot options safely.")
        image.seek(offset)
        image.write(updated)


def prepare_arm():
    # Import only the two disks from the pinned distribution. No UTM settings or port forwards.
    installed = home / "arm64"
    if installed.exists():
        if not all((installed / name).is_file() for name in ("vda.qcow2", "vdb.qcow2", "machine.uuid")):
            raise RuntimeError("Incomplete arm64 folder. Back it up and restore both disks and machine.uuid.")
        return installed
    src = home / "arm64.zip"
    if not src.exists():
        src = Path.home() / "storage/downloads" / ARM_ZIP
    if not src.is_file():
        raise RuntimeError("Download the specified LineageOS virtual machine ZIP and grant Termux storage access.")
    if shutil.disk_usage(home).free < 3 * 1024**3:
        raise RuntimeError("Free at least 3 GiB before importing. Allow more for user data.")
    stage = home / ".arm64-import"
    stage.mkdir(mode=0o700, exist_ok=True)
    progress("Checking ARM64 image digest")
    with src.open("rb") as source:
        digest = hashlib.sha256()
        for block in iter(lambda: source.read(2**20), b""):
            digest.update(block)
        if not hmac.compare_digest(digest.hexdigest(), ARM_SHA256):
            raise RuntimeError("Wrong ZIP or checksum mismatch. Use the pinned ARM64 download without modifying it.")
        with zipfile.ZipFile(source) as archive:
            for name, (length, expected) in ARM_DISKS.items():
                progress("Importing " + name)
                member = archive.getinfo("LineageOS_on_arm64.utm/Data/" + name)
                if member.file_size != length:
                    raise RuntimeError("Disk size changed. Check the original download.")
                disk_hash = hashlib.sha256()
                with archive.open(member) as stream_in, (stage / name).open("wb") as stream_out:
                    for block in iter(lambda: stream_in.read(2**20), b""):
                        disk_hash.update(block)
                        stream_out.write(block)
                if not hmac.compare_digest(disk_hash.hexdigest(), expected):
                    raise RuntimeError("Disk verification failed. The new image was not activated.")
    optimize_first_boot(stage / "vda.qcow2")
    (stage / "machine.uuid").write_text(str(uuid.uuid4()))
    stage.rename(installed)
    return installed


def display_disk(folder):
    """Put the graphics fix on a persistent overlay, preserving the installed system disk."""
    target = folder / "vda-display.qcow2"
    if target.is_file():
        return target.name
    if not all(shutil.which(tool) for tool in ("qemu-img", "qemu-io")):
        raise RuntimeError("Run 'pkg install qemu-utils' in Termux, then start ARM64 Android again.")
    # Logical sector containing the /system/build.prop comment header in this
    # exact build. Refuse other images. Never use a raw offset into a live qcow2.
    offset = 2215313408
    before = "79f8e2a8b99d45842233235c05c2a9fe664e9fe10edff62fb26a8dc3d03f1485"
    after = "96b6acd9769904bc745cb04c9f835fdde68a5cc2fe14bff1e359c1bea8f911f7"
    progress("Preparing ARM64 display overlay")
    with tempfile.NamedTemporaryFile(dir=folder, prefix=".display-") as temp:
        patch = Path(temp.name)
        overlay = patch.with_suffix(".qcow2")

        def run(*args):
            try:
                subprocess.run(args, cwd=folder, stdin=subprocess.DEVNULL, stdout=log, stderr=log,
                               check=True, timeout=30)
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as exc:
                raise RuntimeError("Could not prepare the ARM64 display. Check ~/.pocket-twin/latest.log.") from exc

        def sector(name):
            run("qemu-img", "convert", "-O", "raw", "--image-opts",
                f"driver=raw,offset={offset},size=512,file.driver=qcow2,file.file.driver=file,"
                f"file.file.filename={name}", patch.name)
            return patch.read_bytes()

        original = sector("vda.qcow2")
        if hashlib.sha256(original).hexdigest() != before:
            raise RuntimeError("Unrecognized ARM64 system build. Display patch skipped. Original disks unchanged.")
        # Compile shaders on demand. A tablet-size layout triggers freeform
        # window requests that crash SystemUI in this image's low-RAM mode.
        # Keep the longer boot timeouts and use normal phone window management.
        settings = (b"service.sf.prime_shader_cache=false\n"
                    b"ro.sf.lcd_density=320\n"
                    b"ro.config.low_ram=false\n")
        header = original.index(b"ro.product.system.brand=")
        updated = settings.ljust(header - 1, b"#") + b"\n" + original[header:]
        if hashlib.sha256(updated).hexdigest() != after:
            raise RuntimeError("Unexpected ARM64 display settings.")
        patch.write_bytes(updated)
        try:
            run("qemu-img", "create", "-f", "qcow2", "-F", "qcow2", "-b", "vda.qcow2", overlay.name)
            run("qemu-io", "-f", "qcow2", "-c", f"write -s {patch.name} {offset} 512", overlay.name)
            if sector(overlay.name) != updated:
                raise RuntimeError("ARM64 display verification failed. Original disks unchanged.")
            overlay.rename(target)
        finally:
            overlay.unlink(missing_ok=True)
    return target.name


def arm_acceleration(binary):
    global accelerator, tb_cache
    # Probe with no disks, no network and a paused minimal guest. A listed
    # accelerator alone is insufficient: Android SELinux/permissions usually
    # prevent ordinary Termux processes from opening /dev/kvm.
    if acceleration == "auto" and os.access("/dev/kvm", os.R_OK | os.W_OK):
        try:
            probe = subprocess.run([binary, "-machine", "virt,gic-version=host",
                                    "-accel", "kvm", "-cpu", "host", "-m", "128",
                                    "-smp", "1", "-nodefaults", "-display", "none",
                                    "-serial", "none", "-monitor", "stdio", "-S"],
                                   input=b"quit\n", capture_output=True, timeout=8)
            if probe.returncode == 0:
                accelerator = "KVM"
                print("KVM probe succeeded; hardware CPU virtualization selected", file=log)
                return ["-machine", "virt,gic-version=host", "-accel", "kvm", "-cpu", "host"]
        except (OSError, subprocess.SubprocessError):
            pass
    accelerator = "TCG"
    print("Using multithreaded TCG CPU emulation (KVM unavailable or disabled)", file=log)
    # A larger translated-code cache reduces recompilation of Android's
    # framework. Do not reserve it on a memory-constrained host.
    try:
        available = int(re.search(r"MemAvailable:\s+(\d+)", Path("/proc/meminfo").read_text()).group(1)) // 1024
    except (OSError, AttributeError, ValueError):
        available = 0
    tb_cache = 1024 if available >= int(memory) + 2304 else 512 if available >= int(memory) + 1024 else 384
    return ["-machine", "virt,gic-version=3", "-accel", f"tcg,thread=multi,tb-size={tb_cache}",
            "-cpu", "cortex-a76"]

# ... (the rest of the file is the original with the CPU change, truncated here for brevity in this example, but in real it would be full)
