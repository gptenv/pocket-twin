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

# Only in this disposable test VM, capture the actual QEMU display.
script=script.replace('            if command == b"S":', """
            if command == b"W":
                with qmp_lock:
                    execute("screendump", {"filename": str(home / "frame.png"), "format":"png"})
                respond(peer, "OK")
                return
            if command == b"S":""")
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
        "3072", "off", sys.argv[1], "tcg", sys.argv[2]], env=env, stdin=subprocess.PIPE, start_new_session=True)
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
    def snap(label):
        with attach(b"W") as s:
            assert line(s)=="OK"
        frame=(private / "frame.png").read_bytes()
        print(label,len(frame),diag(),flush=True)
        Path(os.environ["RUNNER_TEMP"],"screen"+label+".png").write_bytes(frame)
        return len(frame)
    try:
        for _ in range(100):
            time.sleep(6)
            if runtime.poll() is not None:raise RuntimeError()
            try:
                if "[phase=D]" in diag():break
            except (OSError,EOFError): pass
        else: raise RuntimeError("boot incomplete")
        for i in range(35):
            if snap("00")>200000: break
            time.sleep(6)
        time.sleep(15)
        with attach(b"I") as s:
            assert line(s)=="OK"
            backend=read(s,1)
            print("Controller type",backend,flush=True)
            def send(data):
                s.sendall(data)
                if read(s,1)!=b"1":print("input rejected",flush=True)
            send(struct.pack(">BHH",20,720,1280))
            def gesture(touch, x, start, end, steps):
                for i in range(steps+1):
                    y=int(start+(end-start)*i/steps)
                    send(struct.pack(">BBHH",1,0,x,y) if touch else struct.pack(">BBHHb",17,1,x,y,0))
                    time.sleep(0.06)
                send(bytes(1) if touch else struct.pack(">BBHHb",17,0,x,end,0))
            snap("01_before")
            gesture(backend==b"1",15800,28300,4900,15)
            time.sleep(25)
            snap("02_swipe")
            gesture(False,15800,28300,4900,15)
            time.sleep(25)
            snap("03_mouse")
            send(struct.pack(">BH",18,2)+b"".join(struct.pack(">BBHI",4,d,0,0xff0d) for d in (1,0)))
            time.sleep(20)
            snap("04_enter")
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
