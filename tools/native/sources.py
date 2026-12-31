"""Mirror corresponding source archives and the pinned build/patch recipes.

Run in CI without signing secrets. A missing source or mismatching checksum is
an error, so public native APK publication can be gated on this artifact.
"""
import hashlib,json,os,pathlib,re,shlex,subprocess,sys,tarfile,tempfile
from concurrent.futures import ThreadPoolExecutor
bundle=pathlib.Path(sys.argv[1]).resolve()
out=pathlib.Path(sys.argv[2]).resolve()
out.mkdir(parents=True,exist_ok=True)
ref="9c323cc536142546860dade8d637b2bb2306be4d"
def fetch(url,path):
    subprocess.run(["curl","--fail","--location","--retry","3","--silent","--show-error",url,"-o",str(path)],check=True)
archive=out/"termux-build-recipes.tar.gz"
fetch("https://github.com/termux/termux-packages/archive/"+ref+".tar.gz",archive)
work=out/"source";work.mkdir(exist_ok=True)
with tempfile.TemporaryDirectory() as temp:
    root=pathlib.Path(temp)
    with tarfile.open(archive) as tar:tar.extractall(root,filter="data")
    tree=next(root.glob("termux-packages-*"))
    names=set()
    for abi in ("arm64-v8a","x86_64"):
        d=bundle/("assets-"+abi)
        names.update(json.loads((d/"source-owners.json").read_text()))
    locks=json.loads((bundle/"assets-arm64-v8a/package-lock.json").read_text())
    recipes={}
    for name in names:
        candidates=[p for parent in ("packages","root-packages","x11-packages")
            if (p:=tree/parent/name/"build.sh").exists()]
        if not candidates:
            candidates=[p.parent/"build.sh" for p in tree.glob("packages/*/"+name+".subpackage.sh")]
        if not candidates:raise RuntimeError("Cannot find pinned source recipe for "+name)
        recipe=candidates[0]
        recipes.setdefault(recipe,[]).append(name)
    records=[]
    # Recipes define archive URLs, checksums, licenses and versions. Run only
    # their top-level variable declarations in an isolated shell.
    for recipe,pkgs in sorted(recipes.items()):
        # These build functions are definitions, never called here.
        script=r'''
TERMUX_ARCH=aarch64
TERMUX_PKG_BUILDER_DIR="$1"
TERMUX_SCRIPTDIR="$2"
TERMUX_PREFIX=/data/data/com.termux/files/usr
TERMUX_APP_PACKAGE=com.termux
TERMUX_PKG_API_LEVEL=24
TERMUX_PKG_VERSION=""
TERMUX_PKG_REVISION=0
TERMUX_PKG_SRCURL=()
TERMUX_PKG_SHA256=()
TERMUX_PKG_LICENSE=""
source "$1/build.sh" >/dev/null
printf '%s\0' "${TERMUX_PKG_VERSION[0]}" "$TERMUX_PKG_REVISION" "$TERMUX_PKG_LICENSE" "${#TERMUX_PKG_SRCURL[@]}" "${TERMUX_PKG_SRCURL[@]}" "${TERMUX_PKG_SHA256[@]}"
'''
        raw=subprocess.check_output(["bash","-c",script,"source-metadata",str(recipe.parent),str(tree)],cwd=recipe.parent)
        info=raw.decode().split("\0")[:-1]
        version,revision,license,count=info[:4]
        count=int(count);urls=info[4:4+count];checks=info[4+count:]
        # All subpackages share the parent's verified build.
        expected=version+("-"+revision if revision not in ("","0") else "")
        for pkg in pkgs:
            actual=locks[pkg]["Version"]
            if actual!=expected:raise RuntimeError(f"Source snapshot version mismatch: {pkg} binary {actual}, recipe {expected}")
        if not urls or urls==[""]:
            # A recipe with checked-in source requires no separate archive.
            records.append(dict(packages=pkgs,recipe=str(recipe.relative_to(tree)),version=expected,license=license,archives=[]))
            continue
        if len(checks)!=len(urls):raise RuntimeError("Missing source checksum: "+str(recipe))
        archives=[]
        for i,(url,sha) in enumerate(zip(urls,checks)):
            if not re.fullmatch("[a-f0-9]{64}",sha):raise RuntimeError("Unpinned source archive: "+url)
            name=sha[:16]+"-"+pathlib.PurePosixPath(url.split("?")[0]).name
            if not re.fullmatch(r"[A-Za-z0-9._+:-]+",name):raise RuntimeError("Unexpected archive name")
            archives.append(dict(url=url,sha256=sha,file="source/"+name))
        records.append(dict(packages=pkgs,recipe=str(recipe.relative_to(tree)),version=expected,license=license,archives=archives))
    mirrors={a["sha256"]:a for r in records for a in r["archives"]}
    def mirror(a):
        dest=out/a["file"]
        fetch(a["url"],dest)
        hasher=hashlib.sha256()
        with dest.open("rb") as f:
            while block:=f.read(1<<20):hasher.update(block)
        if hasher.hexdigest()!=a["sha256"]:raise RuntimeError("Source checksum mismatch "+a["url"])
        print("Source mirrored",dest.name,flush=True)
    with ThreadPoolExecutor(max_workers=6) as pool:list(pool.map(mirror,mirrors.values()))
    (out/"source-map.json").write_text(json.dumps(dict(recipe_commit=ref,components=records),indent=2))
    for abi in ("arm64-v8a","x86_64"):
        import shutil
        shutil.copytree(bundle/("assets-"+abi),out/("provenance-"+abi),ignore=shutil.ignore_patterns("*.fd","*.rom","*.bin"),dirs_exist_ok=True)
print("Complete source manifest with",len(records),"recipes and",len(mirrors),"archives")
