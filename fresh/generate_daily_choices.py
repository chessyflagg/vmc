import argparse, copy, pathlib, yaml
def load_mapping(path):
    return dict(line.split("=",1) for line in pathlib.Path(path).read_text().splitlines() if line.strip() and not line.startswith("#"))
def generate(src,policy):
    original=yaml.safe_load(pathlib.Path(src).read_text())
    output=copy.deepcopy(original); quests=output["quests"]; mapping=load_mapping(policy)
    assert len(mapping)==21 and set(mapping)=={k for k in quests if k.startswith("daily_") and "_alt_" not in k}
    expected={base+"_alt_"+template.rsplit("_",1)[-1] for base,template in mapping.items()}
    current={k for k in quests if k.startswith("daily_") and "_alt_" in k}
    assert current<=expected,"retired or unknown alternate IDs require a reviewed migration"
    for old in current:quests.pop(old)
    for base,template in mapping.items():
        suffix=template.rsplit("_",1)[-1]; alias=base+"_alt_"+suffix
        assert alias not in quests
        a=copy.deepcopy(quests[base]); b=quests[template]
        # Preserve original reward, options, requirements, handover, redo delay and every existing definition.
        a["stages"]["ordered"]["1"]=copy.deepcopy(b["stages"]["ordered"]["1"])
        a["name"]="·".join(a["name"].split("·")[:2])+"·备选"+b["name"].rsplit("·",1)[-1]+"（"+a["name"].rsplit("·",1)[-1]+"组）"
        a["ask-message"]=b["ask-message"]+" 与同组原委托二选一，奖励相同。"
        a["finish-message"]=b["finish-message"]
        # An alternate may require a later story quest (e.g. combat after vol02).
        a["requirements"]["quests"]=list(dict.fromkeys(a["requirements"].get("quests",[])+b["requirements"].get("quests",[])))
        quests[alias]=a
        assert a["rewards"]==quests[base]["rewards"] and a["stages"]["ordered"]["2"]==quests[base]["stages"]["ordered"]["2"]
    assert all(output["quests"][k]==v for k,v in original["quests"].items() if k not in current)
    return original,output
if __name__=="__main__":
    root=pathlib.Path(__file__).resolve().parents[1]
    source=root/"fresh/configs/Quests/storage/quests.yml"
    policy=root/"plugins/progression/resources/daily-choice.properties"
    ap=argparse.ArgumentParser(description="Check or regenerate the 21 reviewed alternate quest routes in the fresh template.")
    ap.add_argument("--write",action="store_true",help="Regenerate reviewed aliases in the static source template")
    args=ap.parse_args()
    old,new=generate(source,policy)
    if args.write:source.write_text(yaml.safe_dump(new,allow_unicode=True,sort_keys=False,width=120),encoding="utf-8")
    elif old!=new:raise SystemExit("daily alternatives differ from approved source; review and use --write")
    print("DAILY_CHOICES_PASS: 21 original groups, 21 same-reward alternatives")
