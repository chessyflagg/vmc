#!/usr/bin/env python3
"""Check/refresh the exact fresh-instance configuration list; no server access."""
import argparse, hashlib, json, re
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1];PROFILE=ROOT/"fresh/profile.json"
def require(ok,msg):
    if not ok:raise SystemExit(msg)
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument("--refresh",action="store_true",help="update approved static file hashes after review")
    a=p.parse_args();d=json.loads(PROFILE.read_text(encoding="utf-8"))
    ids=set(d["scene_npc_ids"]); allowed=ids|{"00000000-0000-0000-0000-000000000000"}
    uuid=re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}",re.I)
    target=set();changed=[]
    for row in d["files"]:
        rel=Path(row["source"]);f=ROOT/rel;t=Path(row["target"])
        require(not rel.is_absolute() and not t.is_absolute() and ".." not in rel.parts+t.parts and str(t) not in target,"unsafe/duplicate profile path")
        require(rel.parts[0] in ("rules","fresh","guide","ops") and f.is_file() and not f.is_symlink() and ROOT in f.resolve().parents,"missing profile input "+str(rel))
        require(t.name not in ("entry-hints.tsv","feedback-private.json","ops.json","usercache.json","whitelist.json") and t.suffix not in (".ledger",".lock",".mca",".dat",".nbt"),"instance state cannot enter fresh profile")
        found=set(uuid.findall(f.read_text(encoding="utf-8-sig")))
        require(not found or (row["kind"] in ("scene-template","staged-config","static-catalog") and found<=allowed),"unknown UUID in "+str(rel))
        h=sha(f)
        if h!=row["sha256"]:
            if a.refresh:row["sha256"]=h;changed.append(str(rel))
            else:raise SystemExit("fresh template changed: "+str(rel)+"; review and use --refresh to update static hash")
        target.add(str(t))
    effective=sha(ROOT/"fresh/catalog/approved-rewards.json")
    plan=json.loads((ROOT/"guide/content/p3-plan.json").read_text(encoding="utf-8"))
    policies=[json.loads((ROOT/"plugins/progression/resources"/n).read_text(encoding="utf-8")) for n in ("p4-world-reward-policy.json","p4-world-reward-policy-v4.json","p4-world-reward-policy-v4-midgame.json","p4-world-reward-policy-v4-scarcity.json")]
    require(effective==d["reward_sha256"]==plan["catalogSha256"] and all(x["baseline_catalog_sha256"]==effective for x in policies),
            "approved catalog/guide/P4 bindings differ; reward version change must be reviewed explicitly")
    first=min(c["chapter"] for c in policies[0]["chapters"] if isinstance(c.get("tierCombined"),dict))
    require(first==4,"approved full-tier boundary changed; review fresh policy before publishing")
    if a.refresh:PROFILE.write_text(json.dumps(d,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    print("FRESH_PROFILE_PASS",len(target),"static targets",len(changed),"refreshed; catalog bound; first full tier",first)
if __name__=="__main__":main()
