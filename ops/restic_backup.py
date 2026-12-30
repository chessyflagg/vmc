#!/usr/bin/env python3
"""VMC off-site backup: verified cold archive -> encrypted restic, outside game downtime."""
from __future__ import annotations
import argparse, base64, datetime as dt, json, os, pathlib, shutil, subprocess, sys, time, urllib.request
import backup

P = pathlib.Path
GiB = 1024**3
WARN = 6_000_000_000
SOFT = 8_000_000_000
LIMIT = 9_000_000_000
TAGS = ["--tag", "vmc-cold"]
os.umask(0o077)

def atomic(path, data):
    temp = path.with_suffix(path.suffix + ".tmp")
    temp.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n")
    temp.replace(path)

def config(path):
    if path.stat().st_mode & 0o077: raise ValueError("credentials must be mode 600")
    c = json.loads(path.read_text())
    pw = P(c["RESTIC_PASSWORD_FILE"])
    if pw.stat().st_mode & 0o077: raise ValueError("repository password must be mode 600")
    return c

def call(url, data=None, headers=None):
    req = urllib.request.Request(url, data=None if data is None else json.dumps(data).encode(), headers=headers or {})
    with urllib.request.urlopen(req, timeout=30) as res: return json.load(res)

def b2_bytes(c):
    auth = base64.b64encode((c["AWS_ACCESS_KEY_ID"]+":"+c["AWS_SECRET_ACCESS_KEY"]).encode()).decode()
    d = call("https://api.backblazeb2.com/b2api/v4/b2_authorize_account", headers={"Authorization":"Basic "+auth})
    api = d["apiInfo"]["storageApi"]["apiUrl"]
    h = {"Authorization":d["authorizationToken"],"Content-Type":"application/json"}
    args = {"bucketId":c["B2_BUCKET_ID"], "maxFileCount":1000}
    total = 0
    while True:
        page = call(api+"/b2api/v3/b2_list_file_versions", args, h)
        total += sum(int(f.get("contentLength",0)) for f in page["files"])
        if not page.get("nextFileName"): break
        args.update(startFileName=page["nextFileName"], startFileId=page["nextFileId"])
    # Include actual uploaded parts of unfinished multipart uploads.
    args = {"bucketId":c["B2_BUCKET_ID"],"maxFileCount":100}
    while True:
        page = call(api+"/b2api/v3/b2_list_unfinished_large_files",args,h)
        for f in page["files"]:
            parts = {"fileId":f["fileId"],"maxPartCount":1000}
            while True:
                pp = call(api+"/b2api/v3/b2_list_parts",parts,h)
                total += sum(int(p["contentLength"]) for p in pp["parts"])
                if not pp.get("nextPartNumber"): break
                parts["startPartNumber"] = pp["nextPartNumber"]
        if not page.get("nextFileId"): break
        args["startFileId"] = page["nextFileId"]
    return total

def capacity(root, meta):
    # One bounded daily record, compute actual size of core categories without scanning unrelated homes.
    usage = shutil.disk_usage(root); now = dt.date.today().isoformat()
    items = {}
    for name in ("wasteland","backups","plugins","bluemap","logs","cache",".maintenance"):
        if (root/name).exists():
            p = subprocess.run(["du","-sb","--",str(root/name)],capture_output=True,text=True,check=True,timeout=60)
            items[name] = int(p.stdout.split()[0])
    fp = meta/"capacity-history.json"
    old = json.loads(fp.read_text()) if fp.exists() else []
    cutoff = (dt.date.fromisoformat(now) - dt.timedelta(days=29)).isoformat()
    old = [x for x in old if cutoff <= x["date"] < now][-29:]
    state = {"date":now,"free_bytes":usage.free,"total_bytes":usage.total,"used_bytes":usage.used,"categories":items}
    old.append(state)
    atomic(fp,old)
    rate = None
    if len(old)>1:
        days = (dt.date.fromisoformat(now)-dt.date.fromisoformat(old[0]["date"])).days
        if days>=7: rate = (old[0]["free_bytes"]-usage.free)/days
    state["daily_growth_estimate_bytes"] = rate
    state["level"] = "urgent" if usage.free<10*GiB else "warning" if usage.free<20*GiB or (rate and rate>0 and (usage.free-20*GiB)/rate<=30) else "normal"
    atomic(meta/"capacity.json",state)
    print("CAPACITY",state["level"],"free GiB",round(usage.free/GiB,2),flush=True)
    return state

class Remote:
    def __init__(self, c):
        self.c = c
        self.env = os.environ.copy()
        self.env.update({k:v for k,v in c.items() if k.startswith(("AWS_","RESTIC_"))})
        if c["RESTIC_REPOSITORY"].startswith("b2:"):
            self.env.update(B2_ACCOUNT_ID=c["AWS_ACCESS_KEY_ID"],B2_ACCOUNT_KEY=c["AWS_SECRET_ACCESS_KEY"])
        self.bin = c.get("restic_binary",str(P.home()/".local/bin/restic"))

    def run(self,*args,json_output=False,timeout=3600):
        cmd = ["nice","-n","10","ionice","-c3",self.bin,"--limit-upload","4096","--limit-download","8192",*args]
        p = subprocess.run(cmd,env=self.env,text=True,capture_output=True,timeout=timeout)
        if p.returncode: raise RuntimeError("restic "+args[0]+" failed (exit "+str(p.returncode)+"): "+p.stderr[-1500:])
        if json_output: return json.loads(p.stdout)
        return p.stdout

    def snapshots(self,*args): return self.run("snapshots","--json",*args,json_output=True,timeout=180)
    def maintain(self, used=None):
        # Group and tag protect unrelated backups. Last two are never removed.
        used = b2_bytes(self.c) if used is None else used
        args = ("forget","--tag","vmc-cold","--group-by","host,paths","--keep-last","2","--keep-daily","3")
        if used < SOFT:
            args += ("--keep-weekly","2")
        # Free quota must be confirmed before the caller enters maintenance.
        print(self.run(*args,"--dry-run",timeout=300).strip(),flush=True)
        self.run(*args,timeout=300)
        prune = ("prune","--max-repack-size","0","--max-unused","unlimited")
        print(self.run(*prune,"--dry-run",timeout=600).strip(),flush=True)
        self.run(*prune,timeout=600)
        self.run("check","--with-cache",timeout=600)

def storage_review(remote, meta):
    # Native B2 listings only: no repository data-pack download or deletion.
    used = b2_bytes(remote.c)
    held = (meta/"restic-data-read-hold").exists()
    state = {"checked_at":dt.datetime.now().astimezone().isoformat(),
             "remote_bytes":used,"warning_bytes":WARN,"pause_bytes":SOFT,
             "hard_estimate_limit_bytes":LIMIT,"data_read_hold":held,
             "retention":{"last":2,"daily":3,"weekly":2 if used<SOFT else 0},
             "level":"upload_paused" if used>=SOFT else "warning" if used>=WARN else "normal",
             "maintenance":"quota_confirmation_required" if held and used>=WARN else "held" if held else "eligible"}
    atomic(meta/"remote-capacity.json",state)
    print("B2_CAPACITY",state["level"],used,state["maintenance"],flush=True)
    return state

def exact_snapshot(remote,sha):
    ss = [s for s in remote.snapshots("--tag","archive-sha256:"+sha) if "vmc-cold" in s.get("tags",[])]
    if len(ss)>1: raise ValueError("duplicate archive snapshots; inspect manually")
    return ss[0] if ss else None

def remote_restore(remote,snapshot,target):
    if target.exists(): raise ValueError("restore target must be new")
    if not target.parent.is_dir(): raise ValueError("restore parent must exist")
    remote.run("restore",snapshot,"--target",str(target),"--verify",timeout=7200)
    # Locate the stable staged instance, not arbitrary files anywhere on disk.
    matches = [p.parent for p in target.rglob(".vmc-restore.json")]
    if len(matches)!=1: raise RuntimeError("restored snapshot manifest not unique")
    instance=matches[0]
    world=backup.core_world(instance)
    if not (instance/world/"level.dat").is_file() or not (instance/"paper.jar").is_file() or not (instance/"plugins").is_dir():
        raise RuntimeError("restored core files missing")
    return instance

def sync(s,remote,stage,meta,initial_verify=False,upload_only=False):
    state_path=meta/"remote-status.json"
    state=json.loads(state_path.read_text()) if state_path.exists() else {}
    state.update(last_attempt=dt.datetime.now().astimezone().isoformat(),status="running")
    state.pop("error",None)
    atomic(state_path,state)
    marker=meta/"restic-restore-verified.json"
    try:
        cp=capacity(s.root,meta)
        if cp["free_bytes"]<10*GiB: raise ValueError("low disk; preserve existing archive, no new staging")
        files=list(reversed(backup.listed(s.backup_dir)))
        if not files:
            state.update(status="no_pending_archive");return
        if initial_verify and marker.exists(): raise ValueError("initial restore already recorded")
        if not marker.exists() and not initial_verify and not upload_only: raise ValueError("initial full restore not verified; run sync --initial-verify")
        used=storage_review(remote,meta)["remote_bytes"]
        for archive in files:
            sha=backup.expected(archive)
            if not sha: raise ValueError("archive checksum absent")
            snap=exact_snapshot(remote,sha)
            if not snap:
                if used>=SOFT:
                    if upload_only: raise ValueError("B2 soft storage threshold; data-heavy maintenance paused")
                    remote.maintain();used=b2_bytes(remote.c)
                # Conservative size estimate: refuse before starting if the entire archive's
                # uncompressed contents could exceed the available budget.
                details=backup.inspect_archive(archive)
                if used+details["logical_bytes"]+100_000_000>LIMIT:
                    raise ValueError("B2 budget guard: prune or raise your approved capacity before uploading")
                if stage.exists(): raise ValueError("staging path occupied; inspect previous failed run")
                try:
                    backup.restore(archive,stage)
                    timestamp=dt.datetime.strptime(backup.PAT.fullmatch(archive.name)[1],"%Y%m%d-%H%M%S").strftime("%Y-%m-%d %H:%M:%S")
                    remote.run("backup",str(stage),"--host","vmc-cold","--time",timestamp,*TAGS,"--tag","archive-sha256:"+sha,timeout=7200)
                    snap=exact_snapshot(remote,sha)
                    if not snap: raise RuntimeError("snapshot not found after backup")
                    if initial_verify and archive==files[-1]:
                        target=stage.parent/"restore-verification"
                        instance=remote_restore(remote,snap["id"],target)
                        for name in ("server.properties","paper.jar",backup.core_world(stage)+"/level.dat"):
                            if backup.digest(instance/name)!=backup.digest(stage/name): raise RuntimeError("restore comparison failed: "+name)
                        # --verify compares all restored data against the repository.
                        remote.run("check",timeout=1800)
                        atomic(marker,{"snapshot":snap["id"],"archive":archive.name,"sha256":sha,"verified_at":dt.datetime.now().astimezone().isoformat(),"restore_directory":str(instance)})
                        print("FULL_RESTORE_VERIFIED",snap["id"][:12],flush=True)
                finally:
                    if stage.is_dir() and not stage.is_symlink(): shutil.rmtree(stage)
            elif initial_verify and archive==files[-1]:
                target=stage.parent/"restore-verification"
                instance=remote_restore(remote,snap["id"],target)
                info=json.loads((instance/".vmc-restore.json").read_text())
                if info["sha256"]!=sha: raise RuntimeError("restore source checksum mismatch")
                remote.run("check",timeout=1800)
                atomic(marker,{"snapshot":snap["id"],"archive":archive.name,"sha256":sha,"verified_at":dt.datetime.now().astimezone().isoformat(),"restore_directory":str(instance)})
                print("FULL_RESTORE_VERIFIED",snap["id"][:12],flush=True)
            print("REMOTE_OK",archive.name,snap["id"][:12],flush=True)
            used=storage_review(remote,meta)["remote_bytes"]
            state.update(status="success",last_archive=archive.name,last_snapshot=snap["id"],remote_bytes=used,last_success=dt.datetime.now().astimezone().isoformat())
            atomic(state_path,state)
        # Initial verification and cleanup are deliberately separate. The operator
        # may inspect/boot the restored sandbox first. Only after enabling the
        # cleanup marker may acknowledged archives be removed.
        if not upload_only and (meta/"restic-cleanup-enabled").is_file() and marker.is_file():
            # backup.listed is newest-first; always protect the configured newest archives.
            retained = backup.listed(s.backup_dir)[:s.keep]
            if not retained or not all(backup.verified(p) for p in retained):
                raise ValueError("retained backup checksum failed; no deletion")
            for archive in files:
                if archive in retained:
                    continue
                sha=backup.expected(archive)
                if sha and exact_snapshot(remote,sha):
                    archive.unlink();backup.sidecar(archive).unlink(missing_ok=True)
                    print("ACKNOWLEDGED_LOCAL_REMOVED",archive.name,flush=True)
    except Exception as e:
        state.update(status="error",error=str(e)[:1500]);raise
    finally:
        atomic(state_path,state)

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--root",type=P,required=True)
    p.add_argument("--credentials",type=P,default=P.home()/".config/vmc-restic/credentials.json")
    p.add_argument("--work",type=P,default=P.home()/".local/state/vmc-restic")
    sp=p.add_subparsers(dest="action",required=True)
    sp.add_parser("capacity");sp.add_parser("init");sp.add_parser("status");sp.add_parser("maintain");sp.add_parser("review");sp.add_parser("check-data")
    sy=sp.add_parser("sync");g=sy.add_mutually_exclusive_group();g.add_argument("--initial-verify",action="store_true");g.add_argument("--upload-only",action="store_true")
    rr=sp.add_parser("restore");rr.add_argument("snapshot");rr.add_argument("--target",type=P,required=True)
    a=p.parse_args()
    s=backup.settings(a.root);meta=s.root/".maintenance";meta.mkdir(mode=0o700,exist_ok=True)
    if a.action=="capacity":capacity(s.root,meta);return
    if (meta/"restic-billing-hold").exists():
        raise ValueError("remote billing hold; verify provider free-quota caps before resuming")
    if (meta/"restic-data-read-hold").exists() and not (a.action in ("status","review") or a.action=="sync" and a.upload_only):
        raise ValueError("data-heavy Restic operations paused pending verified free download budget")
    r=Remote(config(a.credentials))
    a.work=a.work.resolve();a.work.mkdir(mode=0o700,parents=True,exist_ok=True)
    if a.work.is_relative_to(s.root):raise ValueError("working directory must be outside instance")
    with backup.backup_lock(a.work):
        if a.action=="init":
            if b2_bytes(r.c)!=0:raise ValueError("bucket not empty; no implicit reinitialization")
            print(r.run("init",timeout=180).strip())
        elif a.action=="status":
            print("B2_BYTES",b2_bytes(r.c))
            for x in r.snapshots("--tag","vmc-cold"):print(x["id"][:12],x["time"])
        elif a.action=="review":
            storage_review(r,meta)
        elif a.action=="maintain":
            basic=meta/"restic-basic-acceptance.json"
            accepted=(meta/"restic-restore-verified.json").is_file() or (basic.is_file() and json.loads(basic.read_text()).get("status")=="basic_acceptance_passed")
            if not accepted:raise ValueError("backup acceptance not verified")
            before=storage_review(r,meta)
            r.maintain(before["remote_bytes"])
            storage_review(r,meta)
        elif a.action=="check-data":
            r.run("check","--read-data-subset=5%",timeout=7200);print("SAMPLED_CHECK_OK")
        elif a.action=="restore":
            if a.target.resolve().is_relative_to(s.root):raise ValueError("never restore into running instance")
            print("RESTORE_OK",remote_restore(r,a.snapshot,a.target.resolve()))
        elif a.action=="sync":
            with backup.backup_lock(s.backup_dir): sync(s,r,a.work/"instance",meta,a.initial_verify,a.upload_only)

if __name__=="__main__":
    try: main()
    except (ValueError,OSError,RuntimeError,subprocess.SubprocessError) as e:
        print("ERROR",str(e),file=sys.stderr);sys.exit(1)
