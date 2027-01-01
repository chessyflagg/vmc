#!/usr/bin/env python3
"""Parse all rule YAML and validate chapter/goal references without starting Paper."""
from pathlib import Path
import yaml
ROOT=Path(__file__).resolve().parents[1]
class UniqueLoader(yaml.SafeLoader):pass

def mapping(loader,node,deep=False):
    loader.flatten_mapping(node);out={}
    for k,v in node.value:
        key=loader.construct_object(k,deep=deep)
        if key in out:raise ValueError(f"duplicate YAML key {key!r}, line {k.start_mark.line+1}")
        out[key]=loader.construct_object(v,deep=deep)
    return out
UniqueLoader.add_constructor(yaml.resolver.BaseResolver.DEFAULT_MAPPING_TAG,mapping)

def read_activity_weights(version):
    path=ROOT/"plugins/progression/resources"/("activity-policy-"+version+".properties")
    table={}
    for line in path.read_text(encoding="utf-8").splitlines():
        line=line.strip()
        if not line or line.startswith("#"):continue
        key,value=line.split("=",1)
        if key in table:raise ValueError(f"duplicate activity policy {key}")
        if key=="policy":
            if value!="activity-"+version:raise ValueError("unexpected activity policy version")
            table[key]=value
            continue
        weights={}
        for pair in value.split(","):
            goal,weight=pair.split(":",1)
            n=int(weight)
            if not goal or n<1 or n>100 or goal in weights:raise ValueError(f"invalid activity weight {key}.{goal}")
            weights[goal]=n
        if sum(weights.values())!=100:raise ValueError(f"activity weights must sum to 100: {key}")
        table[key]=weights
    if "policy" not in table:raise ValueError("missing activity policy version")
    del table["policy"]
    return table

def activity_weights():
    table=read_activity_weights("v1")
    v2=read_activity_weights("v2")
    if set(table)&set(v2):raise ValueError("duplicate activity policy template across versions")
    table.update(v2)
    checked=0
    for filename,section,category in (("rotation.yml","weekly","weekly"),("expeditions.yml","expeditions","expedition"),("event-rules.yml","incidents","incident")):
        data=yaml.load((ROOT/"rules"/filename).read_text(encoding="utf-8"),Loader=UniqueLoader)[section]
        if category=="weekly":
            # Optional overlays have their own authored weights, but are never installed by the default fresh profile.
            optional=ROOT/"examples/rewards-activities/regional-weeklies"
            extra=yaml.load((optional/"rotation.yml").read_text(encoding="utf-8"),Loader=UniqueLoader)["weekly"]
            rewards=yaml.load((optional/"loop-rewards.yml").read_text(encoding="utf-8"),Loader=UniqueLoader)["weekly"]
            if set(extra)&set(data) or set(extra)!=set(rewards):
                raise ValueError("regional weekly template/reward keys conflict")
            for name,row in extra.items():
                import re
                goals=row["goals"]
                if not re.fullmatch(r"[a-z0-9_]{1,48}",row.get("requires-region","")) or goals.get("regional_survey",{}).get("type")!="visit" or not any(g["type"]=="kill" and g["arg"]=="managed_local" for g in goals.values()):
                    raise ValueError("invalid gated regional weekly "+name)
                if not rewards[name].get("pack") or not rewards[name].get("bonus-pool"):
                    raise ValueError("regional weekly rewards missing "+name)
            data={**data,**extra}
        for template,row in data.items():
            key=f"{category}.{template}"
            goals=row["goals"]
            if set(table.get(key,{}))!=set(goals):
                raise ValueError(f"activity goal/weight keys differ: {key}")
            if any(type(g.get("target")) is not int or g["target"]<1 for g in goals.values()):
                raise ValueError(f"invalid activity target: {key}")
            checked+=1
        extra={k for k in table if k.startswith(category+".")}-{f"{category}.{k}" for k in data}
        if extra:raise ValueError(f"orphan activity weights: {sorted(extra)}")
    festival=yaml.load((ROOT/"rules/calendar.yml").read_text(encoding="utf-8"),Loader=UniqueLoader)["festivals"]
    for key,weights in table.items():
        if not key.startswith("festival."):continue
        name=key.split(".",1)[1]
        if name not in festival or set(weights)!=set(festival[name]["goals"]):raise ValueError(f"festival goal/weight keys differ: {key}")
        checked+=1
    print(f"ACTIVITY_WEIGHTS_OK {checked} authored templates")

def monster_profiles():
    from decimal import Decimal
    profiles=yaml.load((ROOT/"rules/difficulty-profiles.yml").read_text(encoding="utf-8"),Loader=UniqueLoader)
    fresh=yaml.load((ROOT/"fresh/configs/xApocalypse/config.yml").read_text(encoding="utf-8"),Loader=UniqueLoader)["zombie-classes"]
    expected={"SWARMER","TANK","RUNNER","NURSE","SPITTER","SCORCHED","PSYCHOPATH","FROST","WEBBER","BURSTER","MINER"}
    for era in range(1,5):
        weights=profiles[f"era-{era}"]["apocalypse"]["zombie-classes"]["weights"]
        if set(weights)!=expected or sum(Decimal(str(v)) for v in weights.values())!=1 or any(not 0<=v<=1 for v in weights.values()):
            raise ValueError(f"invalid monster weights era {era}")
        if weights["MINER"]!=0 or weights["WEBBER"]!=0:
            raise ValueError("block-changing variants require a separately approved protection implementation")
        if era==1 and weights!=fresh["weights"]:raise ValueError("fresh first era monster weights diverged")
    if fresh["miner"]["breakables"] or fresh["webber"]["web_count"]!=0 or fresh["burster"]["break_blocks"]:
        raise ValueError("block-changing monster safeguard not configured")
    print("MONSTER_PROFILES_OK 4 eras, fresh weights and block safety")

def main():
    from config_sources import check
    check()
    paths=sorted((ROOT/"rules").glob("*.yml"))
    for p in paths:
        data=yaml.load(p.read_text(encoding="utf-8"),Loader=UniqueLoader)
        if not isinstance(data,dict):raise ValueError(f"expected mapping: {p.name}")
    chapters={};goals={}
    for i,line in enumerate((ROOT/"rules/campaign.tsv").read_text(encoding="utf-8").splitlines(),1):
        if not line.strip() or line.lstrip().startswith("#"):continue
        a=line.split("|"); kind=a[0]; key=int(a[1])
        if kind=="C":
            if len(a)!=5 or key in chapters or not a[3]:raise ValueError(f"invalid chapter row {i}")
            chapters[key]=set(map(int,filter(None,a[4].split(","))))
        elif kind=="G":
            if len(a)!=7 or (key,a[2]) in goals or not a[2] or int(a[6])<=0:raise ValueError(f"invalid goal row {i}")
            goals[key,a[2]]=True
        else:raise ValueError(f"unknown rule row {i}")
    for key,deps in chapters.items():
        if not deps.issubset(chapters) or any(x>=key for x in deps):raise ValueError(f"invalid chapter prerequisite {key}")
    if not {k for k,_ in goals}.issubset(chapters):raise ValueError("unknown chapter in goal")
    activity_weights()
    monster_profiles()
    print(f"RULES_OK {len(paths)} YAML files, {len(chapters)} chapter rows, {len(goals)} goals")
if __name__=="__main__":main()
