#!/usr/bin/env python3
"""Rebuild the GPL Frost patch; compare modified class bytes with the approved baseline."""
import argparse, json, shutil, subprocess, sys, tempfile, zipfile, hashlib, os
from pathlib import Path
HERE=Path(__file__).resolve().parent;ROOT=HERE.parents[1]
sys.path.insert(0,str(ROOT/"ops"));import dev

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument("--original",type=Path,required=True);p.add_argument("--deps",type=Path,action="append",required=True);p.add_argument("--jdk",type=Path);p.add_argument("--out",type=Path,required=True);a=p.parse_args()
    m=dev.jsonfile(HERE/"manifest.json");out=a.out.resolve();dev.require(not out.exists() and not dev.within(out,ROOT),"use a new output JAR outside checkout")
    dev.require(dev.digest(a.original)==m["original_sha256"],"upstream xApocalypse hash mismatch")
    locked={x["file"]:x["sha256"] for x in dev.dep_entries()};locked.update({x["file"]:x["sha256"] for x in dev.jsonfile(ROOT/"dev/patch-inputs.json")["artifacts"]})
    wanted=dev.jsonfile(ROOT/"build/optional-plugins.lock.json")["common_dependencies"]+["asm-9.11.1.jar","annotations-26.0.2.jar"]
    deps=[]
    for name in wanted:
        q=dev.locate([x.resolve() for x in a.deps],name,locked[name]);dev.require(q is not None,"missing exact dependency "+name);deps.append(q)
    java=dev.java_path(a.jdk);javac=dev.java_path(a.jdk,compiler=True)
    with tempfile.TemporaryDirectory(prefix="vmc-frost-") as td:
        base=Path(td);cp=os.pathsep.join(map(str,[a.original.resolve(),*deps]));tmp=base/"candidate.jar"
        subprocess.run([javac,"-encoding","UTF-8","-proc:none","-cp",cp,"-d",str(base),str(HERE/"FrostPatch.java"),str(HERE/"VolcanoFrostHorde.java")],check=True)
        subprocess.run([java,"-cp",os.pathsep.join([str(base),cp]),"FrostPatch",str(a.original.resolve()),str(tmp),str(base/"com/deleted/xapocalypse/VolcanoFrostHorde.class")],check=True)
        with zipfile.ZipFile(a.original) as old,zipfile.ZipFile(tmp) as new:
            names=set(old.namelist())|set(new.namelist());changed={n for n in names if n not in old.namelist() or n not in new.namelist() or old.read(n)!=new.read(n)}
            dev.require(changed==set(m["changed_class_sha256"]),"unexpected changed entries")
            same=all(hashlib.sha256(new.read(n)).hexdigest()==h for n,h in m["changed_class_sha256"].items())
        # The historical artifact was repacked by Python ZIP with deterministic metadata.
        # The Java patcher produces identical entries; normalize only the ZIP container.
        normalized=base/"normalized.jar"
        with zipfile.ZipFile(tmp) as source,zipfile.ZipFile(normalized,"w",zipfile.ZIP_DEFLATED) as dest:
            for name in source.namelist():
                entry=zipfile.ZipInfo(name,date_time=(2026,12,22,12,37,12));entry.create_system=3;entry.compress_type=zipfile.ZIP_DEFLATED
                entry.external_attr=((0o40775<<16)|0x10) if entry.is_dir() else (0o600<<16)
                dest.writestr(entry,source.read(name))
        out.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(normalized,out)
        print("FROST_BUILD",out.name,"sha256",dev.digest(out),"reference classes match",same,"exact archive",dev.digest(out)==m["candidate_sha256"])
        if not same:raise SystemExit("Candidate differs from approved class bytes; review before using or updating lock")
if __name__=="__main__":main()
