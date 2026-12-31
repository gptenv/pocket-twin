"""Boot a disposable pinned ARM64 VM and require a sustained Android UI through the Java viewer."""
import os
from pathlib import Path
import secrets
import signal
import socket
import subprocess
import sys
import tempfile

profile, mode = sys.argv[1:3]
script = Path("app/src/main/assets/vm.py").read_text()
sdk = Path(os.environ["ANDROID_HOME"]) / "platforms/android-36/android.jar"
with tempfile.TemporaryDirectory() as temp:
    private = Path(temp) / ".pocket-twin"
    private.mkdir(mode=0o700)
    (private / "arm64.zip").symlink_to(Path(os.environ["POCKET_TWIN_ARM_ZIP"]).resolve(strict=True))
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = str(sock.getsockname()[1])
    key = secrets.token_hex(32)
    env = {**os.environ, "HOME": temp}
    runtime = subprocess.Popen([sys.executable, "-c", script, port, "arm64", "3072", "off", profile,
                                "tcg", mode], env=env, stdin=subprocess.PIPE, start_new_session=True)
    runtime.stdin.write(key.encode())
    runtime.stdin.close()
    try:
        subprocess.run(["java", "-cp", "classes" + os.pathsep + str(sdk),
                        "org.gptenv.pockettwin.ConsoleCheck", port, "arm64", "off", "true", "true", "false"],
                       env={**env, "CHECK_KEY": key}, check=True, timeout=1260)
        runtime.wait(timeout=15)
        if runtime.returncode:
            raise RuntimeError("Runtime failed on exit")
    finally:
        if runtime.poll() is None:
            os.killpg(runtime.pid, signal.SIGTERM)
            runtime.wait(timeout=10)
        log = private / "latest.log"
        if log.exists():
            print(log.read_text()[-4000:])
