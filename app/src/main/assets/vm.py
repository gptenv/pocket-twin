"""Pocket Twin runtime. Launched by the personal app in the user's Termux."""
import array
import fcntl
import hashlib
import hmac
import json
import os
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
PROFILES = {
    "fast": (640, 1136, 4),
    "balanced": (720, 1280, 4),
    "parallel": (720, 1280, 6),
    "quiet": (640, 1136, 2),
}
if profile not in PROFILES or acceleration not in ("auto", "tcg"):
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
    global accelerator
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
    return ["-machine", "virt,gic-version=3", "-accel", "tcg,thread=multi,tb-size=384",
            "-cpu", "max,pauth-impdef=on"]


def arm_args():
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
    net = "user,model=virtio-net-pci,mac=52:54:00:" + identity.bytes[-3:].hex(":")
    engine = arm_acceleration(binary)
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
            "-nic", net if network == "on" else "none"]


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
            if b"Linux version " in line or b"Kernel command line:" in line:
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
        peer.sendall(b"1" if touch_available else b"0")
        peer.settimeout(None)
        while True:
            count = receive(peer, 1)[0]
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
            if mouse_mask:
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
            if command == b"E":
                respond(peer, "OK")
                description = (f"{accelerator} · {cores} vCPU · {width}×{height} requested"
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
    if named_display:
        display.unlink(missing_ok=True)
