#!/usr/bin/env python3
"""Build a JEG candidate from its exact upstream JAR, source patch and selected dependencies."""
import argparse, json, shutil, subprocess, tempfile, sys, zipfile, re, hashlib, os
from pathlib import Path
HERE=Path(__file__).resolve().parent; ROOT=HERE.parents[1]
sys.path.insert(0,str(ROOT/"ops"));import dev

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument("--original",type=Path,required=True);p.add_argument("--deps",type=Path,action="append",required=True);p.add_argument("--jdk",type=Path);p.add_argument("--out",type=Path,required=True);a=p.parse_args()
    m=json.loads((HERE/"manifest.json").read_text());out=a.out.resolve()
    dev.require(not out.exists() and not dev.within(out,ROOT),"use a new output JAR outside the checkout")
    dev.require(dev.digest(a.original)==m["original_sha256"],"original JEG hash mismatch")
    src=HERE/"RecipeCompletionUtils.java";patch=HERE/"JEG-2.1.78-p4.patch"
    dev.require(dev.digest(src)==m["official_source_sha256"] and dev.digest(patch)==m["patch_sha256"],"source or patch changed; review before repinning")
    common=dev.jsonfile(ROOT/"build/optional-plugins.lock.json")["common_dependencies"]
    wanted=set(common)|{"Slimefun-Legacy4.1.86.jar","annotations-26.0.2.jar"}|set(m["compile_dependencies"])
    locked=m["compile_classpath_sha256"]|m["compile_dependencies"]
    paths=[a.original.resolve()]
    for name in sorted(wanted):
        f=dev.locate([x.resolve() for x in a.deps],name,locked[name]);dev.require(f is not None,"missing exact dependency "+name);paths.append(f)
    javac=dev.java_path(a.jdk,compiler=True)
    with tempfile.TemporaryDirectory(prefix="vmc-jeg-") as td:
        base=Path(td); target=base/"src/main/java/com/balugaq/jeg/utils/RecipeCompletionUtils.java";target.parent.mkdir(parents=True);target.write_bytes(src.read_text(encoding="utf-8").encode("utf-8"))
        work_patch=base/"recipe.patch";work_patch.write_bytes(patch.read_text(encoding="utf-8").encode("utf-8"))
        subprocess.run(["git","apply","--check",str(work_patch)],cwd=base,check=True)
        subprocess.run(["git","apply",str(work_patch)],cwd=base,check=True)
        classes=base/"classes";classes.mkdir();subprocess.run([javac,"-encoding","UTF-8","-proc:none","-cp",os.pathsep.join(map(str,paths)),"-d",str(classes),str(target)],check=True)
        out.parent.mkdir(parents=True,exist_ok=True);tmp=base/"candidate.jar";class_name=m["changed_entries"][0]
        with zipfile.ZipFile(a.original) as zin,zipfile.ZipFile(tmp,"w") as zout:
            for info in zin.infolist():
                b=zin.read(info)
                if info.filename==class_name:b=(classes/class_name).read_bytes()
                elif info.filename=="plugin.yml":b,n=re.subn(rb"(?m)^(version:.*)2\.1\.78",rb"\g<1>2.1.78-p4-fix",b,count=1);dev.require(n==1,"unexpected plugin version")
                zout.writestr(info,b)
        with zipfile.ZipFile(a.original) as old,zipfile.ZipFile(tmp) as new:
            changed={n for n in old.namelist() if old.read(n)!=new.read(n)}
            dev.require(old.namelist()==new.namelist() and changed==set(m["changed_entries"]),"unexpected changed entries")
            same=all(hashlib.sha256(new.read(n)).hexdigest()==h for n,h in m["changed_entry_sha256"].items())
        shutil.copyfile(tmp,out)
        print("JEG_BUILD",out.name,"sha256",dev.digest(out),"reference entries match",same,"exact archive",dev.digest(out)==m["candidate_sha256"])
        if not same:raise SystemExit("Candidate differs from approved class bytes; review before using or updating lock")
if __name__=="__main__":main()
