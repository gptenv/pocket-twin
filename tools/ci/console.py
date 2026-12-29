"""Exercise QEMU and the console. Optionally import a local release ZIP on first ARM boot."""
import os
from pathlib import Path
import secrets
import signal
import socket
import subprocess
import sys
import tempfile
import uuid

root = Path(__file__).resolve().parents[2]
src = root / "app/src/main/java/org/gptenv/pockettwin"
sdk = Path(os.environ["ANDROID_HOME"]) / "platforms/android-36/android.jar"
with tempfile.TemporaryDirectory() as temp:
    private = Path(temp) / ".pocket-twin"
    private.mkdir()
    (private / "android.iso").write_bytes(bytes(2048 * 64))
    subprocess.run(["javac", "-cp", sdk, "-d", temp, src / "Machine.java", src / "Rfb.java",
                    src / "PhoneLink.java", root / "tools/ci/PhoneLinkCheck.java",
                    root / "tools/ci/Bitmap.java", root / "tools/ci/ConsoleCheck.java"], check=True)
    subprocess.run(["java", "-cp", temp, "org.gptenv.pockettwin.PhoneLinkCheck"], check=True, timeout=20)
    identifier = None
    arm = private / "arm64"
    script = (root / "app/src/main/assets/vm.py").read_text()
    env = {**os.environ, "HOME": temp}
    # Reject a wrong download before opening a guest or touching an existing x86 disk.
    invalid = private / "arm64.zip"
    invalid.write_bytes(b"truncated download")
    result = subprocess.run([sys.executable, "-c", script, "0", "arm64", "2048", "off"],
                            input=(secrets.token_hex(32) + "\n").encode(), env=env, timeout=20)
    if (arm.exists() or "checksum mismatch" not in (private / "latest.log").read_text()
            or result.returncode != 0):
        raise RuntimeError("ARM64 checksum rejection failed")
    invalid.unlink()
    full_image = os.environ.get("POCKET_TWIN_ARM_ZIP")
    arm_uuid = None
    if full_image:
        (private / "arm64.zip").symlink_to(Path(full_image).resolve(strict=True))
    else:
        arm.mkdir()
        arm_uuid = uuid.uuid4()
        (arm / "machine.uuid").write_text(str(arm_uuid))
        for name in ("vda", "vdb"):
            subprocess.run(["qemu-img", "create", "-f", "qcow2", arm / (name + ".qcow2"), "64M"], check=True)
    for mode, online in (("cd", "off"), ("disk", "on"), ("arm64", "on"), ("arm64", "off")):
        print(f"Testing {mode}, network {online}", flush=True)
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = str(sock.getsockname()[1])
        key = secrets.token_hex(32)
        runtime = subprocess.Popen([sys.executable, "-c", script, port, mode, "1024", online],
                                   stdin=subprocess.PIPE, env=env, start_new_session=True)
        try:
            runtime.stdin.write((key + "\n").encode())
            runtime.stdin.close()
            importing = bool(full_image and mode == "arm64")
            subprocess.run(["java", "-cp", temp + os.pathsep + str(sdk),
                            "org.gptenv.pockettwin.ConsoleCheck", port, mode, online, str(importing)],
                           env={**os.environ, "CHECK_KEY": key}, check=True, timeout=240 if importing else 60)
            if runtime.wait(timeout=8):
                raise RuntimeError("VM runtime failed")
            machine = uuid.UUID((private / "machine.uuid").read_text())
            if identifier is not None and machine != identifier:
                raise RuntimeError("Machine identity changed")
            identifier = machine
            if mode == "arm64":
                identity = uuid.UUID((arm / "machine.uuid").read_text())
                if (arm_uuid is not None and identity != arm_uuid) or machine == identity or not (arm / "vars.fd").is_file():
                    raise RuntimeError("ARM64 identity or firmware state missing")
                arm_uuid = identity
                if importing:
                    (private / "arm64.zip").unlink(missing_ok=True)
                    for name in ("vda", "vdb"):
                        subprocess.run(["qemu-img", "check", arm / (name + ".qcow2")], check=True)
        except BaseException:
            logfile = private / "latest.log"
            if logfile.is_file():
                print(logfile.read_text())
            raise
        finally:
            if runtime.poll() is None:
                os.killpg(runtime.pid, signal.SIGTERM)
                runtime.wait(timeout=5)
