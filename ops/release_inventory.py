#!/usr/bin/env python3
"""Read-only exact inventory for the current reviewed release (never reads ledgers)."""
import argparse, hashlib, json, re
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]
CURRENT=ROOT/"release/current.json"
LOCK=ROOT/"dev/server-lock.json"
SHA=re.compile(r"[0-9a-f]{64}")

def digest(p):
    with p.open("rb") as f:return hashlib.file_digest(f,"sha256").hexdigest()

def load(p):return json.loads(p.read_text(encoding="utf-8"))

def validate(doc):
    if doc.get("schema")!=1 or doc.get("status")!="released" or not re.fullmatch(r"[0-9a-f]{40}",doc["source_commit"]):
        raise ValueError("invalid release status or commit")
    for r in [doc["paper"],*doc["plugins"].values()]:
        n=r["filename"]
        if Path(n).name!=n or not n.endswith(".jar") or not SHA.fullmatch(r["sha256"]):
            raise ValueError("invalid artifact entry")
    names=[r["filename"].casefold() for r in doc["plugins"].values()]
    if len(set(names))!=len(names):raise ValueError("duplicate plugin artifact name")
    # Only explicitly known public static config. Never accept an arbitrary path to player state.
    allowed={row["target"] for row in load(ROOT/"fresh/profile.json")["files"] if row["kind"] in {"shared-rule","static-config","static-catalog"}}
    if not doc["fixed_configs"] or not set(doc["fixed_configs"])<=allowed or not all(SHA.fullmatch(h) for h in doc["fixed_configs"].values()):
        raise ValueError("invalid fixed config inventory")
    return doc

def validate_lock(doc,lock):
    expected={r["name"]:{"filename":r.get("runtime_file",r["file"]),"sha256":r["sha256"]} for r in lock["plugins"]}
    if doc["plugins"]!=expected or doc["paper"]!={"filename":"paper.jar","sha256":lock["paper"]["sha256"]}:
        raise ValueError("release inventory and pinned artifact inventory disagree")

def audit(root,doc):
    root=root.resolve(strict=True)
    if not (root/"server.properties").is_file() or not (root/"plugins").is_dir():
        raise ValueError("not a server instance")
    diffs=[]
    def check(rel,h):
        p=root/rel
        if not p.is_file() or p.is_symlink() or not p.resolve().is_relative_to(root):
            diffs.append((rel,"missing or unsafe"))
        elif digest(p)!=h:diffs.append((rel,"hash differs"))
    check(doc["paper"]["filename"],doc["paper"]["sha256"])
    names=set()
    for row in doc["plugins"].values():
        n=row["filename"];names.add(n);check("plugins/"+n,row["sha256"])
    for p in (root/"plugins").glob("*.jar"):
        if p.name not in names:diffs.append(("plugins/"+p.name,"unlisted artifact"))
    for n,h in doc["fixed_configs"].items():check(n,h)
    return diffs

def capture(root,receipt,out,lock,previous):
    """Generate a candidate record from a completed local driver and exact live hashes.
    The operator reviews it before replacing current.json; never changes the instance.
    """
    root=root.resolve(strict=True);out=out.resolve()
    if out.is_relative_to(root) or out.exists():raise ValueError("choose a new output outside the game instance")
    done=load(receipt)
    if done.get("status")!="complete" or not re.fullmatch(r"[0-9a-f]{40}",done.get("source_commit","")) or not done.get("static_sha256"):
        raise ValueError("completed reviewed release receipt required")
    for rel,h in done["static_sha256"].items():
        # The receipt may contain private paths; never export the list or read arbitrary private state.
        if rel not in previous["fixed_configs"] and not (rel.startswith("plugins/") and rel.count("/")==1 and rel.endswith(".jar")):continue
        f=root/rel
        if not f.is_file() or f.is_symlink() or not f.resolve().is_relative_to(root) or digest(f)!=h:
            raise ValueError("completed release artifact no longer matches")
    def row(r):return {"filename":r.get("runtime_file",r["file"]),"sha256":r["sha256"]}
    fixed={}
    for rel in previous["fixed_configs"]:
        f=root/rel
        if not f.is_file() or f.is_symlink() or not f.resolve().is_relative_to(root):raise ValueError("missing fixed config")
        fixed[rel]=digest(f)
    doc={"schema":1,"status":"released","source_commit":done["source_commit"],"released_at":done["at"],
         "scope":"observed post-release inventory; review before replacing current.json",
         "paper":{"filename":"paper.jar","sha256":lock["paper"]["sha256"]},
         "plugins":{r["name"]:row(r) for r in lock["plugins"]},"fixed_configs":fixed,
         "rollback":{"strategy":"reviewed static files only; no old world or ledger restore",
                     "approval_required":True},"pending":["attach release-specific test and compatibility evidence"]}
    validate(doc);validate_lock(doc,lock)
    if audit(root,doc):raise ValueError("observed plugin inventory differs from lock; review artifact mapping")
    with out.open("x",encoding="utf-8") as f:json.dump(doc,f,ensure_ascii=False,indent=2);f.write("\n")
    print("RELEASE_RECORD_READY",out)

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--instance-root",type=Path,help="read-only comparison on an authorized instance")
    p.add_argument("--check-lock",action="store_true",help="verify observed release and current dependency lock align after release")
    p.add_argument("--receipt",type=Path,help="completed approved local driver receipt")
    p.add_argument("--out",type=Path,help="new reviewed release record, outside instance")
    a=p.parse_args()
    doc=validate(load(CURRENT))
    if a.receipt or a.out:
        if not (a.receipt and a.out and a.instance_root):p.error("capture needs --receipt, --out and --instance-root")
        capture(a.instance_root,a.receipt,a.out,load(LOCK),doc);return
    if a.check_lock:validate_lock(doc,load(LOCK))
    print("RELEASE_INVENTORY_OK",doc["source_commit"],len(doc["plugins"]),"plugins")
    if a.instance_root:
        diff=audit(a.instance_root,doc)
        print(json.dumps({"status":"different" if diff else "exact","differences":diff},ensure_ascii=False))
        if diff:raise SystemExit(1)
if __name__=="__main__":main()
