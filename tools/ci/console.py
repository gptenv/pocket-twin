"""Exercise QEMU and the console. Optionally import a local release ZIP on first ARM boot."""
import hashlib
import os
from pathlib import Path
import secrets
import shlex
import shutil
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
    subprocess.run(["javac", "-cp", sdk, "-d", temp, src / "Machine.java", src / "NativeVm.java", src / "NativeVmService.java", src / "NativeInput.java", src / "Rfb.java",
                    src / "InputQueue.java", src / "TouchChannel.java", src / "Viewport.java",
                    root / "tools/ci/InputCheck.java",
                    src / "LaunchResult.java", src / "LaunchMessage.java",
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
                            input=(secrets.token_hex(32) + "\n").encode(), env=env,
                            stdout=subprocess.PIPE, timeout=20)
    if (arm.exists() or "checksum mismatch" not in (private / "latest.log").read_text()
            or not result.stdout.startswith(b"PT_ERROR Wrong ZIP") or result.returncode != 0):
        raise RuntimeError("ARM64 checksum rejection failed: " + result.stdout.decode(errors="replace"))
    invalid.unlink()
    # An occupied controller port must be reported even before a viewer can attach.
    with socket.socket() as occupied:
        occupied.bind(("127.0.0.1", 0))
        occupied.listen()
        busy = subprocess.run([sys.executable, "-c", script, str(occupied.getsockname()[1]),
                               "arm64", "2048", "off"], env=env,
                              input=(secrets.token_hex(32) + "\n").encode(),
                              stdout=subprocess.PIPE, timeout=10)
        if busy.returncode == 0 or busy.stdout.strip() != b"PT_BIND":
            raise RuntimeError("Missing local port failure result")
    full_image = os.environ.get("POCKET_TWIN_ARM_ZIP")
    check_boot = os.environ.get("POCKET_TWIN_BOOT_TEST") == "1"
    if check_boot and not full_image:
        raise RuntimeError("Set POCKET_TWIN_ARM_ZIP to use the Android boot check")
    arm_uuid = None
    if full_image:
        (private / "arm64.zip").symlink_to(Path(full_image).resolve(strict=True))
    else:
        arm.mkdir()
        arm_uuid = uuid.uuid4()
        (arm / "machine.uuid").write_text(str(arm_uuid))
        for name, size in (("vda", "6G"), ("vdb", "64M")):
            subprocess.run(["qemu-img", "create", "-f", "qcow2", arm / (name + ".qcow2"), size], check=True)
        # One sector of build metadata on an otherwise empty sparse disk.
        (arm / "props").write_bytes(b"""####################################
# from generate-common-build-props
# These properties identify this partition image.
####################################
ro.product.system.brand=VirtIO
ro.product.system.device=virtio_arm64only
ro.product.system.manufacturer=VirtIO
ro.product.system.model=VirtIO arm64-only
ro.product.system.name=lineage_virtio_arm64only
ro.system.product.cpu.abilist=arm64-v8a
ro.system.product.cpu.abilist32=
ro.system.product.cpu.abilist64=arm64-v8a
ro.system.build.date=Thu Dec 17 07:07""")
        subprocess.run(["qemu-io", "-f", "qcow2", "-c", "write -s props 2215313408 512", "vda.qcow2"],
                       cwd=arm, check=True)
        base_hash = hashlib.sha256((arm / "vda.qcow2").read_bytes()).digest()
    overlay_id = None
    for mode, online in (("cd", "off"), ("disk", "on"), ("arm64", "on"), ("arm64", "off")):
        print(f"Testing {mode}, network {online}", flush=True)
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = str(sock.getsockname()[1])
        key = secrets.token_hex(32)
        full_boot = check_boot and mode == "arm64" and online == "on"
        ram = "3072" if full_boot else "1024"
        slow = not full_image and mode == "arm64" and online == "on"
        launch_env = env.copy()
        if slow:
            # Hold the monitor greeting beyond both the old reconnect window
            # and the socket read timeout. The viewer must receive keepalives.
            wrapper = Path(temp) / "qemu-system-aarch64"
            real = shlex.quote(shutil.which(wrapper.name))
            wrapper.write_text(f'#!/bin/sh\nsleep 9\nexec {real} "$@"\n')
            wrapper.chmod(0o700)
            launch_env["PATH"] = temp + os.pathsep + env["PATH"]
        runtime = subprocess.Popen([sys.executable, "-c", script, port, mode, ram, online],
                                   stdin=subprocess.PIPE, env=launch_env, start_new_session=True)
        try:
            runtime.stdin.write((key + "\n").encode())
            runtime.stdin.close()
            importing = bool(full_image and mode == "arm64")
            subprocess.run(["java", "-cp", temp + os.pathsep + str(sdk),
                            "org.gptenv.pockettwin.ConsoleCheck", port, mode, online, str(importing),
                            str(full_boot), str(slow)],
                           env={**os.environ, "CHECK_KEY": key}, check=True,
                           timeout=1260 if full_boot else 240 if importing else 60)
            if runtime.wait(timeout=8):
                raise RuntimeError("VM runtime failed")
            log = (private / "latest.log").read_text()
            if ("QEMU monitor ready" not in log or log.count("Connected to the QEMU display") < 2
                    or "'-mon' is deprecated" in log or list(private.glob("display-*.sock"))):
                raise RuntimeError("Display connection or cleanup failed")
            print("Display transport:", "anonymous socket" if "anonymous display" in log else "private socket")
            machine = uuid.UUID((private / "machine.uuid").read_text())
            if identifier is not None and machine != identifier:
                raise RuntimeError("Machine identity changed")
            identifier = machine
            if mode == "arm64":
                identity = uuid.UUID((arm / "machine.uuid").read_text())
                if (arm_uuid is not None and identity != arm_uuid) or machine == identity or not (arm / "vars.fd").is_file():
                    raise RuntimeError("ARM64 identity or firmware state missing")
                arm_uuid = identity
                overlay = arm / "vda-display.qcow2"
                if not full_image and hashlib.sha256((arm / "vda.qcow2").read_bytes()).digest() != base_hash:
                    raise RuntimeError("Display settings modified the installed base")
                if overlay_id is not None and overlay.stat().st_ino != overlay_id:
                    raise RuntimeError("Display disk was replaced on restart")
                overlay_id = overlay.stat().st_ino
                subprocess.run(["qemu-img", "check", overlay], check=True)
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
