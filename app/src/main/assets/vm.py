"""Pocket Twin runtime. Launched by the personal app in the user's Termux."""
import array
import fcntl
import hmac
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import sys
import threading
import time
import uuid

os.umask(0o077)
home = Path.home() / ".pocket-twin"
home.mkdir(mode=0o700, exist_ok=True)
os.chdir(home)
port, boot, memory, network = sys.argv[1:]
key = bytes.fromhex(sys.stdin.read(64))
if len(key) != 32 or boot not in ("cd", "disk") or memory not in ("1024", "2048", "3072"):
    raise ValueError("Invalid launch arguments")
lock = open("running.lock", "a")
try:
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
except BlockingIOError:
    sys.exit(0)  # Reopen the existing guest. Never start two writers.
log = open("latest.log", "w", buffering=1)
sys.stderr = log
server = socket.socket()
server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
server.bind(("127.0.0.1", int(port)))
server.listen(4)
server.settimeout(0.6)
qmp, child = socket.socketpair()
qmp.settimeout(4)
stream = qmp.makefile("rb")
qmp_lock = threading.Lock()
slots = threading.BoundedSemaphore(6)
guest = None
failure = None


def start():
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
            "-vga", "std", "-usb", "-device", "usb-tablet",
            "-drive", "file=android.img,format=raw,if=ide,index=0",
            "-nic", net if network == "on" else "none",
            "-chardev", f"socket,id=control,fd={child.fileno()}",
            "-mon", "chardev=control,mode=control", "-vnc", "none"]
    if boot == "cd":
        args.extend(["-cdrom", "android.iso", "-boot", "order=c,once=d"])
    else:
        args.extend(["-boot", "order=c"])
    return subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=log, stderr=log,
                            pass_fds=(child.fileno(),))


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
    """Serialize commands. Only the selected viewer FD is given to QEMU."""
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


def serve(peer):
    try:
        with peer:
            peer.settimeout(5)
            command = authenticate(peer)
            if failure:
                respond(peer, failure)
                return
            with qmp_lock:
                if command in (b"P", b"Q"):
                    execute("system_powerdown" if command == b"P" else "quit")
                    respond(peer, "OK")
                elif command == b"V":
                    # No VNC listening port. QEMU receives an authenticated, connected socket.
                    peer.setblocking(True)
                    execute("getfd", {"fdname": "screen"}, peer)
                    respond(peer, "OK")
                    execute("add_client", {"protocol": "vnc", "fdname": "screen"})
    except (OSError, EOFError, RuntimeError, ValueError) as error:
        if isinstance(error, RuntimeError):
            print(error, file=log)
    finally:
        slots.release()


try:
    guest = start()
    child.close()
    if "QMP" not in read_message():
        raise RuntimeError("No QEMU monitor.")
    execute("qmp_capabilities")
except (RuntimeError, OSError, ValueError, EOFError) as error:
    print(str(error), file=log)
    failure = str(error).partition("\n")[0][:220] or "QEMU did not start. Check ~/.pocket-twin/latest.log."
try:
    started = time.monotonic()
    while True:
        if guest and guest.poll() is not None:
            if time.monotonic() - started > 10 or guest.returncode == 0:
                break
            failure = "QEMU exited early. Check ~/.pocket-twin/latest.log in Termux."
        if failure and time.monotonic() - started > 8:
            break
        try:
            client, _ = server.accept()
        except socket.timeout:
            continue
        if not slots.acquire(blocking=False):
            client.close()
            continue
        threading.Thread(target=serve, args=(client,), daemon=True).start()
finally:
    server.close()
    stream.close()
    qmp.close()
    if guest is not None and guest.poll() is None:
        guest.terminate()
        guest.wait()
