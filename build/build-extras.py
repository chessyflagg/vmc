#!/usr/bin/env python3
"""Build optional, self-owned plugin adapters without copying private locale data into Git."""
from __future__ import annotations
import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import zipfile
from pathlib import Path
from build import ROOT, argfile, check, run, sha

COMMON = json.loads((ROOT/"build/optional-plugins.lock.json").read_text(encoding="utf-8"))["common_dependencies"]

PROGRESSION_API = [
    "io/wasteland/progression/api/AccountEntitlementService.class",
    "io/wasteland/progression/season/AccountEntitlementLedger.class",
]

def digest(data):
    return hashlib.sha256(data).hexdigest()

def snapshot(path):
    with zipfile.ZipFile(path) as z:
        return {n: digest(z.read(n)) for n in z.namelist() if not n.endswith("/")}

def resource_shape(name, data):
    # Never print actual locale text; pinned hash is the decisive identity check.
    if name.endswith(".json"):
        model=json.loads(data.decode("utf-8"))
        if name=="static-text.json":
            check(isinstance(model,dict) and set(model)=={"categories","researches","recipes","names","lore","itemNames","itemLore","titles"},"Invalid static text fields")
            return {"fields":len(model)}
        if name=="commands.json":
            check(isinstance(model,list) and 1<=len(model)<=500 and all(isinstance(x,dict) and {"role","group","command","title","description","keywords"} <= set(x) for x in model) and len({(x["role"],x["command"]) for x in model})==len(model),"Invalid command catalog shape")
            return {"rows":len(model)}
        if name=="fastmachines-search.json":
            check(isinstance(model,list) and len(model)==19 and all(isinstance(x,dict) and {"id","cn","en"} <= set(x) for x in model),"Invalid search catalog shape")
            return {"rows":len(model)}
    if name=="mechanical-zh.tsv":
        rows=[line.split("\t") for line in data.decode("utf-8").splitlines()]
        ids=[row[0] for row in rows]
        check(len(rows)==213 and len(set(ids))==213 and all(len(row)==5 for row in rows),"Invalid mechanical locale shape")
        check(all(re.fullmatch(r"(?:mech|verticalslabs|demo|railbound|redstonedisplays|blockships):[a-z0-9_]+", row[0]) for row in rows),"Invalid mechanical locale identifiers")
        return {"rows":len(rows),"columns":5}
    raise SystemExit("Unknown private resource name: "+name)

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--jdk",type=Path,required=True)
    g=p.add_mutually_exclusive_group(required=True)
    g.add_argument("--deps",type=Path,action="append",help="one or more directories containing exact locked jar filenames")
    g.add_argument("--server-root",type=Path,help="read-only Paper installation layout")
    p.add_argument("--out",type=Path,required=True,help="empty output directory outside repository")
    p.add_argument("--modules",nargs="+",choices=["tp-guard","guide-locale","mechanical-locale"],default=["tp-guard","guide-locale","mechanical-locale"])
    p.add_argument("--progression-jar",type=Path,help="built progression jar (required by TPGuard)")
    rs=p.add_mutually_exclusive_group()
    rs.add_argument("--resource-jars",type=Path,help="authorized local directory with pinned released locale jars")
    rs.add_argument("--private-resources",type=Path,help="external directory with <module>/<locked-name> resources")
    p.add_argument("--compile-only",action="store_true",help="compile source only; do not package any JAR or claim a locale deployment candidate")
    p.add_argument("--reference",type=Path,help="optional local released jar directory for entry comparison")
    p.add_argument("--verify",action="store_true",help="CampState synthetic regression plus resource schema check when packaged")
    a=p.parse_args()
    out=a.out.resolve()
    check(not out.is_relative_to(ROOT) and not ROOT.is_relative_to(out),"Output must be outside and not an ancestor of repository")
    check(not out.exists() or (out.is_dir() and not any(out.iterdir())),"Use an empty output directory")
    check(len(set(a.modules))==len(a.modules),"Repeated module")
    lock=json.loads((ROOT/"build/optional-plugins.lock.json").read_text(encoding="utf-8"))
    base=json.loads((ROOT/"build/dependencies.lock.json").read_text(encoding="utf-8"))
    deps_by_name={d["file"]:d for d in base["dependencies"]}
    for d in lock["extra_dependencies"]:
        check(d["file"] not in deps_by_name,"Duplicate dependency lock entry")
        deps_by_name[d["file"]]=d
    need=set(COMMON)
    for name in a.modules: need.update(lock["modules"][name]["dependencies"])
    deps={}
    for n in sorted(need):
        d=deps_by_name[n]
        if a.deps:
            candidates=[(r/n).resolve() for r in a.deps if (r/n).is_file()]
            check(candidates,"Missing locked dependency: "+n)
            for c in candidates: check(sha(c)==d["sha256"],"SHA256 mismatch: "+n)
            path=candidates[0]
        else:
            path=(a.server_root/d["layout"]).resolve()
            check(path.is_file(),"Missing locked dependency: "+n)
            check(sha(path)==d["sha256"],"SHA256 mismatch: "+n)
        deps[n]=path
    if "tp-guard" in a.modules:
        check(a.progression_jar is not None and a.progression_jar.is_file(),"TPGuard requires --progression-jar built against the maintained source")
        prog=a.progression_jar.resolve()
        with zipfile.ZipFile(prog) as z:
            y=z.read("plugin.yml").decode("utf-8")
            check(any(l.strip()=="name: WastelandProgression" for l in y.splitlines()) and all(n in z.namelist() for n in PROGRESSION_API),"Wrong progression jar/API")
    suffix=".exe" if os.name=="nt" else ""
    exe=lambda n:a.jdk.resolve()/"bin"/(n+suffix)
    javac,java,jar=exe("javac"),exe("java"),exe("jar")
    for tool in (javac,java,jar): check(tool.is_file(),"Missing JDK tool: "+str(tool))
    version=subprocess.check_output([str(javac),"-version"],stderr=subprocess.STDOUT,text=True).strip()
    check(version.startswith("javac 25."),"Requires JDK 25: "+version)
    # Check private rights-constrained inputs before creating output. No fallback to stale repo dictionaries.
    priv={}
    for module in a.modules:
        m=lock["modules"][module]; priv[module]={}
        files=m["private_resources"]
        if not files or a.compile_only: continue
        if a.resource_jars or (a.server_root and not a.private_resources):
            folder=a.resource_jars or (a.server_root/"plugins")
            origin=folder/m["reference_name"]
            check(origin.is_file() and sha(origin)==m["reference_sha256"],"Missing/mismatched authorized resource jar: "+m["reference_name"])
            with zipfile.ZipFile(origin) as z:
                for n,h in files.items():
                    data=z.read(n)
                    check(digest(data)==h,"Private resource hash mismatch: "+module+"/"+n)
                    priv[module][n]=data
        elif a.private_resources:
            for n,h in files.items():
                f=a.private_resources/module/n
                check(f.is_file() and sha(f)==h,"Missing/mismatched private resource: "+module+"/"+n)
                priv[module][n]=f.read_bytes()
        else:
            raise SystemExit("Locale packaging needs --resource-jars or --private-resources (or --server-root); use --compile-only without licensed resources")
    out.mkdir(parents=True,exist_ok=True)
    report={"javac":version,"mode":"compile-only-no-jars" if a.compile_only else "private-resource-package","dependencies":[{"file":n,"sha256":deps_by_name[n]["sha256"]} for n in sorted(need)],"modules":{},"tests":[]}
    def cp(module,extra=()):
        selected=set(COMMON)|set(lock["modules"][module]["dependencies"])
        paths=[deps[n] for n in sorted(selected)]
        if module=="tp-guard": paths.append(prog)
        return os.pathsep.join(map(str,[*paths,*extra]))
    for name in a.modules:
        m=lock["modules"][name]
        folder=ROOT/m["source_root"]
        sources=[folder/n for n in m["sources"]]
        check(all(s.is_file() for s in sources),"Missing source for "+name)
        classes=out/(name+"-classes"); classes.mkdir()
        af=out/(name+"-sources.txt"); argfile(af,sources)
        run(javac,"-encoding","UTF-8","-proc:none","-cp",cp(name),"-d",classes,"@"+str(af))
        header=(classes/m["main_class"]).read_bytes()[:8]
        check(header[:4]==bytes.fromhex("cafebabe") and int.from_bytes(header[6:8],"big")==69,"Unexpected main class target")
        row={"source_files":len(sources),"class_files":len(list(classes.rglob("*.class")))}
        if name=="tp-guard":row["progression_input_sha256"]=sha(prog)
        if not a.compile_only:
            # Only explicit resources; never copy an old full resource tree.
            for n in m["repo_resources"]: shutil.copyfile(folder/n,classes/n)
            for n,rel in m.get("generated_resources",{}).items():
                f=(ROOT/rel).resolve()
                check(ROOT in f.parents and f.is_file() and Path(n).name==n,"Unsafe generated resource")
                data=f.read_bytes();resource_shape(n,data);(classes/n).write_bytes(data)
                row.setdefault("generated_resources",{})[n]={"source":rel,"sha256":digest(data)}
            row["private_resources"]={}
            for n,data in priv[name].items():
                (classes/n).write_bytes(data)
                row["private_resources"][n]={"sha256":digest(data)}
                if a.verify:
                    row["private_resources"][n]["shape"]=resource_shape(n,data)
            j=out/(name+".jar")
            run(jar,"--create","--file",j,"-C",classes,".")
            with zipfile.ZipFile(j) as z:
                check(m["main_class"] in z.namelist(),"Main class missing")
                meta=z.read("plugin.yml").decode("utf-8")
                check(any(l.strip()=="name: "+m["plugin"] for l in meta.splitlines()),"Plugin metadata mismatch")
                check(set(m["repo_resources"])|set(m["private_resources"])|set(m.get("generated_resources",{})) <= set(z.namelist()),"Missing resources")
            row["jar"]=j.name;row["sha256"]=sha(j)
            if a.reference:
                ref=a.reference/m["reference_name"]
                check(ref.is_file() and sha(ref)==m["reference_sha256"],"Wrong comparison reference: "+m["reference_name"])
                a0,b0=snapshot(ref),snapshot(j)
                row["reference"]={"sha256":sha(ref),"missing":sorted(a0.keys()-b0.keys()),"extra":sorted(b0.keys()-a0.keys()),"changed":sorted(k for k in a0.keys()&b0.keys() if a0[k]!=b0[k])}
        report["modules"][name]=row
        print("BUILT_OPTIONAL" if not a.compile_only else "COMPILED_ONLY",name,row.get("sha256","no-jar"),row["source_files"],row["class_files"],flush=True)
        if a.verify and name=="tp-guard":
            tests=out/"tp-guard-tests";tests.mkdir()
            t=folder/"CampStateTest.java"
            check(t.is_file(),"Missing CampStateTest")
            run(javac,"-encoding","UTF-8","-proc:none","-cp",cp(name,[classes]),"-d",tests,t)
            run(java,"-ea","-cp",cp(name,[classes,tests]),"io.wasteland.tpguard.CampStateTest",cwd=tests)
            report["tests"].append({"module":name,"test":"CampStateTest","status":"PASS"})
        elif a.verify and not a.compile_only:
            report["tests"].append({"module":name,"test":"locked private resources and schema","status":"PASS"})
    (out/"optional-build-report.json").write_text(json.dumps(report,indent=2)+"\n",encoding="utf-8")
    print("OPTIONAL_BUILD_OK",version,report["mode"],"modules",len(report["modules"]),flush=True)
if __name__=="__main__":
    main()
