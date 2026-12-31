from pathlib import Path
import os,sys,subprocess,secrets,socket,tempfile,signal,time
profile, mode = sys.argv[1:3]
script = Path("app/src/main/assets/vm.py").read_text()
script = script.replace('            if b"Linux version " in line', '''            if any(word in line for word in (b"Kernel panic", b"sys.boot_completed=1", b"FATAL EXCEPTION", b"zygote' (pid", b"SurfaceFlinger", b"hardware composer", b"bootanimation", b"adbd'", b"watchdog: BUG", b"reboot: Restarting", b"system_server' (pid", b"SystemUI", b"Boot failed")):
                print("Fresh CI image", line[:300].decode(errors="replace").strip(), flush=True)
            if b"Linux version " in line''')
if profile == 'balanced':
    script = script.replace('tb_cache = 1024 if available >= int(memory) + 2304 else 512 if available >= int(memory) + 1024 else 384','tb_cache = 384')
script = script.replace('        if bridge and bridge.supported:\n            bridge.start()','        if bridge and bridge.supported:\n            bridge.start()')
with tempfile.TemporaryDirectory() as temp:
    private = Path(temp) / ".pocket-twin"
    private.mkdir()
    (private/"arm64.zip").symlink_to(Path(os.environ["POCKET_TWIN_ARM_ZIP"]).resolve(strict=True))
    with socket.socket() as sock:
        sock.bind(("127.0.0.1",0))
        port=str(sock.getsockname()[1])
    key=secrets.token_hex(32)
    env={**os.environ,"HOME":temp, "CHECK_KEY":key, "POCKET_TWIN_SCREENSHOT":os.environ["RUNNER_TEMP"]+"/screen.png"}
    rt=subprocess.Popen([sys.executable,"-c",script,port,"arm64","3072","off",profile,"tcg",mode],env=env,stdin=subprocess.PIPE,start_new_session=True)
    rt.stdin.write(key.encode());rt.stdin.close()
    try:
        subprocess.run(["java","-cp","classes:"+os.environ["ANDROID_HOME"]+"/platforms/android-36/android.jar","org.gptenv.pockettwin.ConsoleCheck",port,"arm64","off","true","true","false"],env=env,check=True,timeout=1260)
    finally:
        if rt.poll() is None:
            os.killpg(rt.pid,signal.SIGTERM)
        print((private/"latest.log").read_text()[-3000:])
