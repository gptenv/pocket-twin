"""Opt-in long-running test of the actual pinned LineageOS guest, not a Linux substitute."""
import hashlib
import hmac
import os
from pathlib import Path
import re
import secrets
import socket
import struct
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET

image = Path(os.environ["POCKET_TWIN_ARM_ZIP"]).resolve(strict=True)
script = Path("app/src/main/assets/vm.py").read_text()
def read(sock, count):
    data = bytearray()
    while len(data) < count:
        chunk = sock.recv(count-len(data))
        if not chunk:
            raise EOFError()
        data.extend(chunk)
    return bytes(data)

with tempfile.TemporaryDirectory(prefix="pt-") as temp:
    private = Path(temp) / ".pocket-twin"
    private.mkdir(mode=0o700)
    (private / "arm64.zip").symlink_to(image)
    key = secrets.token_bytes(32)
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
    env = {**os.environ, "HOME": temp, "ADB_SERVER_SOCKET": "localfilesystem:" + str(private / "adb-server.sock")}
    target = "localfilesystem:" + str(private / "adbguest.sock")
    runtime = subprocess.Popen([sys.executable, "-c", script, str(port), "arm64",
        "3072", "off", "ultra", "auto", "android"], env=env, stdin=subprocess.PIPE, start_new_session=True)
    runtime.stdin.write(key.hex().encode())
    runtime.stdin.close()
    def attach(command):
        sock = socket.create_connection(("127.0.0.1", port), timeout=8)
        nonce = read(sock, 32)
        request = command + secrets.token_bytes(32)
        sock.sendall(request + hmac.digest(key, b"client" + nonce + request, "sha256"))
        assert read(sock, 32) == hmac.digest(key, b"server" + nonce + request, "sha256")
        return sock
    def line(sock):
        data = bytearray()
        while not data.endswith(b"\n"):
            data.extend(read(sock, 1))
        return bytes(data).decode().strip()
    def diag():
        with attach(b"D") as sock:
            status = line(sock)
            detail = line(sock) if status == "OK" else status
        try:
            with attach(b"B") as sock:
                boot = line(sock)
                phase = read(sock, 1).decode() if boot == "OK" else boot
            return f"{detail} [phase={phase}]"
        except (OSError, EOFError):
            return detail
    def adb(*args, timeout=60):
        return subprocess.check_output(["adb", "-s", target, *args], env=env, text=True, timeout=timeout)
    try:
        deadline = time.monotonic() + 2400
        while time.monotonic() < deadline and runtime.poll() is None:
            try:
                status = diag()
                print(status, flush=True)
                if "Android input ready" in status:
                    break
                if "authorization needed" in status or "forwarding probe failed" in status:
                    raise RuntimeError(status)
            except (OSError, EOFError):
                pass
            time.sleep(10)
        else:
            raise RuntimeError("Android did not expose a ready input service")
        # This is a fresh disposable CI guest. Its first visible frame
        # can be the swipe-only lock screen even after boot completion.
        adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        adb("shell", "wm", "dismiss-keyguard")
        adb("shell", "am", "start", "-W", "-a", "android.settings.SETTINGS")
        def screen():
            adb("shell", "uiautomator", "dump", "/data/local/tmp/pt-ui.xml")
            return ET.fromstring(adb("shell", "cat", "/data/local/tmp/pt-ui.xml"))
        before = screen()
        item = next(n for n in before.iter("node") if n.get("text") == "Network & internet")
        bounds = list(map(int, re.findall(r"\d+", item.get("bounds"))))
        w,h = map(int,re.findall(r"(\d+)x(\d+)",adb("shell","wm","size"))[-1])
        x = round((bounds[0]+bounds[2])/2 * 32767/(w-1))
        y = round((bounds[1]+bounds[3])/2 * 32767/(h-1))
        with attach(b"I") as sock:
            assert line(sock) == "OK"
            assert read(sock, 1) == b"2"
            for packet in (struct.pack(">BHH",20,w,h),struct.pack(">BBHHb",17,1,x,y,0),struct.pack(">BBHHb",17,0,x,y,0)):
                sock.sendall(packet)
                assert read(sock,1) == b"1"
        for _ in range(12):
            time.sleep(3)
            after = screen()
            if any(n.get("text") == "Internet" for n in after.iter("node")):
                print("Guest framework tap opened Network & internet settings:", diag())
                break
        else:
            raise RuntimeError("Guest Settings screen did not respond to the emulator input packet")
        with attach(b"Q") as sock:
            assert line(sock) == "OK"
        runtime.wait(timeout=20)
    finally:
        if runtime.poll() is None:
            try:
                with attach(b"Q") as sock:
                    line(sock)
                runtime.wait(timeout=20)
            except (OSError, EOFError, subprocess.TimeoutExpired):
                os.killpg(runtime.pid, 15)
        log = private / "latest.log"
        if log.exists():
            print(log.read_text()[-16000:])
