"""Bundle Android-native ELF programs and their actual DT_NEEDED closure.

Uses only packages whose bytes match the signed Termux package index. Programs
are installed as native libraries so Android maps them from the signed APK's
read-only code directory. No executable is copied to app-writable storage.
"""
import hashlib, json, os, pathlib, re, shutil, subprocess, sys, tarfile
from collections import defaultdict
root=pathlib.Path(sys.argv[1]).resolve()
dest=pathlib.Path(sys.argv[2]).resolve()
assets=pathlib.Path(sys.argv[3]).resolve()
prefix=root/"root/data/data/com.termux/files/usr"
dest.mkdir(parents=True,exist_ok=True)
assets.mkdir(parents=True,exist_ok=True)
# Libraries supplied by public Android NDK. Resolve all other dependencies
# from the checked packages, including any names shared by desktop Linux.
system={"libc.so","libm.so","libdl.so","liblog.so","libandroid.so","libz.so","libEGL.so",
        "libGLESv2.so","libOpenSLES.so","libvulkan.so","libjnigraphics.so","libmediandk.so",
        "libaaudio.so"}
def out(*args):return subprocess.check_output(args,text=True)
def needed(p):return re.findall(r"\(NEEDED\).*?\[([^\]]+)\]",out("readelf","-d",str(p)))
lib=prefix/"lib"
items={}
def visit(p,name):
    p=p.resolve(strict=True)
    if name in items:return
    if not p.is_file() or not str(p).startswith(str(prefix)+"/"):raise ValueError("Bad ELF path "+str(p))
    items[name]=(p,needed(p))
    for dep in items[name][1]:
        if dep in system:continue
        leaf=pathlib.Path(dep).name
        if not re.fullmatch(r"[A-Za-z0-9_.+-]+",leaf):raise ValueError(dep)
        path=lib/leaf
        if not path.exists():raise ValueError("Missing ELF dependency "+dep+" of "+name)
        visit(path,"libptdep_"+hashlib.sha256(leaf.encode()).hexdigest()[:16]+".so")
for prog in ("qemu-system-aarch64","qemu-img","qemu-io"):
    visit(prefix/"bin"/prog,"libpt_"+prog.replace("-","_")+".so")
for name,(p,deps) in items.items():
    target=dest/name
    shutil.copyfile(p,target)
    target.chmod(0o755)
    args=["patchelf","--page-size","16384","--set-rpath","$ORIGIN"]
    if name.startswith("libptdep_"):
        args+=["--set-soname",name]
    for dep in deps:
        if dep not in system:
            leaf=pathlib.Path(dep).name
            args+=["--replace-needed",dep,"libptdep_"+hashlib.sha256(leaf.encode()).hexdigest()[:16]+".so"]
    subprocess.run([*args,str(target)],check=True)
    for d in needed(target):
        if d not in system and d not in items:raise ValueError("Unresolved dependency "+d)
    print(name,p.name,target.stat().st_size,flush=True)
    # Verify ELF machine and page alignment after rewriting.
    loads=[ln for ln in out("readelf","-Wl",str(target)).splitlines() if ln.strip().startswith("LOAD ")]
    if not loads or any(int(ln.split()[-1],16)<16384 for ln in loads):
        raise RuntimeError(f"{name} has a LOAD segment incompatible with Android's 16 KiB pages")
firmware=prefix/"share/qemu"
for name in ("edk2-aarch64-code.fd","edk2-arm-vars.fd"):
    p=firmware/name
    if not p.is_file():raise RuntimeError("Missing firmware "+name)
    shutil.copyfile(p,assets/name)
# Retain additional QEMU ROMs and fonts for the selected machine.
for p in firmware.iterdir():
    if p.is_file() and not p.name.endswith(".fd") and p.stat().st_size<8*1024*1024:
        shutil.copyfile(p,assets/p.name)
# Retain package versions, hashes and original license notices.
shutil.copyfile(root/"package-lock.json",assets/"package-lock.json")
shutil.copyfile(root/"InRelease",assets/"InRelease")
licenses=assets/"licenses";licenses.mkdir(exist_ok=True)
for directory in (prefix/"share/doc",prefix/"share/licenses"):
    if directory.is_dir():
        for p in directory.rglob("*"):
            if p.is_file() and not p.is_symlink() and re.search(r"copying|copyright|license|notice",p.name,re.I):
                if p.stat().st_size<2*1024*1024:
                    dst=licenses/directory.name/p.relative_to(directory)
                    dst.parent.mkdir(parents=True,exist_ok=True)
                    shutil.copyfile(p,dst)
# Record ownership of each actual executable/library and the firmware.
paths={str(p.relative_to(root/"root")) for p,_ in items.values()}
paths.update(str((firmware/name).resolve().relative_to(root/"root")) for name in
             ("edk2-aarch64-code.fd","edk2-arm-vars.fd"))
owners=defaultdict(list)
for deb in root.glob("*.deb"):
    proc=subprocess.Popen(["dpkg-deb","--fsys-tarfile",str(deb)],stdout=subprocess.PIPE)
    with tarfile.open(fileobj=proc.stdout,mode="r|*") as tar:
        for member in tar:
            name=member.name.removeprefix("./")
            if name in paths:owners[deb.stem].append(name)
    if proc.wait()!=0:raise RuntimeError("Cannot inspect package "+deb.name)
covered={p for group in owners.values() for p in group}
if not paths<=covered:raise RuntimeError("Missing source ownership "+str(paths-covered))
(assets/"source-owners.json").write_text(json.dumps(dict(owners),indent=2))
print("Bundled",len(items),"native files",sum(p.stat().st_size for p in dest.glob("*.so")),"bytes")
