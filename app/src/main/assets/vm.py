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
    # Keep the virtual panel at the known phone geometry during boot.
    # Ultra can request a smaller logical display once the framework is ready.
    "ultra": (720, 1280, 4),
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
boot_origin = time.monotonic()
PHASE_LABELS = {b"F": "firmware", b"K": "kernel", b"I": "Android init", b"A": "APEX",
                b"Z": "Android runtime", b"G": "display service", b"C": "app preparation",
                b"U": "UI resources", b"R": "runtime restarted", b"D": "boot complete",
                b"P": "kernel panic"}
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
    # Keep the 0.3.6 cache budget for Balanced and Battery. Android can
    # kill the Termux process even when /proc/meminfo looks generous.
    tb_cache = 512 if profile in ("fast", "parallel", "ultra") and available >= int(memory) + 1536 else 384
    # EDK2 2025.11 can loop on the first instruction after switching
    # address sizes with QEMU's "max" CPU (tianocore/edk2#11962).
    # A76 keeps the firmware on the 48-bit path and supports ARMv8.2.
    print("ARM64 CPU: cortex-a76, TCG cache %d MiB" % tb_cache, file=log)
    return ["-machine", "virt,gic-version=3", "-accel", f"tcg,thread=multi,tb-size={tb_cache}",
            "-cpu", "cortex-a76"]


def arm_args():
    global bridge
    binary = shutil.which("qemu-system-aarch64")
    if not binary:
        raise RuntimeError("Install qemu-system-aarch64-headless and qemu-common in Termux.")
    firmware = Path(os.environ.get("PREFIX", sys.prefix)) / "share/qemu"
    code, template = firmware / "edk2-aarch64-code.fd", firmware / "edk2-arm-vars.fd"
    if not (code.is_file() and template.is_file()):
        # Debian/Ubuntu name the same class of AArch64 UEFI images AAVMF.
        code = Path("/usr/share/AAVMF/AAVMF_CODE.fd")
        template = code.with_name("AAVMF_VARS.fd")
    if not (code.is_file() and template.is_file()):
        raise RuntimeError("Missing AArch64 UEFI firmware. Install the qemu-common package in Termux.")
    folder = prepare_arm()
    system = display_disk(folder)
    variables = folder / "vars.fd"
    if not variables.exists():
        temp = folder / "vars.fd.new"
        shutil.copyfile(template, temp)
        temp.replace(variables)
    identity = uuid.UUID((folder / "machine.uuid").read_text().strip())
    net = "user,id=ptnet"
    nic = "virtio-net-pci,netdev=ptnet,romfile=,mac=52:54:00:" + identity.bytes[-3:].hex(":")
    engine = arm_acceleration(binary)
    if input_mode == "android":
        bridge = AndroidInput(binary, folder)
        if bridge.supported:
            # ADB stays on a private Unix socket even when Internet is disabled.
            net += (",restrict=on" if network == "off" else "") + ",hostfwd=unix:" + bridge.forward_path + "-:5555"
    print(f"ARM64 {profile} {width}x{height}, {cores} vCPU, {memory} MiB, {accelerator}, "
          f"input={input_mode}, internet={network}", file=log)
    return [binary, "-name", "PocketTwinArm", *engine,
            "-smp", str(cores), "-m", memory, "-uuid", str(identity),
            "-object", "iothread,id=pt-disk",
            "-drive", f"if=pflash,format=raw,readonly=on,file={code}",
            "-drive", "if=pflash,format=raw,file=arm64/vars.fd",
            "-drive", f"if=none,id=a,file=arm64/{system},format=qcow2,cache=writeback,aio=threads",
            "-device", "virtio-blk-pci,drive=a,bootindex=1,iothread=pt-disk",
            "-drive", "if=none,id=b,file=arm64/vdb.qcow2,format=qcow2,cache=writeback,aio=threads",
            "-device", "virtio-blk-pci,drive=b,iothread=pt-disk",
            "-device", f"virtio-gpu-pci,id=pt-screen,xres={width},yres={height}", "-device", "virtio-rng-pci",
            "-device", "qemu-xhci", "-device", "usb-kbd", "-device", "usb-tablet",
            *([] if input_mode == "native" else ["-device", "usb-mouse"]),
            *(["-netdev", net, "-device", nic] if network == "on" or (bridge and bridge.supported) else ["-nic", "none"])]


def x86_args():
    binary = shutil.which("qemu-system-x86_64")
    if not binary:
        raise RuntimeError("Install qemu-system-x86-64-headless in Termux.")
    if boot == "cd" and not Path("android.iso").is_file():
        raise RuntimeError("Copy an Android x86-64 ISO to ~/.pocket-twin/android.iso in Termux.")
    drive = Path("android.img")
    if not drive.exists():
        if boot != "cd":
            raise RuntimeError("No disk yet. Boot the installer first.")
        with drive.open("xb") as raw:
            raw.truncate(16 * 1024**3)
    identity = Path("machine.uuid")
    if not identity.exists():
        identity.write_text(str(uuid.uuid4()))
    machine_id = uuid.UUID(identity.read_text().strip())
    net = "user,model=e1000,mac=52:54:00:" + machine_id.bytes[-3:].hex(":")
    # The guest sees a virtual IDE disk and an optional read-only CD. No host devices or shares.
    args = [binary, "-name", "PocketTwin", "-machine", "pc,accel=tcg", "-cpu", "max",
            "-smp", "2", "-m", memory, "-uuid", str(machine_id),
            "-vga", "none", "-device", "VGA,id=pt-screen", "-usb", "-device", "usb-tablet",
            "-drive", "file=android.img,format=raw,if=ide,index=0",
            "-nic", net if network == "on" else "none"]
    if boot == "cd":
        args.extend(["-cdrom", "android.iso", "-boot", "order=c,once=d"])
    else:
        args.extend(["-boot", "order=c"])
    return args


def watch_boot(channel):
    """Translate a few Android init markers to status codes. Do not retain guest output."""
    global phase
    with channel, channel.makefile("rb") as console:
        for line in iter(lambda: console.readline(4096), b""):
            old = phase
            if b"Kernel panic - not syncing" in line:
                phase = b"P"
            elif b"Linux version " in line or b"Kernel command line:" in line:
                phase = b"K"
            elif b"init: init first stage started" in line or b"init: Parsing file /system/" in line:
                phase = b"I"
            elif b"apexd: Decompressing/system/apex/" in line and phase == b"I":
                phase = b"A"
            elif b"init: starting service 'zygote'" in line:
                phase = b"Z"
            elif b"init: starting service 'surfaceflinger'" in line and phase == b"Z":
                phase = b"G"
            elif b"init: starting service 'artd'" in line and phase in (b"G", b"Z"):
                phase = b"C"
            elif b"init: starting service 'idmap2d'" in line and phase in (b"G", b"C"):
                phase = b"U"
            elif b"init: Service 'zygote' (pid" in line:
                phase = b"R"
            elif b"sys.boot_completed=1" in line and b"processing action" in line:
                phase = b"D"
            if phase != old:
                print("ARM64 boot +%ds: %s" % (time.monotonic() - boot_origin, PHASE_LABELS[phase]), file=log)


def nudge_firmware():
    """If the UEFI menu is waiting, send Enter to accept the default entry."""
    # Give the firmware time to display the menu on slow TCG.
    time.sleep(45)
    for _ in range(3):
        if phase != b"F" or stopped.is_set():
            return
        try:
            with qmp_lock:
                # QEMU qcode for Return/Enter
                execute("input-send-event", {"events": [{"type": "key", "data": {
                    "key": {"type": "qcode", "data": "ret"}, "down": True}}]})
                time.sleep(0.05)
                execute("input-send-event", {"events": [{"type": "key", "data": {
                    "key": {"type": "qcode", "data": "ret"}, "down": False}}]})
            print("Sent Enter to advance UEFI/boot menu", file=log)
        except Exception as error:
            print("Firmware nudge failed:", error, file=log)
        time.sleep(15)


def start():
    global named_display, touch_available, keyboard_available
    args = arm_args() if boot == "arm64" else x86_args()
    # Older QEMU builds lack the multi-touch PCI device. Retain the USB
    # tablet for firmware menus, mouse use and distributions without its driver.
    try:
        devices = subprocess.run([args[0], "-device", "help"], capture_output=True,
                                 timeout=15, check=True)
        available_devices = devices.stdout + devices.stderr
        touch_available = b'"virtio-multitouch-pci"' in available_devices
        keyboard_available = b'"virtio-keyboard-pci"' in available_devices
    except (OSError, subprocess.SubprocessError):
        touch_available = False
        keyboard_available = False
    if boot == "arm64" and input_mode != "native":
        touch_available = keyboard_available = False
    # Bind the direct input devices to the display. QMP events addressed to
    # this display favor the bound device; unaddressed mouse and compatibility
    # keyboard events use the unbound USB/PS2 devices. This also routes BTN_TOUCH
    # to the correct multitouch device on older QEMU, even after mouse_set.
    if touch_available:
        args.extend(["-device", f"virtio-multitouch-pci,display={SCREEN_ID}"])
        print("Virtual multitouch screen enabled (display-bound)", file=log)
    if keyboard_available:
        args.extend(["-device", f"virtio-keyboard-pci,display={SCREEN_ID}"])
        print("Virtual keyboard enabled (display-bound)", file=log)
    progress("Starting QEMU and waiting for its monitor")
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as probe:
            probe.bind(str(display))
        display.unlink()
        named_display = True
    except OSError:
        # Some restricted hosts allow socketpair() but no named Unix sockets.
        print("Using an anonymous display socket", file=log)
    args.extend(["-chardev", f"socket,id=control,fd={child.fileno()}",
                 "-qmp", "chardev:control", "-vnc", f"unix:{display}" if named_display else "none"])
    descriptors = [child.fileno()]
    if boot == "arm64":
        channel, serial = socket.socketpair()
        descriptors.append(serial.fileno())
        args.extend(["-chardev", f"socket,id=progress,fd={serial.fileno()}",
                     "-serial", "chardev:progress"])
        threading.Thread(target=watch_boot, args=(channel,), daemon=True).start()
    try:
        return subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=log, stderr=log,
                                pass_fds=descriptors)
    finally:
        if boot == "arm64":
            serial.close()


def receive(peer, count):
    buf = bytearray()
    while len(buf) < count:
        block = peer.recv(count - len(buf))
        if not block:
            raise EOFError()
        buf.extend(block)
    return bytes(buf)


def authenticate(peer):
    nonce = secrets.token_bytes(32)
    peer.sendall(nonce)
    request = receive(peer, 33)
    data = nonce + request
    if not hmac.compare_digest(receive(peer, 32), hmac.digest(key, b"client" + data, "sha256")):
        raise EOFError()
    peer.sendall(hmac.digest(key, b"server" + data, "sha256"))
    return request[0:1]


def read_message():
    message = stream.readline(65536)
    if not message:
        raise EOFError()
    return json.loads(message)


def execute(name, arguments=None, connection=None):
    message = (json.dumps({"execute": name, "arguments": arguments or {}}) + "\n").encode()
    if connection is None:
        qmp.sendall(message)
    else:
        fd = array.array("i", [connection.fileno()])
        sent = qmp.sendmsg([message], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, fd)])
        qmp.sendall(message[sent:])
    while True:
        result = read_message()
        if "event" in result:
            continue
        if "error" in result:
            raise RuntimeError(result["error"].get("desc", "QMP request failed"))
        return result["return"]


def respond(peer, message):
    peer.sendall(message.encode("utf-8") + b"\n")


def open_display():
    if named_display:
        screen = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        try:
            screen.settimeout(4)
            screen.connect(str(display))
            return screen
        except OSError:
            screen.close()
            raise
    screen, endpoint = socket.socketpair()
    try:
        with endpoint, qmp_lock:
            execute("getfd", {"fdname": "screen"}, endpoint)
            execute("add_client", {"protocol": "vnc", "fdname": "screen"})
        return screen
    except Exception:
        screen.close()
        raise


def relay_display(peer):
    # No TCP VNC listener or handoff of an Android TCP descriptor to QEMU.
    screen = None
    try:
        screen = open_display()
        screen.settimeout(4)
        greeting = receive(screen, 12)
    except (OSError, EOFError, RuntimeError) as error:
        if screen is not None:
            screen.close()
        print("QEMU display connection failed:", repr(error), file=log)
        respond(peer, "Termux is running but QEMU did not open its display. Tap Reconnect.")
        return
    with screen:
        print("Connected to the QEMU display", file=log)
        peer.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        peer.sendall(b"OK\n" + greeting)
        # No idle timeout on a static screen. Bound individual transfers so a
        # stalled app cannot block power commands or the next viewer.
        peer.settimeout(15)
        screen.settimeout(15)
        while True:
            readable, _, _ = select.select([peer, screen], [], [])
            for source in readable:
                block = source.recv(128 * 1024)
                if not block:
                    return
                (screen if source is peer else peer).sendall(block)


def touch_events(old, new):
    def event(kind, slot, tracking, axis="x", value=0):
        return {"type": "mtt", "data": {"type": kind, "slot": slot,
                "tracking-id": tracking, "axis": axis, "value": value}}
    # QEMU 10.0/10.1's VirtIO MultiTouch advertises EV_KEY BTN_TOUCH.
    # Android interprets contacts as hovering until that bit is pressed.
    # Later QEMU releases no longer advertise mouse buttons on this device;
    # an unmatched touch button on an unbound USB tablet is ignored.
    events = []
    if not old and new:
        events.append({"type": "btn", "data": {"button": "touch", "down": True}})
    events.extend(event("end", slot, -1) for slot in sorted(old.keys() - new.keys()))
    for slot, (x, y) in sorted(new.items()):
        if old.get(slot) == (x, y):
            continue
        events.extend([event("update" if slot in old else "begin", slot, slot),
                       event("data", slot, slot, "x", x),
                       event("data", slot, slot, "y", y)])
    if old and not new:
        events.append({"type": "btn", "data": {"button": "touch", "down": False}})
    return events


# X11 keysyms from the Java keyboard encoder; QMP qcodes are explicit and
# never constructed from arbitrary guest/host strings.
KEY_CODES = {
    **{ord(c): c for c in "abcdefghijklmnopqrstuvwxyz0123456789"},
    **dict(zip(map(ord, "`-=[]\\;',./ "), ("grave_accent", "minus", "equal", "bracket_left",
                 "bracket_right", "backslash", "semicolon", "apostrophe", "comma", "dot", "slash", "spc"))),
    0xff08: "backspace", 0xff09: "tab", 0xff0d: "ret", 0xff1b: "esc",
    0xff50: "home", 0xff51: "left", 0xff52: "up", 0xff53: "right", 0xff54: "down",
    0xff55: "pgup", 0xff56: "pgdn", 0xff57: "end", 0xff63: "insert",
    0xffff: "delete", 0xff13: "pause", 0xff14: "scroll_lock", 0xff61: "print",
    0xff7f: "num_lock", 0xffe1: "shift", 0xffe2: "shift_r", 0xffe3: "ctrl",
    0xffe4: "ctrl_r", 0xffe5: "caps_lock", 0xffe9: "alt", 0xffea: "alt_r",
    0xffeb: "meta_l", 0xffec: "meta_r", 0xff67: "menu",
    **{0xffbe + n: f"f{n+1}" for n in range(12)},
    **{0xffb0 + n: f"kp_{n}" for n in range(10)},
    0xff8d: "kp_enter", 0xffaa: "kp_multiply", 0xffab: "kp_add",
    0xffad: "kp_subtract", 0xffae: "kp_decimal", 0xffaf: "kp_divide",
}


def key_event(code, pressed, bound):
    args = {"events": [{"type": "key", "data": {
            "key": {"type": "qcode", "data": code}, "down": pressed}}]}
    if bound:
        args["device"] = SCREEN_ID
    execute("input-send-event", args)


def send_touch(events):
    # The display binding matters: without it BTN_TOUCH can be delivered to
    # the absolute USB tablet while the MT slot events reach another device.
    execute("input-send-event", {"device": SCREEN_ID, "events": events})


# Android-specific path: send complete gestures to Android's own input
# service, bypassing the virtual HID/evdev device and driver stack entirely.
# No root, no guest authorization changes, no TCP forwarding.
ANDROID_CODES = {
    **{c: c.upper() for c in "abcdefghijklmnopqrstuvwxyz0123456789"},
    **{f"f{i}": f"F{i}" for i in range(1, 13)},
    **{f"kp_{i}": f"NUMPAD_{i}" for i in range(10)},
    **dict(zip(("left", "right", "up", "down", "ret", "backspace", "esc",
        "spc", "space", "tab", "home", "end", "pgup", "pgdn", "delete", "insert",
        "shift", "shift_r", "ctrl", "ctrl_r", "alt", "alt_r", "meta_l", "meta_r",
        "caps_lock", "num_lock", "scroll_lock", "grave_accent", "minus", "equal",
        "bracket_left", "bracket_right", "backslash", "semicolon", "apostrophe",
        "comma", "dot", "slash", "kp_enter", "kp_add", "kp_subtract", "kp_multiply",
        "kp_divide", "kp_decimal", "menu", "print", "pause"),
        ("DPAD_LEFT", "DPAD_RIGHT", "DPAD_UP", "DPAD_DOWN", "ENTER", "DEL", "ESCAPE",
        "SPACE", "SPACE", "TAB", "MOVE_HOME", "MOVE_END", "PAGE_UP", "PAGE_DOWN", "FORWARD_DEL", "INSERT",
        "SHIFT_LEFT", "SHIFT_RIGHT", "CTRL_LEFT", "CTRL_RIGHT", "ALT_LEFT", "ALT_RIGHT", "META_LEFT", "META_RIGHT",
        "CAPS_LOCK", "NUM_LOCK", "SCROLL_LOCK", "GRAVE", "MINUS", "EQUALS",
        "LEFT_BRACKET", "RIGHT_BRACKET", "BACKSLASH", "SEMICOLON", "APOSTROPHE",
        "COMMA", "PERIOD", "SLASH", "NUMPAD_ENTER", "NUMPAD_ADD", "NUMPAD_SUBTRACT", "NUMPAD_MULTIPLY",
        "NUMPAD_DIVIDE", "NUMPAD_DOT", "MENU", "SYSRQ", "BREAK")))
}
MODIFIERS = {"shift", "shift_r", "ctrl", "ctrl_r", "alt", "alt_r", "meta_l", "meta_r"}


class AndroidInput:
    def __init__(self, binary, folder):
        self.adb = shutil.which("adb")
        self.folder = folder
        # QEMU 10.2.1's hostfwd parser treats the first dash as the
        # guest separator and requires an absolute Unix socket path.
        # /proc/self/cwd resolves to our private directory in QEMU, without
        # exposing the dash in ".pocket-twin" to the hostfwd parser.
        self.endpoint = home / "adbguest.sock"
        self.forward_path = "/proc/self/cwd/" + self.endpoint.name
        self.server = home / "adb-server.sock"
        self.target = "localfilesystem:" + str(self.endpoint)
        self.env = {**os.environ, "ADB_SERVER_SOCKET": "localfilesystem:" + str(self.server)}
        self.state = "Install android-tools in Termux and restart" if not self.adb else "Checking private ADB transport"
        self.supported = False
        self.online = False
        self.size = (width, height)
        self.jobs = queue.Queue(maxsize=64)
        self.closed = threading.Event()
        self.threads = []
        if not self.adb:
            return
        for path in (self.endpoint, self.server):
            path.unlink(missing_ok=True)
        try:
            test = subprocess.run([binary, "-machine", "virt", "-cpu", "cortex-a57",
                "-m", "128", "-nodefaults", "-display", "none", "-serial", "none",
                "-netdev", "user,id=ptprobe,restrict=on,hostfwd=unix:" + self.forward_path + "-:5555",
                "-device", "virtio-net-pci,netdev=ptprobe,romfile=",

                "-monitor", "stdio", "-S"], input=b"quit\n", capture_output=True, timeout=8)
            self.supported = test.returncode == 0
            if not self.supported:
                print("Private forwarding probe:", test.stderr.decode(errors="replace")[-1000:], file=log)
        except (OSError, subprocess.SubprocessError):
            pass
        self.endpoint.unlink(missing_ok=True)
        if not self.supported:
            self.state = "Private ADB forwarding probe failed; using USB"
        print("Android input:", self.state, file=log)
        if self.supported:
            print("Private Unix ADB forwarding supported", file=log)

    def call(self, *args, timeout=6, guest=True):
        if self.closed.is_set():
            return None
        try:
            return subprocess.run([self.adb, * (["-s", self.target] if guest else []), *args],
                env=self.env, capture_output=True, text=True, timeout=timeout)
        except (OSError, subprocess.SubprocessError):
            return None

    def shell(self, *args, timeout=8):
        result = self.call("shell", *args, timeout=timeout)
        return result.stdout.strip() if result and not result.returncode else None

    def start(self):
        for task in (self.connect, self.worker):
            t = threading.Thread(target=task, daemon=True)
            self.threads.append(t)
            t.start()

    def connect(self):
        # The local forwarding socket accepts connections even while the
        # guest is in UEFI. ADB can retain that offline transport indefinitely.
        self.state = "ADB waiting for Android to boot"
        deadline = time.monotonic() + 180
        while phase != b"D" and time.monotonic() < deadline:
            if self.closed.wait(2):
                return
        configured = False
        offline_since = None
        while not self.closed.is_set():
            if not self.online:
                result = self.call("connect", self.target, guest=False)
                answer = (result.stdout + result.stderr).lower() if result else ""
                self.state = "Waiting for guest ADB" if phase == b"D" else "ADB waiting for Android to boot"
                if "auth" in answer:
                    self.state = "ADB authorization needed inside Android"
            result = self.call("get-state")
            detail = (result.stdout + result.stderr).lower() if result else ""
            if "offline" in detail:
                self.state = "Guest ADB offline, waiting for Android"
                print("ADB offline detail:", detail[:200], file=log)
                if offline_since is None:
                    offline_since = time.monotonic()
                elif time.monotonic() - offline_since >= 15 and phase == b"D":
                    print("Restarting private ADB server after prolonged offline", file=log)
                    self.call("kill-server", guest=False)
                    time.sleep(1)
                    # Explicitly start the server so the next connect is clean.
                    self.call("start-server", guest=False)
                    offline_since = None
                elif time.monotonic() - offline_since >= 10:
                    self.call("disconnect", self.target, guest=False)
                    # Keep the timer so prolonged sticky offline can escalate to a server restart.
            else:
                offline_since = None
            if "unauthorized" in detail:
                self.state = "ADB authorization needed inside Android"
            is_device = bool(result and result.returncode == 0 and result.stdout.strip() == "device")
            if is_device and not configured:
                self.state = "ADB connected, waiting for Android services"
                # wm size also proves the framework is alive, not just adbd.
                reported = self.shell("wm", "size") if self.shell("getprop", "sys.boot_completed") == "1" else None
                if reported and re.search(r"\d+x\d+", reported):
                    try:
                        self.configure_display(reported)
                        configured = True
                    except (OSError, ValueError) as error:
                        print("Android display setup:", error, file=log)
            self.online = is_device and configured
            if self.online:
                self.state = "Android input ready (private ADB)"
            elif not is_device:
                configured = False
            self.closed.wait(3)

    def configure_display(self, reported):
        # Only Ultra changes a device setting, with a saved original override.
        # Other profiles restore the user's pre-Ultra values.
        saved = self.folder / "ultra-display.json"
        if profile == "ultra":
            if not saved.exists():
                density = self.shell("wm", "density")
                animations = [self.shell("settings", "get", "global", k) for k in
                    ("window_animation_scale", "transition_animation_scale", "animator_duration_scale")]
                if density is not None and all(v is not None for v in animations):
                    original = {"size": reported, "density": density, "animations": animations}
                    tmp = saved.with_suffix(".tmp")
                    tmp.write_text(json.dumps(original))
                    tmp.replace(saved)
            if saved.exists():
                # Establish a useful dp width before shrinking the display.
                if self.shell("wm", "density", "220") is not None:
                    self.shell("wm", "size", "480x854")
                # Turn off Android's framework transitions in Ultra.
                for k in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
                    self.shell("settings", "put", "global", k, "0")
        elif saved.exists():
            try:
                old = json.loads(saved.read_text())
                restored = True
                for cmd, field, pattern in (("size", "size", r"Override size: (\d+x\d+)"),
                                                ("density", "density", r"Override density: (\d+)")):
                    match = re.search(pattern, old[field])
                    restored &= self.shell("wm", cmd, match.group(1) if match else "reset") is not None
                for k, val in zip(("window_animation_scale", "transition_animation_scale", "animator_duration_scale"), old["animations"]):
                    if val == "null":
                        restored &= self.shell("settings", "delete", "global", k) is not None
                    elif re.fullmatch(r"\d+(?:\.\d+)?", val):
                        restored &= self.shell("settings", "put", "global", k, val) is not None
                    else:
                        restored = False
                if restored:
                    saved.unlink()
            except (OSError, ValueError, KeyError, TypeError):
                pass
        current = self.shell("wm", "size") or reported
        sizes = re.findall(r"(\d+)x(\d+)", current)
        if sizes:
            self.size = tuple(map(int, sizes[-1]))

    def submit(self, *args):
        if not self.online:
            input_stats["adb_failed"] += 1
            return False
        try:
            self.jobs.put_nowait(args)
            return True
        except queue.Full:
            input_stats["adb_failed"] += 1
            return False

    def worker(self):
        while not self.closed.is_set():
            try:
                args = self.jobs.get(timeout=0.5)
            except queue.Empty:
                continue
            if not self.online or self.shell("cmd", "input", *args) is None:
                input_stats["adb_failed"] += 1
            else:
                input_stats["adb_ok"] += 1

    def point(self, xy, viewport):
        w, h = self.size
        if (viewport[0] > viewport[1]) != (w > h):
            w, h = h, w
        return (round(xy[0] * (w - 1) / 32767), round(xy[1] * (h - 1) / 32767))

    def gesture(self, start, end, elapsed, viewport):
        x, y = self.point(start, viewport)
        ex, ey = self.point(end, viewport)
        ms = max(50, min(2000, round(elapsed * 1000)))
        if abs(x-ex) + abs(y-ey) < 6 and ms < 450:
            return self.submit("touchscreen", "tap", str(x), str(y))
        return self.submit("touchscreen", "swipe", str(x), str(y), str(ex), str(ey), str(ms))

    def close(self):
        self.closed.set()
        for task in self.threads:
            task.join(timeout=2)
        if self.supported:
            # Kill only our isolated ADB server, never the user's default server.
            try:
                subprocess.run([self.adb, "kill-server"], env=self.env, capture_output=True, timeout=3)
            except (OSError, subprocess.SubprocessError):
                pass
        for path in (self.endpoint, self.server):
            path.unlink(missing_ok=True)


def touch_session(peer):
    # One authenticated controller at a time. Each frame is the entire set
    # of fingers currently touching the screen, including an empty release.
    if not touch_lock.acquire(timeout=2):
        respond(peer, "The touchscreen is already connected. Reconnect the viewer.")
        return
    previous = {}
    mouse_mask = 0
    mouse_x = mouse_y = 0
    mouse_selected = False
    held_keys = set()
    android_held = set()
    start_point = None
    start_time = 0
    android_mouse = False
    viewport = (width, height)

    def mouse_events(x, y, mask, old, wheel=0):
        events = [{"type": "abs", "data": {"axis": "x", "value": x}},
                  {"type": "abs", "data": {"axis": "y", "value": y}}]
        for bit, name in ((1, "left"), (2, "middle"), (4, "right")):
            if (mask ^ old) & bit:
                events.append({"type": "btn", "data": {"button": name, "down": bool(mask & bit)}})
        for _ in range(abs(wheel)):
            for down in (True, False):
                events.append({"type": "btn", "data": {"button": "wheel-up" if wheel > 0 else "wheel-down", "down": down}})
        return events

    try:
        respond(peer, "OK")
        peer.sendall(b"2" if bridge else b"1" if touch_available else b"0")
        peer.settimeout(None)
        while True:
            count = receive(peer, 1)[0]
            if count == 20:
                viewport = struct.unpack(">HH", receive(peer, 4))
                if not all(0 < x <= 8192 for x in viewport):
                    raise ValueError("Invalid display dimensions")
                peer.sendall(b"1")
                continue
            if count in (18, 19):
                length = struct.unpack(">H", receive(peer, 2))[0]
                if not 1 <= length <= 32:
                    raise ValueError("Invalid keyboard batch size")
                data = receive(peer, length * 8)
                strokes = []
                for kind, down, reserved, symbol in struct.iter_unpack(">BBHI", data):
                    if kind != 4 or down > 1 or reserved != 0 or symbol not in KEY_CODES:
                        raise ValueError("Invalid guest key event")
                    strokes.append((KEY_CODES[symbol], bool(down)))
                input_stats["keys"] += len(strokes)
                if bridge and bridge.online and not held_keys:
                    for code, down in strokes:
                        if down:
                            android_held.add(code)
                        elif code in android_held:
                            if code not in MODIFIERS and code in ANDROID_CODES:
                                combo = [ANDROID_CODES[k] for k in sorted(android_held & MODIFIERS)]
                                sequence = ["KEYCODE_" + k for k in combo + [ANDROID_CODES[code]]]
                                bridge.submit("keycombination" if combo else "keyevent", *sequence)
                            android_held.discard(code)
                    peer.sendall(b"1")
                    continue
                android_held.clear()
                bound = count == 18 and keyboard_available
                try:
                    for code, down in strokes:
                        with qmp_lock:
                            key_event(code, down, bound)
                        if down:
                            held_keys.add((code, bound))
                        else:
                            held_keys.discard((code, bound))
                        # Separate SYN_REPORTs and give the guest time to consume
                        # a press before releasing it, including USB HID polls.
                        time.sleep(0.015)
                    peer.sendall(b"1")
                except RuntimeError as error:
                    print("Keyboard delivery failed:", error, file=log)
                    peer.sendall(b"0")
                continue
            if count == 17:
                mask, x, y, wheel = struct.unpack(">BHHb", receive(peer, 6))
                if mask > 7 or x > 32767 or y > 32767 or abs(wheel) > 12:
                    raise ValueError("Invalid mouse packet")
                if mask != mouse_mask or wheel:
                    input_stats["mouse"] += 1
                if bridge and (android_mouse or (bridge.online and not mouse_mask)):
                    # Latch the chosen backend for the entire press so an
                    # ADB connection appearing mid-gesture can't split it.
                    if mask & 1 and not mouse_mask & 1:
                        start_point, start_time = (x, y), time.monotonic()
                        android_mouse = True
                    if not mask & 1 and mouse_mask & 1 and start_point is not None:
                        bridge.gesture(start_point, (x, y), time.monotonic() - start_time, viewport)
                        start_point = None
                    if mask & 4 and not mouse_mask & 4:
                        bridge.submit("keyevent", "KEYCODE_BACK")
                        android_mouse = True
                    if mask & 2 and not mouse_mask & 2:
                        bridge.submit("keyevent", "KEYCODE_HOME")
                        android_mouse = True
                    if wheel:
                        step = min(12000, abs(wheel) * 2800)
                        bridge.gesture((x, 16384), (x, 16384 + (step if wheel > 0 else -step)), 0.24, viewport)
                    android_mouse = bool(mask)
                    mouse_mask, mouse_x, mouse_y = mask, x, y
                    peer.sendall(b"1")
                    continue
                try:
                    with qmp_lock:
                        # In some QEMU versions the multitouch device accepts
                        # button events too. Select the tablet before sending
                        # mouse events so clicks and coordinates reach one device.
                        if not mouse_selected or (mask and not mouse_mask):
                            mice = execute("query-mice")
                            tablet = next((m for m in mice if m["absolute"] and "tablet" in m["name"].lower()), None)
                            if tablet is None:
                                raise RuntimeError("No absolute pointing device")
                            execute("human-monitor-command", {"command-line": f"mouse_set {tablet['index']}"})
                            mouse_selected = True
                        execute("input-send-event", {"events": mouse_events(x, y, mask, mouse_mask, wheel)})
                    mouse_mask, mouse_x, mouse_y = mask, x, y
                    peer.sendall(b"1")
                except RuntimeError:
                    peer.sendall(b"0")
                continue
            if 11 <= count <= 16:
                input_stats["keys"] += 1
                if bridge and bridge.online:
                    bridge.submit("keyevent", "KEYCODE_" + ("BACK", "HOME", "APP_SWITCH",
                        "VOLUME_UP", "VOLUME_DOWN", "POWER")[count-11])
                    peer.sendall(b"1")
                    continue
                keys = {11: ["ac_back"], 12: ["ac_home"], 13: ["alt", "tab"],
                        14: ["volumeup"], 15: ["volumedown"], 16: ["power"]}[count]
                try:
                    with qmp_lock:
                        if keyboard_available:
                            # Android-specific keys are delivered through the
                            # virtual evdev keyboard, not USB keyboard scancodes.
                            for code in keys:
                                key_event(code, True, True)
                            time.sleep(0.055)
                            for code in reversed(keys):
                                key_event(code, False, True)
                        else:
                            execute("send-key", {"keys": [{"type": "qcode", "data": key} for key in keys],
                                                 "hold-time": 60})
                    peer.sendall(b"1")
                except RuntimeError:
                    peer.sendall(b"0")
                continue
            if count > 10:
                raise ValueError("Invalid touchscreen contact count")
            frame = {}
            for slot, x, y in struct.iter_unpack(">BHH", receive(peer, count * 5)):
                if slot >= 10 or slot in frame or x > 32767 or y > 32767:
                    raise ValueError("Invalid touchscreen contact")
                frame[slot] = (x, y)
            input_stats["touch"] += 1
            events = touch_events(previous, frame)
            if not touch_available and count:
                peer.sendall(b"0")
                continue
            if events:
                try:
                    with qmp_lock:
                        send_touch(events)
                except RuntimeError as error:
                    print("Touch delivery failed:", error, file=log)
                    # Firmware or a guest without an active input driver.
                    peer.sendall(b"0")
                    continue
            previous = frame
            peer.sendall(b"1")
    finally:
        try:
            if previous:
                with qmp_lock:
                    send_touch(touch_events(previous, {}))
            if mouse_mask and not android_mouse:
                with qmp_lock:
                    execute("input-send-event", {"events": mouse_events(mouse_x, mouse_y, 0, mouse_mask)})
        except (RuntimeError, OSError, EOFError):
            pass
        finally:
            for code, bound in held_keys:
                try:
                    with qmp_lock:
                        key_event(code, False, bound)
                except (RuntimeError, OSError, EOFError):
                    pass
            touch_lock.release()


def serve(peer):
    try:
        with peer:
            peer.settimeout(5)
            command = authenticate(peer)
            if command == b"V":
                print("Viewer authenticated", file=log)
                while not ready.is_set():
                    respond(peer, "WAIT " + launch_stage)
                    ready.wait(1.5)
            elif not ready.is_set():
                respond(peer, launch_stage)
                return
            if failure:
                respond(peer, failure)
                return
            if command == b"V":
                relay_display(peer)
                return
            if command in (b"T", b"I"):
                touch_session(peer)
                return
            if command == b"S":
                respond(peer, "OK")
                peer.sendall((b"A" if boot == "arm64" else b"X") + (b"1" if network == "on" else b"0"))
                return
            if command == b"D":
                respond(peer, "OK")
                state = bridge.state if bridge else ("Native VirtIO input" if touch_available else "USB input")
                respond(peer, f"{state}; " + ", ".join(f"{k}={v}" for k,v in input_stats.items()))
                return
            if command == b"E":
                respond(peer, "OK")
                description = (f"{accelerator} · {cores} vCPU · {width}×{height} requested" + (f" · {tb_cache} MiB TB cache" if accelerator == "TCG" else "")
                               if boot == "arm64" else "TCG · 2 vCPU")
                respond(peer, description)
                return
            if command == b"B":
                respond(peer, "OK")
                peer.sendall(phase if boot == "arm64" else b"-")
                return
            with qmp_lock:
                if command in (b"P", b"Q"):
                    execute("system_powerdown" if command == b"P" else "quit")
                    respond(peer, "OK")
    except (OSError, EOFError, RuntimeError, ValueError) as error:
        if not isinstance(error, (BrokenPipeError, ConnectionResetError, EOFError)):
            print("Local console:", repr(error), file=log)
    finally:
        slots.release()


def accept_connections():
    while not stopped.is_set():
        try:
            client, _ = server.accept()
        except socket.timeout:
            continue
        if not slots.acquire(blocking=False):
            client.close()
            continue
        threading.Thread(target=serve, args=(client,), daemon=True).start()


def exit_message(code):
    if code == -9:
        return "QEMU was killed (signal 9). Close other apps and try 2 GiB. Check Termux battery settings."
    if code < 0:
        return f"QEMU stopped on signal {-code}. Check ~/.pocket-twin/latest.log in Termux."
    return f"QEMU exited with status {code}. Check ~/.pocket-twin/latest.log in Termux."


def launch():
    global guest, failure
    try:
        guest = start()
        child.close()
        if "QMP" not in read_message():
            raise RuntimeError("No QEMU monitor.")
        execute("qmp_capabilities")
        qmp.settimeout(4)
        print("QEMU monitor ready", file=log)
        if boot == "arm64":
            threading.Thread(target=nudge_firmware, daemon=True).start()
        if bridge and bridge.supported:
            bridge.start()
    except Exception as error:
        print("Launch failed:", repr(error), file=log)
        if guest is not None and guest.poll() is not None:
            failure = exit_message(guest.returncode)
        elif guest is not None:
            failure = "QEMU did not finish starting. Check ~/.pocket-twin/latest.log in Termux."
        else:
            failure = str(error).partition("\n")[0][:220] or "Termux could not start QEMU."
    finally:
        ready.set()


# A slow import must not look like an unreachable Termux installation.
server.listen(4)
print("Pocket Twin runtime listening on loopback", file=log)
listener = threading.Thread(target=accept_connections, daemon=True)
listener.start()
try:
    launch()
    if not failure:
        code = guest.wait()
        print("QEMU exited with status", code, file=log)
        if code:
            failure = exit_message(code)
    if failure:
        print("PT_ERROR " + failure, flush=True)
        time.sleep(8)  # Let active viewers read the authenticated error too.
finally:
    stopped.set()
    listener.join()
    server.close()
    stream.close()
    qmp.close()
    if guest is not None and guest.poll() is None:
        guest.terminate()
        guest.wait()
    if bridge:
        bridge.close()
    if named_display:
        display.unlink(missing_ok=True)
