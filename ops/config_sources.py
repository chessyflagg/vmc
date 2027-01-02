#!/usr/bin/env python3
"""Check generated shared rules and explicit instance-default exceptions."""
import argparse
from pathlib import Path
import yaml

ROOT=Path(__file__).resolve().parents[1]
RULES=("calendar.yml","campaign.tsv","event-rules.yml","expeditions.yml","loop-rewards.yml","rotation.yml")
GUIDE=("industrial-start.json","p4-supplement.json","p4-world-reward-policy.json",
       "p4-world-reward-policy-v4.json","p4-world-reward-policy-v4-midgame.json","p4-world-reward-policy-v4-scarcity.json")

def pairs(root):
    res=root/"plugins/progression/resources"
    rules=root/"rules"
    guide=root/"guide/content"
    # A new duplicate must be explicitly classified, not silently ignored.
    actual={p.name for p in rules.iterdir() if (res/p.name).is_file()}
    if actual!=set(RULES)|{"regions.yml"}:
        raise ValueError("unclassified duplicate rule: "+str(sorted(actual^(set(RULES)|{"regions.yml"}))))
    actual={p.name for p in guide.iterdir() if (res/p.name).is_file()}
    if actual!=set(GUIDE):
        raise ValueError("unclassified guide projection: "+str(sorted(actual^set(GUIDE))))
    return [(rules/n,res/n) for n in RULES]+[(res/n,guide/n) for n in GUIDE]

def check(root=ROOT,write=False):
    rows=pairs(root)
    res=root/"plugins/progression/resources"
    region=yaml.safe_load((res/"regions.yml").read_text(encoding="utf-8"))
    if region.get("enabled") is not False or region.get("regions"):
        raise ValueError("bundled regions fallback must remain disabled and empty")
    changed=[]
    for source,target in rows:
        content=source.read_bytes()
        if content!=target.read_bytes():
            if write:target.write_bytes(content);changed.append(str(target.relative_to(root)))
            else:raise ValueError(f"generated copy differs: {target.relative_to(root)}; edit {source.relative_to(root)} and regenerate")
    print("CONFIG_SOURCES_OK",len(rows),"shared pairs; explicit region fallback;",len(changed),"regenerated")
    return changed

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--write",action="store_true",help="regenerate only the declared static copies")
    check(write=p.parse_args().write)
