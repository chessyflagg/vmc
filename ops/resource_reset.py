#!/usr/bin/env python3
"""Volcano resource maintenance: fixed key, existing live-backup/sync locks; no filesystem world deletion."""
import argparse, contextlib, fcntl, json, os, pathlib, re, secrets, signal, socket, subprocess, sys, time, tarfile
os.umask(0o077)
KEY="vmc:resource"
REL="wasteland/dimensions/vmc/resource"
TERMINAL={"SUCCESS","FAILED","REJECTED"}

def read(p):return json.loads(p.read_text())
def atomic(p,data):
    t=p.with_name(f".{p.name}.{os.getpid()}.tmp")
    try:
        t.write_text(json.dumps(data,ensure_ascii=False)+"\n")
        os.replace(t,p)
    finally:t.unlink(missing_ok=True)
@contextlib.contextmanager
def locks(paths):
    with contextlib.ExitStack() as stack:
        for path in paths:
            if path.exists() and path.is_symlink():raise ValueError("symlinked lock")
            path.parent.mkdir(mode=0o700,parents=True,exist_ok=True)
            f=stack.enter_context(path.open("a+b"))
            fcntl.flock(f,fcntl.LOCK_EX|fcntl.LOCK_NB)
        yield

def action_for(state,manual):
    if state.get("schema")!=1 or state.get("world_key")!=KEY or state.get("world_path")!=REL:return None
    epoch=state.get("epoch")
    if not isinstance(epoch,int) or isinstance(epoch,bool) or epoch<0:return None
    st=state.get("state")
    if manual=="rebuild":return "rebuild" if st=="FAILED" and epoch>0 else None
    if manual=="supervised-reset":return manual if st=="OPEN" and epoch>0 else None
    if not state.get("eligible"):return None
    if st=="LOCKED" and epoch==0:return "provision"
    if st=="CLOSING" and epoch>0 and state.get("auto_reset") is True:return "reset"
    return None

MAX_COLD_AGE=48*3600
OVERDUE_ALERT=6*3600
MANIFEST="plugins/WastelandProgression/resource-state.json"
def verify_cold(archive,current,verified,now=None):
    now=time.time() if now is None else now
    if archive.is_symlink() or not archive.is_file():raise ValueError("cold archive not regular")
    mtime=archive.stat().st_mtime
    if now-mtime>MAX_COLD_AGE or mtime-now>300:raise ValueError("latest cold archive outside 48h window")
    if not verified(archive):raise ValueError("latest cold archive checksum failed")
    old=None;has_region=False
    with tarfile.open(archive,"r|gz") as tf:
        for member in tf:
            name=member.name.removeprefix("./")
            if name==MANIFEST:
                if old is not None or not member.isfile():raise ValueError("cold archive manifest ambiguous")
                old=json.load(tf.extractfile(member))
            if name.startswith(REL+"/region/") and name.endswith(".mca") and member.isfile():has_region=True
    if old is None or not has_region:raise ValueError("cold archive lacks resource manifest or region data")
    if any(old.get(k)!=current.get(k) for k in ("schema","epoch","seed","world_key","world_uid","world_path")):
        raise ValueError("cold archive does not match cycle identity; normal cold backup required")

def health(path,state,status,reason,alert=False):
    now=int(time.time())
    try:previous=read(path)
    except (OSError,ValueError):previous={}
    same=all(previous.get(k)==v for k,v in {"epoch":state.get("epoch"),"status":status,"reason":reason}.items())
    first=previous.get("first_seen",now) if same else now
    old_alert=bool(previous.get("alert")) if same else False
    # One warning when a condition begins or crosses the threshold; check history is a small atomic file.
    atomic(path,{"schema":1,"checked_at":now,"first_seen":first,"epoch":state.get("epoch"),"status":status,"reason":reason,"alert":bool(alert)})
    if alert and not old_alert:print("RESOURCE_ALERT",status,reason,flush=True)

def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--root",type=pathlib.Path,required=True)
    ap.add_argument("--preview",action="store_true")
    g=ap.add_mutually_exclusive_group();g.add_argument("--supervised-reset",action="store_true");g.add_argument("--rebuild",action="store_true")
    ap.add_argument("--restic-work",type=pathlib.Path,default=pathlib.Path.home()/".local/state/vmc-restic")
    a=ap.parse_args();root=a.root.resolve(strict=True)
    if (root/"server.properties").is_symlink() or not (root/"server.properties").is_file():raise ValueError("not server root")
    if not (root/"backup.py").is_file():raise ValueError("missing backup integration")
    sys.path.insert(0,str(root));from backup import settings,listed,verified
    cfg=settings(root)
    if cfg.mode!="live" or cfg.live["expected_host"]!=socket.gethostname():raise ValueError("live host mismatch")
    meta=root/".maintenance"; meta.mkdir(mode=0o700,exist_ok=True); health_path=meta/"resource-world-maintenance-health.json"; req=meta/"resource-world-maintenance.request.json";res=meta/"resource-world-maintenance-result.json"
    state_path=root/"plugins/WastelandProgression/resource-state.json"
    if not state_path.exists():print("RESOURCE_SKIP no state yet");return
    manual="rebuild" if a.rebuild else "supervised-reset" if a.supervised_reset else None
    paths=[meta/"backup.lock",cfg.backup_dir/".vmc-backup.lock",a.restic_work.resolve()/".vmc-backup.lock"]
    with locks(paths):
        state=read(state_path); action=action_for(state,manual)
        overdue=state.get("state")=="CLOSING" and int(time.time())-int(state.get("next_reset_at",0))>=OVERDUE_ALERT
        def record(status,reason,alert=False):
            if not a.preview:health(health_path,state,status,reason,alert)
        if action is None:
            fault=state.get("state") in {"FAILED","RESETTING"}
            record("BLOCKED" if fault else "IDLE",str(state.get("state")),fault)
            print("RESOURCE_SKIP not due or operator review required");return
        if a.preview:print("RESOURCE_PREVIEW",action);return
        if (root/".watchdog/hold").exists():
            record("DEFERRED","maintenance hold",overdue);print("RESOURCE_SKIP maintenance hold");return
        def run(args,**kw):return subprocess.run(args,cwd=root,**kw)
        tmux=["/usr/bin/tmux","-L",cfg.live["tmux_socket"]]
        session=cfg.live["tmux_session"]
        active=lambda:run(tmux+["has-session","-t","="+session],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode==0
        try:st=json.loads(run(["/usr/bin/python3","status.py"],capture_output=True,text=True,check=True,timeout=8).stdout.strip())
        except (ValueError,KeyError,OSError,subprocess.SubprocessError):
            record("DEFERRED","player status query failed",overdue);return
        if st["players"]["online"]!=0 or not active():
            record("DEFERRED","players online or server unavailable",overdue);print("RESOURCE_SKIP players online or unreachable");return
        clients=run(tmux+["list-clients","-t",session,"-F","#{client_name}"],capture_output=True,text=True,check=True).stdout.strip()
        if clients:
            record("DEFERRED","interactive console",overdue);print("RESOURCE_SKIP interactive console");return
        pane=run(tmux+["list-panes","-s","-t",session,"-F","#{pane_id}"],capture_output=True,text=True,check=True).stdout.strip()
        if not re.fullmatch(r"%[0-9]+",pane):raise ValueError("unexpected console panes")
        if req.exists():
            record("BLOCKED","existing request requires operator review",True);raise ValueError("existing request requires operator review; will not overwrite")
        if action in {"reset","supervised-reset"}:
            archives=listed(cfg.backup_dir)
            if not archives:
                record("BLOCKED","no local cold backup",True);return
            archive=archives[0]
            # Avoid re-reading the same failing archive every five minutes; retry when changed/after an hour.
            key=f"{archive.name}:{archive.stat().st_mtime_ns}:{archive.stat().st_size}"
            try:previous=read(health_path)
            except (OSError,ValueError):previous={}
            if previous.get("status")=="BLOCKED" and previous.get("reason","").startswith("cold:"+key+":"):
                if int(time.time())-int(previous.get("checked_at",0))<3600:return
            try:verify_cold(archive,state,verified)
            except (OSError,ValueError,tarfile.TarError) as e:
                record("BLOCKED",f"cold:{key}:{e}",True);return
            # Verification may take time: Java checks online state and identity again before mutation.
        record("REQUESTED",action)
        token=secrets.token_hex(16)
        atomic(req,{"token":token,"world_key":KEY,"action":action,"issued_at":int(time.time())})
        # Once a request may execute, retain locks through matching terminal result, even on SIGINT/SIGTERM.
        def notice(signum,frame):print("RESOURCE_WAIT holding locks until result / server exit",flush=True)
        signal.signal(signal.SIGINT,notice);signal.signal(signal.SIGTERM,notice)
        try:
            run(tmux+["send-keys","-t",pane,"End","C-u"],check=True)
            run(tmux+["send-keys","-t",pane,"-l","wq resource maintain "+token],check=True)
            run(tmux+["send-keys","-t",pane,"Enter"],check=True)
        except subprocess.SubprocessError:
            # Enter may have reached console despite client failure; preserve lock until state known.
            print("RESOURCE_WAIT console submission uncertain",flush=True)
        print("RESOURCE_REQUEST",action,token,flush=True)
        started=time.monotonic();warned=False
        while True:
            if res.exists():
                try:
                    d=read(res)
                    if d.get("token")==token and d.get("status") in TERMINAL:
                        print("RESOURCE_RESULT",d["status"],d.get("epoch"),d.get("detail"),flush=True)
                        if req.exists() and read(req).get("token")==token:req.unlink()
                        record("SUCCESS" if d["status"]=="SUCCESS" else "BLOCKED",str(d.get("detail",d["status"])),d["status"]!="SUCCESS")
                        if d["status"]!="SUCCESS":sys.exit(2)
                        return
                except (OSError,ValueError):pass
            # A consumed request may still be mutating; do not release locks merely on timeout.
            if not active():
                java_running=False
                for proc in pathlib.Path("/proc").glob("[0-9]*"):
                    try:
                        if (proc/"cwd").resolve(strict=True)==root and (proc/"comm").read_text().strip().lower().startswith("java"):
                            java_running=True;break
                    except (OSError,RuntimeError):pass
                if not java_running:raise RuntimeError("server exited during resource maintenance; inspect state")
            if time.monotonic()-started>150 and req.exists():
                try:
                    if read(req).get("token")==token:
                        # Unconsumed, expired request cannot pass Java admission. Remove exact request only.
                        req.unlink();raise RuntimeError("resource command was not consumed; operator review")
                except FileNotFoundError:pass
            if time.monotonic()-started>180 and not warned:
                record("BLOCKED","no terminal result yet; locks retained",True)
                print("RESOURCE_WAIT no terminal result yet; locks retained",flush=True);warned=True
            time.sleep(1)
if __name__=="__main__":
    try:main()
    except BlockingIOError:print("RESOURCE_SKIP backup or sync lock busy")
    except (ValueError,RuntimeError,OSError,subprocess.SubprocessError) as e:print("RESOURCE_ERROR",e,file=sys.stderr);sys.exit(1)
