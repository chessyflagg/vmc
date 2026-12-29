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

def main():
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
    print(f"RULES_OK {len(paths)} YAML files, {len(chapters)} chapter rows, {len(goals)} goals")
if __name__=="__main__":main()
