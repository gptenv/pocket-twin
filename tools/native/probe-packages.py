"""Fetch the Android NDK package index and inspect the emulator dependency set."""
import gzip, hashlib, pathlib, re, subprocess, sys, urllib.request
root=pathlib.Path(sys.argv[1]).resolve();root.mkdir(parents=True,exist_ok=True)
arch=sys.argv[2]
origin="https://packages.termux.dev/apt/termux-main/"
ref="9c323cc536142546860dade8d637b2bb2306be4d"
def download(url,dst):
    subprocess.run(["curl","--fail","--location","--retry","3","--silent","--show-error",url,"-o",str(dst)],check=True)
    return dst
keys=root/"keys";keys.mkdir(exist_ok=True)
for name in ["agnostic-apollo","grimler","kcubeterm","landfillbaby","mradityaalok","2096779623","thunder-coding","termux-autobuilds"]:
    download(f"https://raw.githubusercontent.com/termux/termux-packages/{ref}/packages/termux-keyring/{name}.gpg",keys/(name+".gpg"))
release=download(origin+"dists/stable/InRelease",root/"InRelease")
subprocess.run(["gpgv",*sum([["--keyring",str(p)] for p in keys.glob("*.gpg")],[]),str(release)],check=True)
rel=release.read_text()
path=f"main/binary-{arch}/Packages.gz"
match=re.search(r"^ ([0-9a-f]{64})\s+(\d+)\s+"+re.escape(path)+r"$",rel,re.M)
if not match:raise RuntimeError("Signed package index missing")
idx=download(origin+"dists/stable/"+path,root/"Packages.gz").read_bytes()
assert len(idx)==int(match[2]) and hashlib.sha256(idx).hexdigest()==match[1]
packages={}
for block in gzip.decompress(idx).decode().strip().split("\n\n"):
    fields=dict(line.split(": ",1) for line in block.splitlines() if ": " in line and not line.startswith(" "))
    if "Package" in fields:packages[fields["Package"]]=fields
wanted=["qemu-system-aarch64-headless","qemu-utils","qemu-common"]
selected={}
while wanted:
    name=wanted.pop()
    if name in selected:continue
    if name not in packages:raise RuntimeError("Missing "+name)
    pkg=packages[name];selected[name]=pkg
    print("package",name,pkg["Version"],pkg.get("Depends",""),flush=True)
    for dep in (pkg.get("Pre-Depends","")+","+pkg.get("Depends","")).split(","):
        choices=[m.group() for d in dep.split("|") if (m:=re.match(r"[\w.+-]+",d.strip()))]
        if choices:
            match=next((c for c in choices if c in packages),None)
            if not match:raise RuntimeError("Missing dependency "+dep)
            wanted.append(match)
import json
(root/"package-lock.json").write_text(json.dumps(selected,indent=2))
for pkg in selected.values():
    dst=root/(pkg["Package"]+".deb")
    download(origin+pkg["Filename"].removeprefix("./"),dst)
    assert hashlib.sha256(dst.read_bytes()).hexdigest()==pkg["SHA256"]
    subprocess.run(["dpkg-deb","-x",str(dst),str(root/"root")],check=True)
prefix=root/"root/data/data/com.termux/files/usr"
if not prefix.exists():raise RuntimeError("Termux package layout changed")
for p in [prefix/"bin/qemu-system-aarch64",prefix/"bin/qemu-img",prefix/"bin/qemu-io"]:
    subprocess.run(["file",str(p)],check=True)
    subprocess.run(["readelf","-d",str(p)],check=True)
print("Firmware:", [p.name for p in (prefix/"share/qemu").glob("*fd")])
print("lib count",len(list((prefix/"lib").glob("*.so*"))))
