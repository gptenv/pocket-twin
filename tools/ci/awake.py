from pathlib import Path
import os,sys,subprocess,secrets,socket,tempfile,signal,time,shutil
profile, mode=sys.argv[1:3]
script=Path("app/src/main/assets/vm.py").read_text()
script=script.replace('            old = phase', '''            if not hasattr(watch_boot,"n"):watch_boot.n=0
            watch_boot.n+=1
            if watch_boot.n<=40 or watch_boot.n % 100 == 0 or any(word in line.lower() for word in (b"panic",b"adbd",b"zygote",b"surfaceflinger",b"booting",b"uefi",b"efi stub",b"grub",b"no boot",b"exception")):
                print("CI serial",watch_boot.n,repr(line[:200]),flush=True)
            old = phase''')
script=script.replace('        code = guest.wait()', '''        for moment in range(1,115):
            if guest.poll() is not None:break
            time.sleep(5)
            if phase==b"D":
                if "done_at" not in locals():done_at=moment
                if moment-done_at>14:break
            with qmp_lock:
                print(moment*5, execute("query-status"), phase, flush=True)
                if (phase==b"D" or moment%12==0):
                    execute("screendump",{"filename":os.environ["RUNNER_TEMP"]+"/screen"+str(moment)+".png","format":"png"})
                    print(execute("human-monitor-command",{"command-line":"info registers"})[:350], flush=True)
                if phase==b"D" and moment-done_at in (6,12):
                    print("Pressing power",flush=True)
                    execute("system_powerdown")
            if bridge and bridge.supported and moment%4==0:
                r=bridge.call("connect",bridge.target,guest=False)
                print("CI connect",r and r.stdout,r and r.stderr,flush=True)
                r=bridge.call("devices",guest=False)
                print("CI adb",r and r.stdout, r and r.stderr,flush=True)
        with qmp_lock:execute("quit")
        code = guest.wait()''')
with tempfile.TemporaryDirectory() as temp:
    private=Path(temp)/".pocket-twin"
    private.mkdir()
    (private/"arm64.zip").symlink_to(Path(os.environ["POCKET_TWIN_ARM_ZIP"]).resolve(strict=True))
    rt=subprocess.run([sys.executable,"-c",script,"0","arm64","3072","off",profile,"tcg",mode],env={**os.environ,"HOME":temp},input=secrets.token_hex(32).encode(),timeout=900)
    print((private/"latest.log").read_text()[-6000:])
    rt.check_returncode()
