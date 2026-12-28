"""Exercise the actual launcher, authentication, RFB reader and reconnect with a blank guest."""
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
                    root / "tools/ci/Bitmap.java", root / "tools/ci/ConsoleCheck.java"], check=True)
    identifier = None
    for mode, online in (("cd", "off"), ("disk", "on")):
        print(f"Testing {mode}, network {online}", flush=True)
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = str(sock.getsockname()[1])
        key = secrets.token_hex(32)
        script = (root / "app/src/main/assets/vm.py").read_text()
        runtime = subprocess.Popen([sys.executable, "-c", script, port, mode, "1024", online],
                                   stdin=subprocess.PIPE, env={**os.environ, "HOME": temp},
                                   start_new_session=True)
        try:
            runtime.stdin.write((key + "\n").encode())
            runtime.stdin.close()
            subprocess.run(["java", "-cp", temp + os.pathsep + str(sdk),
                            "org.gptenv.pockettwin.ConsoleCheck", port],
                           env={**os.environ, "CHECK_KEY": key}, check=True, timeout=50)
            if runtime.wait(timeout=8):
                raise RuntimeError("VM runtime failed")
            machine = uuid.UUID((private / "machine.uuid").read_text())
            if identifier is not None and machine != identifier:
                raise RuntimeError("Machine identity changed")
            identifier = machine
        except BaseException:
            logfile = private / "latest.log"
            if logfile.is_file():
                print(logfile.read_text())
            raise
        finally:
            if runtime.poll() is None:
                os.killpg(runtime.pid, signal.SIGTERM)
                runtime.wait(timeout=5)
