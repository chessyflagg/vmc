"""Reusable, opt-in empty-server release workflow for a reviewed local driver.

No CLI, no default host and no auto-deploy from Git. The driver supplies identity,
version-specific readiness and compatibility predicates; this module never
copies world/ledger data. Run tests with a fake host before using a new driver.
"""
from contextlib import ExitStack, contextmanager
from dataclasses import dataclass
from pathlib import Path, PurePosixPath
import hashlib
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import time

SHA=re.compile(r"[0-9a-f]{64}")
ID=re.compile(r"[A-Za-z0-9_-]{1,64}")

class Deferred(Exception):
    """The server or a maintenance lock is busy: retry a reviewed pending plan."""
class ReviewRequired(Exception):
    """Do not retry automatically after a release has started."""

def sha(p):
    with p.open("rb") as f:return hashlib.file_digest(f,"sha256").hexdigest()

def require(ok,msg):
    if not ok:raise ValueError(msg)

def target(root,rel,allowed):
    p=PurePosixPath(rel)
    require(rel in allowed and not p.is_absolute() and ".." not in p.parts and str(p)==rel,"unapproved target "+rel)
    require(len(p.parts)>=2 and p.parts[0] in {"plugins","guide"},"only approved static plugin/guide paths")
    require(p.suffix in {".jar",".py",".yml",".yaml",".json",".properties",".tsv",".html",".css",".js",".txt"},"not a supported static artifact")
    # Even an accidentally approved target may not be a player/world/state database.
    require(not any(x.lower() in {"playerdata","world","worlds","userdata","players","storage-data","data-storage","logs","backups","ledger"} for x in p.parts)
            and not re.search(r"(?i)(ledger|receipt|resource-state|expansion\.properties|usercache|feedback-private|ops\.json|whitelist|announcement\.json|game-data\.json)",p.name),
            "runtime state cannot be replaced: "+rel)
    f=root/rel
    require(f.parent.is_dir() and f.resolve().is_relative_to(root) and not f.is_symlink(),"missing/unsafe parent or symlink: "+rel)
    return f

def atomic(src,dst):
    mode=stat.S_IMODE(dst.stat().st_mode) if dst.exists() else 0o644
    fd,tmp=tempfile.mkstemp(prefix="."+dst.name+".release-",dir=dst.parent)
    try:
        with os.fdopen(fd,"wb") as out,src.open("rb") as inp:
            shutil.copyfileobj(inp,out);out.flush();os.fsync(out.fileno())
        os.chmod(tmp,mode);os.replace(tmp,dst)
    finally:
        if os.path.exists(tmp):os.unlink(tmp)

def record(path,status,**fields):
    fd,tmp=tempfile.mkstemp(prefix=".release-state-",dir=path.parent)
    try:
        with os.fdopen(fd,"w",encoding="utf-8") as f:
            json.dump({"status":status,"at":time.strftime("%FT%T%z"),**fields},f,ensure_ascii=False,indent=2)
            f.write("\n");f.flush();os.fsync(f.fileno())
        os.replace(tmp,path)
    finally:
        if os.path.exists(tmp):os.unlink(tmp)

@dataclass(frozen=True)
class Change:
    target: str
    source: Path
    before: str|None  # None explicitly permits a new static file.
    after: str

@dataclass(frozen=True)
class Plan:
    release_id: str
    notice: str
    changes: tuple
    allowed: frozenset
    countdown: int=20
    # Rollback is opt-in per release and additionally gated by a no-join proof.
    rollback_compatible: bool=False
    source_commit: str=""  # exact reviewed source commit, required for release inventory capture

def check_files(root,plan):
    require(ID.fullmatch(plan.release_id) and re.fullmatch(r"[0-9a-f]{40}",plan.source_commit) and 15<=plan.countdown<=600 and plan.changes,"invalid plan or source commit")
    files={}
    for c in plan.changes:
        require(c.target not in files and SHA.fullmatch(c.after) and (c.before is None or SHA.fullmatch(c.before)),"bad or duplicate file entry")
        dst=target(root,c.target,plan.allowed)
        src=c.source.resolve(strict=True)
        require(src.is_file() and not c.source.is_symlink() and not src.is_relative_to(root),"candidate must be independent")
        require(sha(src)==c.after,"candidate changed: "+c.target)
        require((sha(dst) if dst.exists() else None)==c.before,"live baseline changed: "+c.target)
        files[c.target]=(c,dst)
    return files

@contextmanager
def lock_or_wait(host,state):
    try:
        with host.locks():yield
    except Deferred:
        if not state.exists():record(state,"waiting",reason="maintenance lock busy")
        raise

def run_release(host,plan,state,*,preflight,health,health_previous,publish,compatibility_proof,
                after_success=lambda:None,sleep=time.sleep):
    """Orchestrate only an explicitly reviewed local driver.

    host: LocalServer or equivalent test adapter; callbacks must be reviewed for
    this release. preflight verifies host identity/commit and freezes references.
    health verifies startup + version-specific invariants. compatibility_proof
    must prove rollback compatibility AND no new player/session progress since
    start. publish is a separate step, never grounds for gameplay rollback.
    """
    root=host.root.resolve(strict=True);state=Path(state).resolve()
    require(state.parent.is_dir() and not state.is_relative_to(root),"state must be outside production")
    if state.exists():
        require(json.loads(state.read_text())["status"]=="waiting","previous attempt needs review")
    preflight();check_files(root,plan)
    if not host.idle():
        record(state,"waiting",reason="players or console active");raise Deferred("not empty")
    with lock_or_wait(host,state):
        if not host.idle():
            record(state,"waiting",reason="players or console active");raise Deferred("not empty")
        preflight();files=check_files(root,plan)
        rb=root/".maintenance"/(plan.release_id+"-pre")
        require(not rb.exists(),"rollback directory already exists")
        stopped=installed=False
        archive=None
        # A successful countdown is required before any server stop.
        try:
            host.begin(plan.countdown,plan.notice)
            sleep(plan.countdown)
            if not host.idle():
                host.cancel_notice();record(state,"waiting",reason="player joined");raise Deferred("player joined")
            preflight();files=check_files(root,plan)
            rb.mkdir(mode=0o700)
            for rel,(c,dst) in files.items():
                if dst.exists():
                    f=rb/rel;f.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(dst,f)
                    require(sha(f)==c.before,"rollback point hash differs")
            record(state,"stopping",rollback=rb.name)
            host.stopping_notice();host.stop();stopped=True
            preflight();files=check_files(root,plan)
            archive=host.backup()
            record(state,"installing",rollback=rb.name,cold_archive=archive.name)
            installed=True
            for c,dst in files.values():atomic(c.source,dst)
            for c,dst in files.values():require(sha(dst)==c.after,"installed artifact differs")
            host.start()
            health()
            record(state,"server_ok",rollback=rb.name,cold_archive=archive.name)
        except Deferred:raise
        except BaseException as exc:
            record(state,"needs_review",rollback=rb.name,error=type(exc).__name__)
            try:
                if not installed:
                    if host.is_stopped():
                        host.start();health_previous();host.finish_notice()
                    elif not stopped and host.running():
                        host.cancel_notice()
                elif plan.rollback_compatible and compatibility_proof() and (host.is_stopped() or host.idle()):
                    if not host.is_stopped():host.stop()
                    for rel,(c,dst) in files.items():
                        if c.before is None:
                            if dst.exists():
                                require(sha(dst)==c.after,"new artifact unexpectedly changed")
                                dst.unlink()
                        else:
                            old=rb/rel;require(sha(old)==c.before,"rollback artifact changed")
                            atomic(old,dst)
                    host.start();health_previous();host.finish_notice()
                    record(state,"rolled_back",rollback=rb.name,cold_archive=archive.name if archive else None)
            except BaseException as recover:
                record(state,"needs_review",rollback=rb.name,error=type(exc).__name__,recovery_error=type(recover).__name__)
            raise ReviewRequired("release interrupted; inspect state before retrying") from exc
        try:
            publish()
            host.finish_notice()
            after_success()
            record(state,"complete",release_id=plan.release_id,source_commit=plan.source_commit,
                   static_sha256={c.target:c.after for c in plan.changes},rollback=rb.name,cold_archive=archive.name)
        except BaseException as exc:
            # Gameplay is already live; no second restart for a guide/archival issue.
            try:host.finish_notice()
            except Exception:pass
            record(state,"postrelease_review",rollback=rb.name,cold_archive=archive.name,error=type(exc).__name__)
            raise ReviewRequired("server healthy; post-release step failed") from exc
        return rb

class LocalServer:
    """Linux tmux adapter for existing VMC start/stop/backup/notice entry points."""
    def __init__(self,root,*,socket,session,backup_api,lock_paths,port):
        self.root=Path(root).resolve(strict=True);self.socket=socket;self.session=session
        self.api=backup_api;self.lock_paths=tuple(Path(p) for p in lock_paths);self.port=int(port)
        require((self.root/"server.properties").is_file() and (self.root/".maintenance").is_dir(),"invalid instance")
        require(ID.fullmatch(socket) and ID.fullmatch(session) and 1<=self.port<=65535 and len(set(self.lock_paths))==len(self.lock_paths) and self.lock_paths,"invalid adapter")
    def cmd(self,*args):return subprocess.run(args,cwd=self.root,check=True,timeout=180)
    def output(self,*args):return subprocess.check_output(args,cwd=self.root,text=True,stderr=subprocess.DEVNULL,timeout=10)
    def tmux(self,*args):return self.output("tmux","-L",self.socket,*args)
    def running(self):
        return subprocess.run(["tmux","-L",self.socket,"has-session","-t","="+self.session],capture_output=True,timeout=10).returncode==0
    def players(self):
        try:return json.loads(self.output(sys.executable,"-B","status.py"))["players"]["online"]
        except (OSError,ValueError,KeyError,subprocess.SubprocessError):return None
    def idle(self):
        try:
            online=self.players()
            return self.running() and type(online) is int and online==0 and not (self.root/".watchdog/hold").exists() and not self.tmux("list-clients","-t",self.session,"-F","#{client_name}").strip()
        except (OSError,subprocess.SubprocessError):return False
    def is_stopped(self):
        if self.running():return False
        try:
            if self.output("ss","-H","-ltn",f"( sport = :{self.port} )").strip():return False
            self.api.stopped(self.api.settings(self.root));return True
        except (OSError,ValueError,subprocess.SubprocessError):return False
    @contextmanager
    def locks(self):
        import fcntl
        with ExitStack() as stack:
            for p in self.lock_paths:
                f=stack.enter_context(p.open("a+b"))
                try:fcntl.flock(f,fcntl.LOCK_EX|fcntl.LOCK_NB)
                except BlockingIOError as e:raise Deferred("maintenance lock busy") from e
            yield
    def notice(self,*args):self.cmd(sys.executable,"-B","guide/notice.py",*args)
    def begin(self,seconds,msg):
        require("\n" not in msg and "\r" not in msg and len(msg)<=120,"invalid notice")
        self.notice("begin",str(seconds),msg)
        pane=self.tmux("list-panes","-s","-t",self.session,"-F","#{pane_id}").strip()
        require(re.fullmatch(r"%[0-9]+",pane),"ambiguous console pane")
        self.cmd("tmux","-L",self.socket,"send-keys","-t",pane,"End","C-u")
        self.cmd("tmux","-L",self.socket,"send-keys","-t",pane,"-l","say "+msg)
        self.cmd("tmux","-L",self.socket,"send-keys","-t",pane,"Enter")
    def cancel_notice(self):self.notice("cancel")
    def stopping_notice(self):self.notice("stopping")
    def finish_notice(self):self.notice("finish")
    def stop(self):
        require(self.idle(),"players or console active before stop")
        self.cmd("/bin/sh","stop.sh")
        for _ in range(90):
            if self.is_stopped():return
            time.sleep(1)
        raise ValueError("stop not confirmed")
    def wait_ready(self,required=(),fatal=(),seconds=180):
        """Read current startup log, never conclude readiness from old output alone.
        The reviewed driver supplies version-specific markers and any invariants."""
        for _ in range(seconds):
            require(self.running(),"server exited during startup")
            if self.players() is not None:
                lp=self.root/"logs/latest.log"
                if not lp.is_file():time.sleep(1);continue
                now=(lp.stat().st_ino,lp.stat().st_mtime_ns,lp.stat().st_size)
                if now==getattr(self,"prior_log",None):time.sleep(1);continue
                previous=getattr(self,"prior_log",None)
                with lp.open("rb") as f:
                    if previous and now[0]==previous[0] and now[2]>=previous[2]:f.seek(previous[2])
                    log=f.read().decode("utf-8",errors="replace")
                bad=[m for m in fatal if m in log]
                require(not bad,"startup error: "+", ".join(bad))
                if "Done (" in log and all(m in log for m in required):return
            time.sleep(1)
        raise ValueError("startup readiness timeout")
    def backup(self):
        cfg=self.api.settings(self.root);self.api.stopped(cfg)
        p=self.api.make_archive(cfg,"manual");require(self.api.verified(p),"cold backup checksum failed")
        return p
    def start(self):
        prior=self.root/"logs/latest.log"
        self.prior_log=(prior.stat().st_ino,prior.stat().st_mtime_ns,prior.stat().st_size) if prior.is_file() else None
        require(self.is_stopped(),"refuse start over an active or uncertain instance")
        self.cmd("/bin/sh","start.sh")
