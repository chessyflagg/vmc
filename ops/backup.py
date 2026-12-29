#!/usr/bin/env python3
"""VMC private backup and restore. Restores only to a new directory; never publishes backups."""
from __future__ import annotations
import argparse, contextlib, dataclasses, hashlib, json, os, re, shlex, shutil, socket, subprocess, sys, tarfile, tempfile, time
from pathlib import Path, PurePosixPath
import backup_manifest

PAT = re.compile(r"^(?:pre-[a-zA-Z0-9-]+|auto|manual)-([0-9]{8}-[0-9]{6})\.tar\.gz$")
DEFAULT = {"root": ".", "backup_dir": "backups", "keep": 2, "profile": "vmc", "mode": "offline", "schedule_hours": [4,5,6,7], "schedule_minute": 5, "min_free_gib": 2, "extra_paths": [], "live": {"expected_host": "", "tmux_socket": "volcano-wasteland", "tmux_session": "wasteland", "port": 25565}}

def require(ok,message):
    if not ok: raise ValueError(message)
def digest(p):
    with Path(p).open("rb") as f:return hashlib.file_digest(f,"sha256").hexdigest()
def stamp():return time.strftime("%Y%m%d-%H%M%S")
def sidecar(p):return p.with_name(p.name+".sha256")
def props(p):
    return dict(line.strip().split("=",1) for line in p.read_text(encoding="utf-8",errors="replace").splitlines() if "=" in line and not line.lstrip().startswith(("#","!")))
def relpath(name):
    require(isinstance(name,str) and name and "\\" not in name and ":" not in name,"invalid relative path")
    p=PurePosixPath(name);require(not p.is_absolute() and ".." not in p.parts and p.parts,"invalid relative path: "+name)
    return Path(*p.parts)

@dataclasses.dataclass(frozen=True)
class Settings:
    root: Path
    backup_dir: Path
    keep: int
    profile: str
    mode: str
    schedule_hours: list
    schedule_minute: int
    min_free_gib: float
    extra_paths: list
    live: dict
    config_path: Path|None

def settings(root=None,config=None):
    path=Path(config).resolve() if config else (Path(root).resolve()/"backup-config.json" if root else None)
    if config:require(path.is_file(),"backup config does not exist")
    d=json.loads(path.read_text(encoding="utf-8")) if path and path.is_file() else {}
    require(isinstance(d,dict) and not(set(d)-set(DEFAULT)),"unknown backup configuration key")
    v=DEFAULT|d; live=DEFAULT["live"]|v["live"]
    require(set(live)==set(DEFAULT["live"]),"unknown live setting")
    origin=path.parent if path else Path.cwd(); target=(Path(root) if root else origin/Path(v["root"])).resolve()
    bd=(target/Path(v["backup_dir"])).resolve()
    require(target.is_dir() and bd!=target and not target.is_relative_to(bd),"backup directory cannot be the instance or its parent")
    require(type(v["keep"]) is int and v["keep"]>=1,"keep must be positive")
    require(v["profile"] in {"vmc","instance"} and v["mode"] in {"offline","live"},"invalid backup profile/mode")
    require(v["schedule_hours"] and all(type(i) is int and 0<=i<=23 for i in v["schedule_hours"]) and type(v["schedule_minute"]) is int and 0<=v["schedule_minute"]<=59,"invalid schedule")
    require(type(v["min_free_gib"]) in (float,int) and v["min_free_gib"]>=0,"invalid minimum free space")
    require(type(v["extra_paths"]) is list,"extra_paths must be a list")
    for p in v["extra_paths"]:relpath(p)
    require(type(live["port"]) is int and 1<=live["port"]<=65535 and all(isinstance(live[k],str) and re.fullmatch(r"[A-Za-z0-9_.-]*",live[k]) for k in ("expected_host","tmux_socket","tmux_session")) and live["tmux_session"] and live["tmux_socket"],"invalid live settings")
    return Settings(target,bd,v["keep"],v["profile"],v["mode"],v["schedule_hours"],v["schedule_minute"],v["min_free_gib"],v["extra_paths"],live,path if path and path.is_file() else None)

def core_world(root):
    p=props(root/"server.properties");name=p.get("level-name","world").strip()
    rp=relpath(name);require(len(rp.parts)==1,"level-name must be a single folder")
    return str(rp)

def selected(s):
    root=s.root;world=core_world(root)
    base=[world,"plugins","paper.jar","server.properties"]
    for n in base:require((root/n).exists(),"missing core entry: "+n)
    require((root/world/"level.dat").is_file(),"missing level.dat")
    if s.profile=="vmc":base=backup_manifest.targets(root)
    else:
        base+=list(backup_manifest.OPTIONAL)+["data-storage",world+"_nether",world+"_the_end","daily-backup.py","backup.py","backup_manifest.py","guide/content","guide/assets","guide/packs","guide/skins",*backup_manifest.GUIDE_MODULES,"guide/serve.sh","guide/tick.sh","guide/httpd.conf","guide/README.md"]
        base=[x for x in base if (root/x).exists()]
    base+=["backup.py","backup-config.json"] if (root/"backup.py").is_file() else []
    base=[x for x in base if (root/x).exists()]+s.extra_paths
    result=[]
    for name in dict.fromkeys(base):
        p=root/relpath(name)
        require(p.exists() and p.resolve()==p,"missing or symlinked selected entry: "+name)
        require(not s.backup_dir.is_relative_to(p) and not p.is_relative_to(s.backup_dir),"backup output overlaps selected data: "+name)
        if not any(p.is_relative_to(root/x) for x in result):result.append(name)
    return result

def listed(directory):
    if not directory.is_dir():return []
    return sorted((p for p in directory.iterdir() if p.is_file() and not p.is_symlink() and PAT.fullmatch(p.name)),key=lambda p:PAT.fullmatch(p.name)[1],reverse=True)
def expected(p,explicit=None):
    value=explicit
    if sidecar(p).is_file() and not sidecar(p).is_symlink():
        parts=sidecar(p).read_text(encoding="utf-8").split();require(parts,"empty checksum sidecar");v=parts[0]
        require(explicit is None or explicit.lower()==v.lower(),"provided checksum differs from sidecar")
        value=v
    if value:require(re.fullmatch(r"[a-fA-F0-9]{64}",value),"invalid checksum")
    return value.lower() if value else None

def checked(p,explicit=None,allow_missing=False):
    e=expected(p,explicit);require(e is not None or allow_missing,"checksum missing; supply --sha256 or explicitly allow an unchecked legacy archive")
    h=digest(p);require(e is None or h==e,"SHA256 mismatch: "+p.name);return h,e is not None

def verified(p):
    try:return checked(p)[1]
    except (OSError,ValueError,IndexError):return False

def rotate(directory,keep=2,dry=False):
    files=listed(directory); retained=files[:keep]
    if len(files)>keep:
        require(len(retained)==keep and all(verified(p) for p in retained),"retained backup checksum failed; no deletion")
        for p in files[keep:]:
            require(p.resolve().parent==directory.resolve(),"archive outside backup directory")
            print(("WOULD_REMOVE " if dry else "REMOVE ")+p.name,flush=True)
            if not dry:p.unlink();sidecar(p).unlink(missing_ok=True)
    return retained

def safe_member(m):
    n=m.name.removeprefix("./").rstrip("/");relpath(n)
    require(m.isfile() or m.isdir() or m.issym() or m.islnk(),"unsupported archive member type")
    return n

def inspect_archive(p):
    names=set();files=0;size=0;world=None
    with tarfile.open(p,"r|gz") as t:
        for m in t:
            n=safe_member(m);names.add(n)
            if m.isfile():files+=1;size+=m.size
            if n=="server.properties" and m.isfile():
                require(m.size<1024*1024,"server.properties too large")
                with t.extractfile(m) as f:
                    lines=f.read().decode("utf-8",errors="replace").splitlines()
                world=next((x.split("=",1)[1].strip() for x in lines if x.startswith("level-name=")),"world")
    require(world is not None and len(relpath(world).parts)==1,"invalid archive world")
    require({"server.properties","paper.jar","plugins",world,world+"/level.dat"}.issubset(names),"archive missing core instance data")
    return {"files":files,"logical_bytes":size,"missing_current_contract":sorted(set(backup_manifest.REQUIRED)-names)}

def make_archive(s,kind="auto"):
    selected_paths=selected(s);s.backup_dir.mkdir(mode=0o700,parents=True,exist_ok=True)
    require(shutil.disk_usage(s.backup_dir).free>=s.min_free_gib*1024**3,"backup destination below configured free-space threshold")
    dest=s.backup_dir/(kind+"-"+stamp()+".tar.gz");tmp=dest.with_name("."+dest.name+".part");require(not dest.exists() and not tmp.exists(),"backup filename already exists")
    try:
        if os.name=="posix" and shutil.which("tar") and shutil.which("gzip"):
            prefix=["nice","-n","10","ionice","-c3"] if shutil.which("nice") and shutil.which("ionice") else []
            subprocess.run([*prefix,"tar","-I","gzip -1","-cf",str(tmp),"--",*selected_paths],cwd=s.root,check=True,timeout=600)
        else:
            with tarfile.open(tmp,"x:gz",compresslevel=1) as t:
                for name in selected_paths:t.add(s.root/name,arcname=name)
        # Existing strict VMC contract, otherwise verify core world metadata.
        if s.profile=="vmc":backup_manifest.verify_archive(tmp,selected_paths)
        else:inspect_archive(tmp)
        h=digest(tmp);os.replace(tmp,dest);sha_tmp=sidecar(dest).with_suffix(".sha256.part");sha_tmp.write_text(h+"  "+dest.name+"\n",encoding="utf-8");os.replace(sha_tmp,sidecar(dest));return dest
    finally:tmp.unlink(missing_ok=True)

def stopped(s):
    # Cold snapshots only. Never launch/stop a server from the portable offline mode.
    p=props(s.root/"server.properties");port=int(p.get("server-port",25565));addresses={"127.0.0.1","::1"}
    if p.get("server-ip","").strip():addresses.add(p["server-ip"].strip())
    for host in addresses:
        try:
            with socket.create_connection((host,port),timeout=.25):raise ValueError("server port responds; stop it before backing up")
        except (ConnectionRefusedError,TimeoutError,OSError):pass
    if Path("/proc").is_dir():
        for p in Path("/proc").iterdir():
            if not p.name.isdigit():continue
            try:
                if (p/"cwd").resolve(strict=True)==s.root and (p/"comm").read_text().strip().lower().startswith("java"):raise ValueError("Java is still running in instance directory")
            except (FileNotFoundError,PermissionError,ProcessLookupError):pass

@contextlib.contextmanager
def backup_lock(directory):
    directory.mkdir(mode=0o700,parents=True,exist_ok=True)
    with (directory/".vmc-backup.lock").open("a+b") as f:
        if os.name=="nt":
            import msvcrt
            if f.tell()==0:f.write(b"0");f.flush()
            f.seek(0)
            try:msvcrt.locking(f.fileno(),msvcrt.LK_NBLCK,1)
            except OSError as e:raise ValueError("another backup is active") from e
        else:
            import fcntl
            try:fcntl.flock(f,fcntl.LOCK_EX|fcntl.LOCK_NB)
            except BlockingIOError as e:raise ValueError("another backup is active") from e
        yield  # closing the descriptor releases the lock, including after a crash

def restore(archive,target,explicit=None,allow_missing=False):
    target=Path(target).absolute();require(not os.path.lexists(target),"restore destination already exists; choose a new directory")
    require(target.parent.is_dir(),"restore destination parent must exist")
    require(not any((p/"server.properties").is_file() for p in target.parents),"restore target must not be inside another game instance")
    h,matched=checked(archive,explicit,allow_missing)
    # Python 3.12+ or a supported security-update version of 3.11 with data filter.
    require(hasattr(tarfile,"data_filter"),"restore requires Python 3.12+ (safe tar extraction filter)")
    with tempfile.TemporaryDirectory(prefix=".vmc-restore-",dir=target.parent) as td:
        stage=Path(td)/"instance";stage.mkdir(mode=0o700)
        count=0
        with tarfile.open(archive,"r|gz") as t:
            for member in t:
                safe_member(member);t.extract(member,stage,filter="data");count+=1
        world=core_world(stage)
        require((stage/world/"level.dat").is_file() and (stage/"plugins").is_dir() and (stage/"paper.jar").is_file(),"restored core files missing")
        # No host-specific archived launcher is invoked; preserve all gameplay and player state.
        info=stage/".vmc-restore.json";require(not info.exists(),"reserved restore metadata path occupied")
        info.write_text(json.dumps({"archive":archive.name,"sha256":h,"checksum_matched":matched,"entries":count,"restored_at":time.strftime("%FT%T%z"),"startup":"not started; use Java matching Paper, review network configuration"},indent=2)+"\n",encoding="utf-8")
        require(not os.path.lexists(target),"restore target appeared during archive extraction");stage.rename(target)
    return count,matched

def cron_marker(s):return "# VMC_BACKUP_"+hashlib.sha256(str(s.root).encode()).hexdigest()[:12]

def cron_line(s):
    script=Path(__file__).resolve();command=[sys.executable,"-B",str(script),"--root",str(s.root)]
    if s.config_path:command+=["--config",str(s.config_path)]
    command += ["create","--auto"]
    redirect=str(s.root/".maintenance/backup.log")
    require(not any(c in x for x in [*command,redirect] for c in ("%","\n","\r")),"path contains special cron character")
    return f"{s.schedule_minute} {','.join(map(str,sorted(set(s.schedule_hours))))} * * * "+shlex.join(command)+" >>"+shlex.quote(redirect)+" 2>&1 "+cron_marker(s)

def install_schedule(s):
    require(os.name=="posix" and shutil.which("crontab"),"crontab installation requires Linux")
    result=subprocess.run(["crontab","-l"],capture_output=True,text=True)
    require(result.returncode==0 or (result.returncode==1 and not result.stdout and "no crontab" in result.stderr.lower()),"cannot read existing crontab; no edits")
    old=result.stdout.splitlines();marker=cron_marker(s)
    legacy="cd "+shlex.quote(str(s.root))+" && /usr/bin/python3 daily-backup.py"
    lines=[l for l in old if not (l.rstrip().endswith(marker) or (not l.lstrip().startswith("#") and legacy in l))]
    (s.root/".maintenance").mkdir(mode=0o700,exist_ok=True)
    lines.append(cron_line(s));text="\n".join(lines)+"\n"
    subprocess.run(["crontab","-"],input=text,text=True,check=True)
    print("SCHEDULE_INSTALLED")

def cli():
    p=argparse.ArgumentParser(description=__doc__); p.add_argument("--root",type=Path);p.add_argument("--config",type=Path);sub=p.add_subparsers(dest="action",required=True)
    c=sub.add_parser("create",help="backup offline instance or use configured live adapter");c.add_argument("--auto",action="store_true");c.add_argument("--stopped",action="store_true",help="confirm server is stopped (offline mode only)")
    sub.add_parser("list");v=sub.add_parser("verify");v.add_argument("archive",type=Path);v.add_argument("--sha256");v.add_argument("--allow-unverified",action="store_true")
    q=sub.add_parser("restore");q.add_argument("archive",type=Path);q.add_argument("--target",type=Path,required=True);q.add_argument("--sha256");q.add_argument("--allow-unverified",action="store_true")
    sc=sub.add_parser("schedule",help="print configured cron entry; optionally install the one managed entry");sc.add_argument("--install",action="store_true")
    sub.add_parser("paths",help="print selected backup paths only")
    a=p.parse_args()
    if a.action=="restore":
        n,match=restore(a.archive.resolve(),a.target,a.sha256,a.allow_unverified);print("RESTORE_OK",a.target,"entries",n,"verified checksum",match);print("Start only after reviewing instance networking; Java 25: java -Xms2G -Xmx6G -jar paper.jar --nogui");return
    if a.action=="verify":
        h,match=checked(a.archive.resolve(),a.sha256,a.allow_unverified);print(json.dumps({"archive":a.archive.name,"sha256":h,"checksum_matched":match,**inspect_archive(a.archive.resolve())},ensure_ascii=False));return
    s=settings(a.root,a.config)
    if a.action=="paths":print(json.dumps(selected(s),ensure_ascii=False,indent=2))
    elif a.action=="list":
        for p in listed(s.backup_dir):print(p.name,p.stat().st_size,"checksum" if sidecar(p).is_file() else "checksum missing")
    elif a.action=="schedule":
        if a.install:install_schedule(s)
        else:print(cron_line(s))
    elif a.action=="create":
        if s.mode=="live":
            require(not a.stopped,"--stopped is for offline mode")
            script=Path(__file__).with_name("daily_backup_live.py");script=script if script.is_file() else s.root/"daily-backup.py"
            require(script.is_file(),"Linux live adapter not installed")
            cmd=[sys.executable,"-B",str(script),"--root",str(s.root)]
            if s.config_path:cmd += ["--config",str(s.config_path)]
            if not a.auto:cmd.append("--manual")
            subprocess.run(cmd,cwd=s.root,check=True)
        else:
            require(a.stopped or a.auto,"stop server first and pass --stopped (offline profile)");stopped(s)
            with backup_lock(s.backup_dir):
                if a.auto and any(PAT.fullmatch(f.name)[1].startswith(time.strftime("%Y%m%d")) and sidecar(f).is_file() for f in listed(s.backup_dir)):
                    print("SKIP completed today");return
                p=make_archive(s,"auto" if a.auto else "manual");print("BACKUP_OK",p.name,p.stat().st_size);rotate(s.backup_dir,s.keep)
if __name__=="__main__":
    try:
        os.umask(0o077);cli()
    except (ValueError,OSError,tarfile.TarError,subprocess.SubprocessError) as e:
        print("ERROR",str(e),file=sys.stderr);raise SystemExit(1)
