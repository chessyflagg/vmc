#!/usr/bin/env python3
"""Representative release state tests with temporary files and no real server."""
from contextlib import contextmanager
from pathlib import Path
import hashlib,json,tempfile
from release_flow import Change,Plan,Deferred,ReviewRequired,run_release

def sha(b):return hashlib.sha256(b).hexdigest()

class Host:
    def __init__(self,root,busy=False,join=False):
        self.root=root;self.busy=busy;self.join=join;self.on=True;self.events=[]
    def idle(self):return self.on and not self.busy
    @contextmanager
    def locks(self):
        if getattr(self,"lock_busy",False):raise Deferred("lock busy")
        yield
    def begin(self,n,m):
        self.events.append("notice")
        if self.join:self.busy=True
    def cancel_notice(self):self.events.append("cancel")
    def stopping_notice(self):self.events.append("stopping")
    def stop(self):assert self.idle();self.events.append("stop");self.on=False
    def is_stopped(self):return not self.on
    def running(self):return self.on
    def backup(self):assert self.is_stopped();self.events.append("backup");return Path("verified.tar.gz")
    def start(self):assert not self.on;self.on=True;self.events.append("start")
    def finish_notice(self):self.events.append("finish")

def exercise(case,expected):
    with tempfile.TemporaryDirectory() as d:
        base=Path(d);root=base/"server";root.mkdir()
        (root/"plugins").mkdir();(root/".maintenance").mkdir()
        rel="plugins/core.jar";dst=root/rel;dst.write_bytes(b"before")
        ledger=root/"plugins/receipts.json";ledger.write_bytes(b"preserve")
        src=base/"candidate.jar";src.write_bytes(b"after")
        host=Host(root,busy=case=="busy",join=case=="join")
        host.lock_busy=case=="lock-busy"
        changes=[Change(rel,src,sha(b"before"),sha(b"after"))]
        if case=="unsafe":
            changes=[Change("plugins/receipts.json",src,sha(b"preserve"),sha(b"after"))]
        if case=="tamper":src.write_bytes(b"wrong")
        plan=Plan("sample","maintenance",tuple(changes),frozenset(c.target for c in changes),rollback_compatible=case=="rollback",source_commit="0"*40)
        state=base/"phase.json"
        def health():
            assert host.on
            if case in ("rollback","no-rollback"):raise ValueError("new server rejected")
        def publish():
            host.events.append("publish")
            if case=="postrelease":raise ValueError("guide failed")
        try:
            run_release(host,plan,state,preflight=lambda:None,health=health,health_previous=lambda:None,
                        publish=publish,compatibility_proof=lambda:True,sleep=lambda _:None)
            outcome="complete"
        except Deferred:outcome="waiting"
        except ReviewRequired:outcome=json.loads(state.read_text())["status"]
        except ValueError:outcome="rejected"
        assert outcome==expected,(case,outcome,host.events)
        assert ledger.read_bytes()==b"preserve"
        if case in ("busy","lock-busy","join","unsafe","tamper"):assert "stop" not in host.events and dst.read_bytes()==b"before"
        if case=="success":assert host.events==["notice","stopping","stop","backup","start","publish","finish"] and dst.read_bytes()==b"after"
        if case=="rollback":assert dst.read_bytes()==b"before" and host.events.count("stop")==2
        if case in ("no-rollback","postrelease"):assert dst.read_bytes()==b"after" and host.events.count("stop")==1

def inventory_capture():
    from release_inventory import capture,load,audit
    with tempfile.TemporaryDirectory() as d:
        d=Path(d);root=d/"instance";root.mkdir();(root/"server.properties").write_text("server-port=25565")
        (root/"paper.jar").write_bytes(b"paper")
        q=root/"plugins/Quests/storage/quests.yml";q.parent.mkdir(parents=True);q.write_bytes(b"quests")
        j=root/"plugins/core.jar";j.write_bytes(b"new")
        lock={"paper":{"sha256":sha(b"paper")},"plugins":[{"name":"core","file":"core.jar","sha256":sha(b"new")}]}
        old={"fixed_configs":{"plugins/Quests/storage/quests.yml":sha(b"old")}}
        receipt=d/"receipt.json";receipt.write_text(json.dumps({"status":"complete","at":"2027-01-01T12:00:00+08:00","source_commit":"0"*40,"static_sha256":{"plugins/core.jar":sha(b"new")}}))
        out=d/"release.json";capture(root,receipt,out,lock,old)
        assert audit(root,load(out))==[]
        j.write_bytes(b"tampered")
        try:capture(root,receipt,d/"absent.json",lock,old)
        except ValueError:assert not (d/"absent.json").exists()
        else:raise AssertionError("changed artifact accepted")
    print("RELEASE_CAPTURE_OK exact inventory + changed artifact rejection")

if __name__=="__main__":
    cases={"success":"complete","busy":"waiting","lock-busy":"waiting","join":"waiting","unsafe":"rejected","tamper":"rejected","rollback":"rolled_back","no-rollback":"needs_review","postrelease":"postrelease_review"}
    for case,expected in cases.items():exercise(case,expected)
    print("RELEASE_FLOW_OK",len(cases),"isolated cases; no live operations")
    inventory_capture()
