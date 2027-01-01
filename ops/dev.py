#!/usr/bin/env python3
"""Local developer tools. Never operate on a production Minecraft instance."""
import argparse, hashlib, json, os, re, shutil, socket, subprocess, sys, tempfile, urllib.request, zipfile
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
LOCK = ROOT/"dev/server-lock.json"
MARK = ".vmc-dev.json"
UA = "vmc-dev-setup/1.0 (https://github.com/chessyflagg/vmc)"

def require(ok,msg):
    if not ok: raise SystemExit(msg)
def digest(p):
    with p.open("rb") as f: return hashlib.file_digest(f,"sha256").hexdigest()
def within(a,b): return a==b or b in a.parents
def jsonfile(p): return json.loads(p.read_text(encoding="utf-8"))
def save(p,d): p.write_text(json.dumps(d,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
def valid_name(s): return isinstance(s,str) and re.fullmatch(r"[A-Za-z0-9_.+-]+\.jar",s) is not None
def valid_sha(s): return isinstance(s,str) and re.fullmatch(r"[0-9a-f]{64}",s) is not None
def yaml_module():
    try: import yaml; return yaml
    except ImportError: raise SystemExit("PyYAML missing; install dev/requirements.txt in your Python environment")
def manifest():
    d=jsonfile(LOCK); require(d.get("schema")==1,"dev lock schema")
    require(d["paper"]["version"]=="26.4.1" and valid_sha(d["paper"]["sha256"]),"Paper version/hash invalid")
    names={}
    for item in d["plugins"]:
        require(re.fullmatch(r"[A-Za-z0-9_-]+",item["name"]) and item["name"] not in names
                and valid_name(item["file"]) and valid_sha(item["sha256"]),"invalid/duplicate plugin lock")
        names[item["name"]]=item
    require(len({r["file"] for r in names.values()})==len(names),"duplicate jar filename")
    for r in names.values():
        require(all(n in names for n in r["requires"]),"missing hard dependency of "+r["name"])
    locks=dep_entries()
    byfile={r["file"]:r for r in names.values()}
    for x in locks:
        if x["layout"].startswith("plugins/"):
            require(x["file"] in byfile and byfile[x["file"]]["sha256"]==x["sha256"],
                    "runtime / compile-lock mismatch: "+x["file"])
    return d,names
def dep_entries():
    a=jsonfile(ROOT/"build/dependencies.lock.json")["dependencies"]
    b=jsonfile(ROOT/"build/optional-plugins.lock.json")["extra_dependencies"]
    ids={}
    for r in a+b:
        require(valid_name(r["file"]) and valid_sha(r["sha256"]),"invalid build lock")
        rel=Path(r["layout"]);require(not rel.is_absolute() and ".." not in rel.parts,"unsafe lock layout")
        if r["file"] in ids:require(ids[r["file"]]["sha256"]==r["sha256"],"inconsistent build lock")
        ids[r["file"]]=r
    return list(ids.values())
def devroot(path,new=False):
    p=path.resolve()
    require(not within(p,ROOT) and not within(ROOT,p),"developer instance must be outside source checkout")
    require(not (p/"server.properties").exists() and not (p/"wasteland").exists(),"refusing a game-instance root")
    if new:
        require(not p.exists() or (p.is_dir() and not any(p.iterdir())),"choose a new empty development directory")
    else:
        require((p/MARK).is_file() and not (p/MARK).is_symlink(),"not a setup-dev directory")
    return p
def locate(asset_roots,name,sha,layout=None):
    for root in asset_roots:
        for p in [root/name,root/"plugins"/name,root/(layout or name)]:
            if p.is_file() and not p.is_symlink() and digest(p)==sha:return p
            if not p.exists() and p.parent.is_dir() and p.suffix.lower()==".jar":
                matches=[q for q in p.parent.iterdir() if q.name.casefold()==p.name.casefold()]
                if len(matches)==1 and matches[0].is_file() and not matches[0].is_symlink() and digest(matches[0])==sha:return matches[0]
    return None
def java_path(jdk,compiler=False):
    binname="javac" if compiler else "java"
    if os.name=="nt":binname+=".exe"
    exe=(jdk.resolve()/"bin"/binname) if jdk else shutil.which(binname)
    require(exe and Path(exe).is_file(),f"{binname}25 not found; set --jdk or PATH")
    r=subprocess.run([str(exe),"-version"],capture_output=True,text=True,check=True)
    require(re.search(r"\b(?:javac\s+|(?:openjdk|java)\s+version\s+\")25(?:[.\s\"]|$)",r.stdout+r.stderr) is not None,
            f"{binname}: Java 25 required")
    return str(exe)
def free_port(port):
    require(1024<=port<=65535 and port not in (25565,25575),"choose an isolated non-production port")
    try:
        with socket.socket() as s:s.bind(("127.0.0.1",port))
    except OSError:raise SystemExit("local dev port already in use")
def paper_download(dst,paper):
    # Only the exact official pinned object, not "latest" or a third-party redirect.
    url=paper["url"]
    require(url.startswith("https://fill-data.papermc.io/v1/objects/"+paper["sha256"]+"/"),"unapproved Paper download origin")
    tmp=dst.with_name(".paper-download.part")
    try:
        req=urllib.request.Request(url,headers={"User-Agent":UA})
        with urllib.request.urlopen(req,timeout=30) as r,tmp.open("xb") as f:
            require(r.geturl()==url,"unexpected download redirect")
            total=0
            while True:
                b=r.read(1024*1024)
                if not b:break
                total+=len(b);require(total<=paper["size"],"download size exceeded");f.write(b)
        require(total==paper["size"] and digest(tmp)==paper["sha256"],"Paper download hash/size mismatch")
        tmp.replace(dst)
    finally:
        if tmp.exists():tmp.unlink()
def plugin_meta(jar):
    yaml=yaml_module()
    with zipfile.ZipFile(jar) as z:
        n=next((x for x in ("plugin.yml","paper-plugin.yml") if x in z.namelist()),None)
        require(n is not None,"not a Paper plugin: "+jar.name)
        d=yaml.safe_load(z.read(n))
    hard=list(d.get("depend") or [])
    if isinstance(d.get("dependencies"),dict):
        hard.extend(k for k,v in (d["dependencies"].get("server",{}) or {}).items()
                    if isinstance(v,dict) and v.get("required",True))
    return str(d["name"]),str(d["version"]),set(hard)
def candidate_jars(path):
    if path is None:return {}
    m=path.resolve(); require(m.name=="candidate-manifest.json","use prepare-release manifest")
    d=jsonfile(m);require(d.get("schema")=="vmc-maintenance-candidate-v1" and d.get("status")=="candidate-only",
                          "candidate schema/status")
    found={}
    for rel,row in d["files"].items():
        r=Path(rel);require(not r.is_absolute() and ".." not in r.parts,"unsafe candidate path")
        f=m.parent/r; require(within(f.resolve(),m.parent) and f.is_file() and not f.is_symlink() and f.stat().st_size==row["size"] and digest(f)==row["sha256"],
                               "candidate file changed: "+rel)
        if f.suffix.lower()==".jar":
            name,version,hard=plugin_meta(f);require(name not in found,"duplicate candidate plugin "+name)
            found[name]={"path":f,"version":version,"requires":hard,"sha256":row["sha256"]}
    return found
def order(names,requested):
    ordered=[];visiting=set()
    def add(n):
        require(n in names,"unknown plugin "+n)
        if n in ordered:return
        require(n not in visiting,"cyclic plugin dependency "+n);visiting.add(n)
        for dep in names[n]["requires"]:add(dep)
        visiting.remove(n);ordered.append(n)
    for n in requested:add(n)
    return ordered
def collect_deps(dest,roots,needed=None):
    dest.mkdir(parents=True,exist_ok=True)
    missing=[]
    entries=[d for d in dep_entries() if needed is None or d["file"] in needed]
    for d in entries:
        t=dest/d["file"]
        if t.is_file() and not t.is_symlink() and digest(t)==d["sha256"]:continue
        require(not t.exists(),"dependency target exists but hash changed: "+t.name)
        src=locate(roots,d["file"],d["sha256"],d["layout"])
        if src:shutil.copyfile(src,t)
        else:missing.append(d["file"])
    print("BUILD_DEPENDENCIES",len(entries)-len(missing),"/",len(entries))
    if missing: print("Still needed for full builds:",", ".join(missing))
    return missing
def refresh_deps(dev,assets):
    return collect_deps(dev/"deps",[*assets,dev/"server",dev/"server"/"plugins"])
def setup(a):
    d,names=manifest();dev=devroot(a.root,new=True);free_port(a.port)
    assets=[p.resolve() for p in a.assets]
    require(all(not within(dev,p) and not within(p,dev) for p in assets),"test root must not overlap asset source")
    java_path(a.jdk)
    selected=order(names,a.plugin or [])
    candidates=candidate_jars(a.candidate_manifest)
    chosen=[]
    for name in selected:
        r=names[name]
        if name in candidates:
            c=candidates[name]
            require(c["requires"]==set(r["requires"]),"candidate hard dependencies changed; update lock first: "+name)
            chosen.append((name,r["file"],c["path"],c["sha256"],c["version"]))
        else:
            src=locate(assets,r["file"],r["sha256"],"plugins/"+r["file"])
            require(src is not None,"Missing approved local asset: "+r["file"]+"; source: "+r["source"])
            actual,version,hard=plugin_meta(src)
            require(actual==name and version==r["version"] and hard==set(r["requires"]),"plugin descriptor drift "+name)
            chosen.append((name,r["file"],src,r["sha256"],r["version"]))
    dev.mkdir(parents=True,exist_ok=True);server=dev/"server";server.mkdir(); (server/"plugins").mkdir()
    try:
        paper=d["paper"];dst=server/"paper.jar"
        source=a.paper_jar.resolve() if a.paper_jar else locate(assets,"paper.jar",paper["sha256"])
        if source:
            require(source.is_file() and digest(source)==paper["sha256"] and source.stat().st_size==paper["size"],"Paper jar mismatch")
            shutil.copyfile(source,dst)
        else:
            require(not a.offline,"offline setup needs --paper-jar or approved local paper.jar")
            paper_download(dst,paper)
        installed={}
        for name,file,src,checksum,version in chosen:
            shutil.copyfile(src,server/"plugins"/file)
            require(digest(server/"plugins"/file)==checksum,"copy mismatch")
            installed[name]={"file":file,"sha256":checksum,"version":version}
        props={"server-ip":"127.0.0.1","server-port":str(a.port),"level-name":"vmc_dev_world",
               "online-mode":"false" if a.offline_auth else "true","enable-rcon":"false","enable-query":"false",
               "max-players":"4","view-distance":"5","simulation-distance":"3","spawn-protection":"0",
               "motd":"VMC development sandbox","white-list":"false","level-type":"minecraft:flat","generate-structures":"false"}
        (server/"server.properties").write_text("".join(k+"="+v+"\n" for k,v in props.items()))
        (server/"eula.txt").write_text("# https://aka.ms/MinecraftEULA\neula="+("true" if a.accept_eula else "false")+"\n")
        save(dev/MARK,{"schema":1,"port":a.port,"paper_sha256":paper["sha256"],"plugins":installed})
        refresh_deps(dev,assets)
        print("DEV_READY",dev,"plugins",len(installed),"connect localhost:"+str(a.port))
        if not a.accept_eula:print("Before first launch, read Minecraft EULA and set eula=true yourself if you accept.")
    except Exception:
        print("Setup failed; no production writes. Review/remove only the newly created development directory before retry.",file=sys.stderr);raise

def props(path):
    result={}
    for l in path.read_text().splitlines():
        l=l.strip()
        if not l or l.startswith(("#","!")):continue
        if "=" in l:
            k,v=l.split("=",1);require(k not in result,"duplicate property "+k);result[k]=v
    return result
def server(a):
    dev=devroot(a.root);meta=jsonfile(dev/MARK);s=dev/"server"
    require(s.is_dir() and not s.is_symlink() and (s/"plugins").is_dir() and not (s/"plugins").is_symlink(),
            "invalid dev server layout")
    require(not any(x.is_symlink() or getattr(x,"is_junction",lambda:False)() for x in s.rglob("*")), "dev server must not contain symlink/junction paths")
    d,names=manifest();require(digest(s/"paper.jar")==meta["paper_sha256"]==d["paper"]["sha256"],"Paper lock changed")
    p=props(s/"server.properties");port=meta["port"]
    require(p.get("server-ip")=="127.0.0.1" and p.get("server-port")==str(port) and
            p.get("level-name")=="vmc_dev_world" and p.get("enable-rcon")=="false" and p.get("enable-query")=="false",
            "unsafe server properties; only loopback isolated dev world is allowed")
    free_port(port)
    # Separate per-instance, no production process management. Refuse unregistered plugin files.
    actual={f.name for f in (s/"plugins").iterdir() if f.is_file() and f.suffix.lower()==".jar"}
    require(actual=={v["file"] for v in meta["plugins"].values()},"unregistered or missing dev plugin; use setup-dev")
    for name,item in meta["plugins"].items():
        require(name in names and digest(s/"plugins"/item["file"])==item["sha256"],"plugin lock drift "+name)
    require(a.heap_mib>=1024 and a.heap_mib<=8192,"heap must be 1024–8192 MiB")
    java=java_path(a.jdk)
    cmd=[java,"-Xms512M","-Xmx"+str(a.heap_mib)+"M","-jar",str(s/"paper.jar"),"--nogui"]
    print("DEV_SERVER",s,"127.0.0.1:"+str(port),len(actual),"plugins")
    if a.dry_run: return
    require(props(s/"eula.txt").get("eula")=="true","read/accept Minecraft EULA in this isolated instance before running")
    print("Foreground server: type stop in console to stop it. No production files are used.",flush=True)
    subprocess.run(cmd,cwd=s,check=True)

def invoke(n,*a):subprocess.run([sys.executable,"-B",str(ROOT/n),*map(str,a)],cwd=ROOT,check=True)
def docs_check():
    for n in ("README.md","CONTRIBUTING.md","docs/DEPLOY.md","dev/README.md","fresh/README.md","dev/DEPENDENCIES.md"):
        p=ROOT/n
        for link in re.findall(r"\]\(([^)]+)\)",p.read_text(encoding="utf-8")):
            if "://" in link or link.startswith("#"):continue
            target=link.split("#",1)[0]
            require((p.parent/target).exists(),"broken local doc link: "+n+" -> "+target)
    print("DOC_LINKS_OK")
def changed(base):
    args=["git","-C",str(ROOT),"diff","--name-only",base or "HEAD"]
    paths=set(subprocess.check_output(args,text=True).splitlines())
    paths.update(subprocess.check_output(["git","-C",str(ROOT),"ls-files","--others","--exclude-standard"],text=True).splitlines())
    return paths
def select(paths):
    checks=set()
    for p in paths:
        if p.endswith(".md"):checks.add("docs")
        elif p.startswith("packs/"):checks.add("packs")
        elif p.startswith("fresh/"):checks.add("fresh")
        elif p.startswith("rules/") or p=="guide/content/p3-plan.json":checks.update(("guide","fresh","rules"))
        elif p.startswith("guide/"):checks.add("guide")
        elif p.startswith(("plugins/tp-guard/","locale/","build/optional-")):checks.add("extras")
        elif p.startswith(("plugins/","build/","examples/")):checks.add("core")
        elif p.startswith(("dev/","ops/","patches/","release/",".github/")):checks.add("tools")
        else:checks.add("docs")
    return checks
def check(a):
    manifest()
    selected=set(a.type or ["auto"])
    if "auto" in selected:
        require(selected=={"auto"},"choose auto or specific checks, not both")
        paths=changed(a.base)
        selected=select(paths)
        if a.extra_modules is None and "extras" in selected:
            inferred=[]
            if any(x.startswith("plugins/tp-guard/") for x in paths):inferred.append("tp-guard")
            if any(x.startswith("locale/guide/") for x in paths):inferred.append("guide-locale")
            if any(x.startswith("locale/mechanical/") for x in paths):inferred.append("mechanical-locale")
            if inferred and not any(x.startswith("build/optional-") for x in paths):a.extra_modules=inferred
    print("CHECKS",", ".join(sorted(selected)) or "no changes")
    if "docs" in selected:docs_check()
    if "tools" in selected:
        invoke("ops/release_inventory.py")
        invoke("ops/test_release_flow.py")
        import ast
        for folder in ("ops","dev","fresh","build","patches"):
            for path in (ROOT/folder).rglob("*.py"):ast.parse(path.read_bytes(),filename=str(path))
        print("TOOLS_SYNTAX_OK")
    if "fresh" in selected:invoke("fresh/profile_check.py")
    if "fresh" in selected:yaml_module();invoke("fresh/generate_daily_choices.py")
    if "pure" in selected:invoke("ops/pure_checks.py",*( ["--jdk",a.jdk] if a.jdk else []))
    if "rules" in selected:invoke("ops/rules_check.py")
    if "guide" in selected:
        yaml_module();invoke("guide/test_demo.py")
    with tempfile.TemporaryDirectory(prefix="vmc-dev-check-") as t:
        out=Path(t)
        if "packs" in selected:invoke("packs/build_packs.py","--out",out/"packs")
        if "core" in selected or "extras" in selected:
            mods=a.extra_modules or ["tp-guard","guide-locale","mechanical-locale"]
            progression=a.progression_jar
            full_core="core" in selected or ("extras" in selected and "tp-guard" in mods and progression is None)
            need=set()
            if full_core:need.update(x["file"] for x in jsonfile(ROOT/"build/dependencies.lock.json")["dependencies"])
            if "extras" in selected:
                optional=jsonfile(ROOT/"build/optional-plugins.lock.json")
                need.update(optional["common_dependencies"])
                for mod in mods:need.update(optional["modules"][mod]["dependencies"])
            roots=[p.resolve() for p in a.assets]
            if a.root:
                dev=devroot(a.root);roots.extend([dev/"deps",dev/"server",dev/"server"/"plugins"])
            deps=out/"deps";missing=collect_deps(deps,roots,need)
            require(not missing,"Missing selected build inputs; see dev/DEPENDENCIES.md")
            java=java_path(a.jdk,compiler=True);jdk=Path(java).resolve().parent.parent
            if full_core:
                invoke("build/build.py","--jdk",jdk,"--deps",deps,"--out",out/"core","--verify")
                progression=out/"core"/"progression.jar"
            if "extras" in selected:
                args=["--jdk",jdk,"--deps",deps,"--out",out/"extras","--modules",*mods,"--verify"]
                if progression:args+=["--progression-jar",progression]
                if a.resource_jars:args+=["--resource-jars",a.resource_jars]
                elif a.private_resources:args+=["--private-resources",a.private_resources]
                elif any(m!="tp-guard" for m in mods):
                    args+=["--compile-only"];print("LOCALE COMPILE ONLY: missing private resource input; no deployable locale JAR")
                invoke("build/build-extras.py",*args)
    print("CHECK_COMPLETE; actual game mechanics still require representative isolated play when changed.")

def parser():
    p=argparse.ArgumentParser(description=__doc__); sub=p.add_subparsers(dest="action",required=True)
    s=sub.add_parser("setup-dev",help="create a clean local Paper sandbox and collect reviewed artifacts")
    s.add_argument("--root",type=Path,required=True);s.add_argument("--jdk",type=Path);s.add_argument("--paper-jar",type=Path)
    s.add_argument("--assets",type=Path,action="append",default=[]);s.add_argument("--plugin",action="append",default=[])
    s.add_argument("--candidate-manifest",type=Path);s.add_argument("--offline",action="store_true")
    s.add_argument("--accept-eula",action="store_true",help="only if you have read and accept Minecraft EULA")
    s.add_argument("--offline-auth",action="store_true",help="allow offline connections, loopback only")
    s.add_argument("--port",type=int,default=25589);s.set_defaults(fn=setup)
    v=sub.add_parser("dev-server",help="run only marked loopback dev instance in foreground")
    v.add_argument("--root",type=Path,required=True);v.add_argument("--jdk",type=Path);v.add_argument("--heap-mib",type=int,default=2048)
    v.add_argument("--dry-run",action="store_true");v.set_defaults(fn=server)
    c=sub.add_parser("check",help="select checks based on source changes or explicitly")
    c.add_argument("--type",action="append",choices=("auto","docs","guide","core","extras","packs","tools","fresh","pure","rules"))
    c.add_argument("--base");c.add_argument("--root",type=Path);c.add_argument("--jdk",type=Path);c.add_argument("--assets",type=Path,action="append",default=[])
    c.add_argument("--extra-modules",nargs="+",choices=("tp-guard","guide-locale","mechanical-locale"),default=None)
    c.add_argument("--progression-jar",type=Path)
    r=c.add_mutually_exclusive_group();r.add_argument("--resource-jars",type=Path);r.add_argument("--private-resources",type=Path)
    c.set_defaults(fn=check)
    a=p.parse_args();a.fn(a)
if __name__=="__main__":parser()
