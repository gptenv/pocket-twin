"""Exercise authenticated input against a real guest Linux evdev interface."""
import hmac
import os
from pathlib import Path
import secrets
import shlex
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time

root = Path(__file__).resolve().parents[2]
kernel, initrd = map(str, sys.argv[1:])
runtime_script = root / "app/src/main/assets/vm.py"


def readexact(s, size):
    data = bytearray()
    while len(data) < size:
        block = s.recv(size-len(data))
        if not block:
            raise EOFError("Runtime input channel closed")
        data.extend(block)
    return bytes(data)


with tempfile.TemporaryDirectory() as tmp:
    home = Path(tmp)
    private = home / ".pocket-twin"
    private.mkdir()
    (private / "android.img").touch()
    with (private / "android.img").open("r+b") as f:
        f.truncate(64 * 1024 * 1024)
    serial = home / "serial.log"
    binary = shutil.which("qemu-system-x86_64")
    wrapper = home / "qemu-system-x86_64"
    args = shlex.join(["-kernel", kernel, "-initrd", initrd, "-append",
                       "console=ttyS0 rdinit=/init loglevel=3", "-serial", f"file:{serial}"])
    wrapper.write_text(f'#!/bin/sh\nif [ "$1" = "-device" ]; then exec {shlex.quote(binary)} "$@"; fi\n'
                       f'exec {shlex.quote(binary)} "$@" {args}\n')
    wrapper.chmod(0o700)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    secret = secrets.token_bytes(32)
    runtime = subprocess.Popen([sys.executable, str(runtime_script), str(port), "disk", "1024", "off"],
                               env={**os.environ, "HOME": tmp, "PATH": tmp + os.pathsep + os.environ["PATH"]},
                               stdin=subprocess.PIPE)
    runtime.stdin.write(secret.hex().encode()+b"\n")
    runtime.stdin.close()

    def attach(command):
        s = socket.create_connection(("127.0.0.1", port), timeout=5)
        nonce = readexact(s, 32)
        req = command + secrets.token_bytes(32)
        s.sendall(req + hmac.digest(secret, b"client"+nonce+req, "sha256"))
        assert hmac.compare_digest(readexact(s, 32), hmac.digest(secret, b"server"+nonce+req, "sha256"))
        line = b""
        while not line.endswith(b"\n"):
            line += readexact(s, 1)
        assert line == b"OK\n", line
        return s

    def contents():
        return serial.read_text(errors="replace") if serial.exists() else ""

    def wait_for(predicate, timeout=60):
        until = time.monotonic()+timeout
        while time.monotonic()<until:
            data = contents()
            if predicate(data):
                return data
            if runtime.poll() is not None:
                raise RuntimeError("Guest exited")
            time.sleep(.2)
        raise AssertionError("Expected input events not received")

    def send(s, packet):
        s.sendall(packet)
        assert readexact(s, 1) == b"1", "QMP rejected input"
        time.sleep(.08)

    def contacts(s, *values):
        send(s, bytes([len(values)]) + b"".join(struct.pack(">BHH", *v) for v in values))

    def keys(s, command, *strokes):
        send(s, bytes([command])+struct.pack(">H", len(strokes))+
             b"".join(struct.pack(">BBHI", 4, down, 0, sym) for sym, down in strokes))

    def event(data, dev, kind, code, value):
        return any(dev in name and (t, c, v) == (str(kind), str(code), str(value))
                   for line in data.splitlines() if line.startswith("EVENT|")
                   for _, name, t, c, v in [line.split("|")])

    try:
        ready = wait_for(lambda d: "INPUT READY" in d, 90)
        needs_touch_button = any("MultiTouch" in line and "touch-button=1" in line
                                 for line in ready.splitlines() if line.startswith("DEVICE|"))
        with attach(b"I") as s:
            assert readexact(s, 1) == b"1", "VirtIO multitouch not available"
            contacts(s, (0, 4000, 9000))
            contacts(s, (0, 4000, 9000), (1, 16000, 21000))
            contacts(s, (0, 5000, 10000), (1, 18000, 22000))
            contacts(s, (1, 18000, 22000))
            contacts(s)
            # Explicit mouse click, then another touch. Mouse selection must
            # not steal the touch-contact button from the touchscreen.
            send(s, struct.pack(">BBHHb",17,1,6000,12000,0))
            send(s, struct.pack(">BBHHb",17,0,6000,12000,1))
            contacts(s, (2, 7000, 14000))
            contacts(s)
            keys(s,18,(ord("a"),1),(ord("a"),0),(0xffc9,1),(0xffc9,0),
                 (0xff51,1),(0xff51,0),(0xffe3,1),(ord("c"),1),(ord("c"),0),(0xffe3,0))
            keys(s,19,(ord("b"),1),(ord("b"),0))
            # Close with a finger and a modifier held; both must be released.
            contacts(s, (3, 8000, 15000))
            keys(s,18,(0xffe1,1))
        def checked(d):
            mt, table, kbd = "MultiTouch", "Tablet", "Virtio Keyboard"
            required = [(mt,3,53,4000),(mt,3,53,18000),(mt,3,54,22000),
                        (mt,3,53,7000),(mt,3,57,-1),(table,1,272,1),(table,1,272,0),
                        (kbd,1,30,1),(kbd,1,30,0),(kbd,1,88,1),(kbd,1,88,0),
                        (kbd,1,105,1),(kbd,1,105,0),(kbd,1,29,1),(kbd,1,29,0),
                        (kbd,1,42,1),(kbd,1,42,0)]
            if needs_touch_button:
                required.extend([(mt,1,330,1),(mt,1,330,0)])
            # The compatibility keyboard is a separate unbound PS/2 path.
            return all(event(d,*v) for v in required) and event(d,"keyboard",1,48,1) and event(d,"keyboard",1,48,0)
        data = wait_for(checked, 20)
        print("Guest evdev verified: independent contacts, releases, mouse click, F12, arrows, Ctrl, compatibility keyboard and disconnect cleanup.")
        print("Touch contact button advertised:", needs_touch_button)
        # Require a second genuine BTN_TOUCH press after the mouse selection.
        if needs_touch_button:
            assert sum("MultiTouch|1|330|1" in line for line in data.splitlines()) >= 3
        assert not event(data,"MultiTouch",1,272,1), "Mouse click leaked into touchscreen"
        with attach(b"Q"):
            pass
        runtime.wait(timeout=10)
    except BaseException:
        print(contents())
        log = private / "latest.log"
        if log.exists():
            print(log.read_text())
        raise
    finally:
        if runtime.poll() is None:
            runtime.terminate()
            runtime.wait(timeout=10)
