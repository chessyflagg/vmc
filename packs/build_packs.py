#!/usr/bin/env python3
"""Rebuild release v2/v2.2 .mrpack metadata+text overrides; never fetch or bundle binaries."""
import argparse
import hashlib
import json
import re
from pathlib import Path, PurePosixPath
import zipfile

from verify_lock import verify

HERE=Path(__file__).resolve().parent
TEMPLATE=HERE/"overrides-templates"
TIERS=("light","standard","immersive")
def require(ok,why):
    if not ok:raise SystemExit(why)
def sha(raw):return hashlib.sha256(raw).hexdigest()
def file_sha(p):
    with p.open("rb") as f:return hashlib.file_digest(f,"sha256").hexdigest()
def read_text(n):return (TEMPLATE/n).read_text(encoding="utf-8") # canonical LF across checkouts
def rendered_row(v,params):
    return v.format(**params).encode("utf-8")
def current_entries(lock,spec,level,tier):
    pack=next(p for p in lock["packs"] if p["tier"]==tier)
    cfg=spec["tiers"][tier]
    selected=lock["baseline"]+[m["entry"] for m in lock["modules"] if m["level"]<=level]
    version=pack["version"]
    require(re.fullmatch(r"[0-9A-Za-z.-]+",version) is not None and
            pack["file"]=="wasteland-fabric-"+version+".mrpack","unexpected artifact identity")
    index={"formatVersion":1,"game":"minecraft","versionId":version,"name":cfg["name"],
           "summary":cfg["summary"],"files":selected,
           "dependencies":{"minecraft":lock["minecraft"],"fabric-loader":lock["fabric_loader"]}}
    # Preserve exact released index serialization and input order from the one shared lock.
    entries={"modrinth.index.json":json.dumps(index,ensure_ascii=False,indent=2).encode("utf-8")}
    entries["overrides/README-WASTELAND.txt"]=rendered_row(read_text("README-WASTELAND.txt.tpl"),cfg)
    entries["overrides/config/lambdynlights.toml"]=rendered_row(read_text("lambdynlights.toml.tpl"),cfg)
    if level>=1:
        entries["overrides/config/xaero/minimap/profiles/default.cfg"]=read_text("xaero-minimap.cfg").encode("utf-8")
        radar=read_text("xaero-entity-radar.json")
        r=json.loads(radar)
        require(r["excludeMode"]=="ALL_BUT" and r["excludeList"]==["minecraft:player","minecraft:villager"]
                and r["settingOverrides"]["displayed"] is False and len(r["subCategories"])==2,
                "local radar must fail closed outside selected players and public named villagers")
        require(r["subCategories"][0]["hardInclude"]=="players" and
                r["subCategories"][1]["includeList"]==["minecraft:villager"] and
                r["subCategories"][1]["excludeMode"]=="ALL_BUT" and
                r["subCategories"][1]["excludeList"]==["custom-name;营地工程师","custom-name;战地医官"],
                "named NPC allowlist drift")
        entries["overrides/config/xaero/minimap/profiles/entity_radar_categories/default.cfg.json"]=radar.encode("utf-8")
        entries["overrides/config/neat-client.json5"]=read_text("neat-client.json5").encode("utf-8")
        entries["overrides/config/xaero/world-map/profiles/default.cfg"]=read_text("xaero-world-map.cfg").encode("utf-8")
        options=read_text("options.txt")
        # A reviewed resourcepack is a download manifest entry, not binary content in overrides.
        packs=json.loads(next(s.split(":",1)[1] for s in options.splitlines() if s.startswith("resourcePacks:")))
        require(packs[0]=="vanilla" and all(p.startswith("file/") and
            any(e["path"]=="resourcepacks/"+p.removeprefix("file/") for e in selected) for p in packs[1:]),
            "default resourcepack not present in locked files")
        entries["overrides/options.txt"]=options.encode("utf-8")
    else:
        entries["overrides/options.txt"]=read_text("options-light.txt").encode("utf-8")
    if tier=="immersive":
        iris=read_text("iris.properties")
        props=dict(l.split("=",1) for l in iris.splitlines() if l and not l.startswith("#"))
        # Keep author preset; only the two user-approved ore lighting options are overridden.
        require(set(props)=={"enableShaders","shaderPack"} and props["enableShaders"]=="true",
            "immersive shader must be ON with author default parameters")
        require(any(e["path"]=="shaderpacks/"+props["shaderPack"] for e in selected),
            "selected shader missing from locked files")
        entries["overrides/config/iris.properties"]=iris.encode("utf-8")
        ore=read_text("complementary-ores.properties")
        settings=dict(l.split("=",1) for l in ore.splitlines() if l and not l.startswith("#"))
        require(settings=={"GLOWING_ORE_MASTER":"2","COLORED_LIGHTING":"128"},
            "ore lighting override must be restricted to glowing ores ON and lowest 4-chunk tracing")
        entries["overrides/shaderpacks/"+props["shaderPack"]+".txt"]=ore.encode("utf-8")
    else:require(not any(e["path"].startswith("shaderpacks/") for e in selected),"unexpected shader in this tier")
    # Every safe text member explicitly generated, nothing copied from the local instance.
    require(all(not PurePosixPath(n).is_absolute() and ".." not in PurePosixPath(n).parts
                and (n=="modrinth.index.json" or n.startswith("overrides/")) for n in entries),"entry path")
    actual={n:sha(raw) for n,raw in entries.items()}
    require(actual==cfg["member_sha256"],"pinned member drift for "+tier+"; review new release spec before rebuilding")
    return pack,entries

def make_zip(dest,entries):
    # Rebuild is deterministic for a fixed Python/zlib version; old pack's .NET
    # compression and timestamp metadata are not promised to reproduce byte-for-byte.
    with zipfile.ZipFile(dest,"x",compression=zipfile.ZIP_DEFLATED,compresslevel=9) as z:
        for name,raw in entries.items():
            i=zipfile.ZipInfo(name,(2026,12,29,0,0,0))
            i.create_system=3
            i.external_attr=(0o100644<<16)
            z.writestr(i,raw,compress_type=zipfile.ZIP_DEFLATED,compresslevel=9)
def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--lock",type=Path,default=HERE/"client-packs-v2-lock.json")
    p.add_argument("--out",type=Path,required=True,help="new empty directory outside the repository")
    p.add_argument("--reference-dir",type=Path,help="read-only current approved .mrpack directory for byte/member comparison")
    a=p.parse_args()
    source_root=HERE.parent
    out=a.out.resolve()
    require(not out.is_relative_to(source_root) and not source_root.is_relative_to(out),"output must be outside repo/candidate")
    require(not out.exists() or (out.is_dir() and not any(out.iterdir())),"output must be new/empty")
    if a.reference_dir:
        ref=a.reference_dir.resolve()
        require(not out.is_relative_to(ref) and not ref.is_relative_to(out),"output and reference must be independent")
    lock=json.loads(a.lock.read_text(encoding="utf-8-sig"))
    spec=json.loads((HERE/"rebuild-release-v2.json").read_text(encoding="utf-8"))
    require(spec["schema"]=="wasteland-client-packs-rebuild-v2" and
            spec["reference_lock_schema"]==lock["schema"],"release spec schema")
    total=verify(lock)
    all_packs=[current_entries(lock,spec,level,tier) for level,tier in enumerate(TIERS)]
    out.mkdir(parents=True,exist_ok=True)
    report={"lock_sha256":file_sha(a.lock),"official_entries":total,"packs":[],"runtime_verified":False}
    for pack,entries in all_packs:
        f=out/pack["file"];make_zip(f,entries)
        with zipfile.ZipFile(f) as z:
            require(z.namelist()==list(entries) and all(z.read(n)==raw for n,raw in entries.items()),"generated zip member mismatch")
        orig=pack["sha256"]
        checked=False
        if a.reference_dir:
            ref=a.reference_dir/pack["file"]
            require(ref.is_file() and file_sha(ref)==orig,"reference whole SHA drift: "+pack["tier"])
            with zipfile.ZipFile(ref) as z:
                require(len(z.namelist())==len(entries) and set(z.namelist())==set(entries),"reference member set")
                require(all(z.read(n)==raw for n,raw in entries.items()),"reference byte-content drift")
            checked=True
        rebuilt=file_sha(f)
        row={"tier":pack["tier"],"file":f.name,"version":pack["version"],"locked_files":pack["files"],
             "member_count":len(entries),"all_member_sha256_match":True,"reference_bytes_match":checked,
             "original_zip_sha256":orig,"rebuilt_zip_sha256":rebuilt,"rebuilt_size":f.stat().st_size}
        report["packs"].append(row)
        print("PACK_REBUILD_PASS",pack["tier"],"files",pack["files"],"members",len(entries),"reference_bytes",checked,"zip_sha_same",orig==rebuilt)
    (out/"build-report.json").write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    (out/"SHA256SUMS.rebuilt.txt").write_text("".join(r["rebuilt_zip_sha256"]+"  "+r["file"]+"\n" for r in report["packs"]),encoding="utf-8")
    print("PACK_METADATA_ONLY_PASS, no downloads or client runtime tests")
if __name__=="__main__":main()
