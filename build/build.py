#!/usr/bin/env python3
"""Build the maintained progression and TPA bridge, without modifying any source or server."""
from __future__ import annotations
import argparse, hashlib, json, os, shutil, subprocess, sys, zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MODULES = {
    "progression": ("WastelandProgression", "io/wasteland/progression/WastelandProgression.class", "WastelandProgression-1.0.0-p3-rev5-release.jar"),
    "tpa-bridge": ("P3TpaCouponDurableBridge", "io/wasteland/tpacoupon/TpaCouponDurablePlugin.class", "P3TpaCouponDurableBridge-1.0.0-p3-candidate.jar"),
}
def fail(message):
    raise SystemExit(message)
def check(cond, message):
    if not cond:
        fail(message)
def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()
def run(*args, cwd=None):
    subprocess.run([str(v) for v in args], check=True, cwd=cwd)
def argfile(path, files):
    values = []
    for file in sorted(files):
        # javac argfile supports quoted paths; normalized forward slash also works on Windows.
        v = file.resolve().as_posix()
        check('"' not in v and '\n' not in v and '\r' not in v, "Unsupported source filename: " + str(file))
        values.append('"' + v + '"')
    check(values, "No Java sources: " + str(path))
    path.write_text("\n".join(values) + "\n", encoding="utf-8")
def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--jdk",type=Path,required=True,help="JDK 25 root")
    g=p.add_mutually_exclusive_group(required=True)
    g.add_argument("--deps",type=Path,help="directory containing locked jar filenames")
    g.add_argument("--server-root",type=Path,help="read-only server/dependency layout matching lock")
    p.add_argument("--out",type=Path,required=True,help="new empty output directory outside the repository")
    p.add_argument("--verify",action="store_true",help="run focused synthetic regression")
    p.add_argument("--reference",type=Path,help="optional local directory with two released reference jars")
    a=p.parse_args()
    out=a.out.resolve()
    check(not out.is_relative_to(ROOT) and not ROOT.is_relative_to(out), "Output must be outside and not an ancestor of repository")
    check(not out.exists() or (out.is_dir() and not any(out.iterdir())), "Use an empty output directory")
    lock=json.loads((ROOT/"build/dependencies.lock.json").read_text(encoding="utf-8"))
    deps=[]
    for d in lock["dependencies"]:
        source=(a.deps/d["file"]) if a.deps else (a.server_root/d["layout"])
        check(source.is_file(), "Missing locked dependency: "+d["file"])
        check(sha(source)==d["sha256"], "SHA256 mismatch: "+d["file"])
        deps.append(source.resolve())
    suffix=".exe" if os.name=="nt" else ""
    exe=lambda n:a.jdk.resolve()/"bin"/(n+suffix)
    javac, jar, java=exe("javac"),exe("jar"),exe("java")
    for tool in (javac,jar,java):
        check(tool.is_file(),"Missing JDK tool: "+str(tool))
    version=subprocess.check_output([str(javac),"-version"],stderr=subprocess.STDOUT,text=True).strip()
    check(version.startswith("javac 25."),"Requires JDK 25, got: "+version)
    out.mkdir(parents=True,exist_ok=True)
    result={"javac":version,"dependencies":[{"file":d["file"],"sha256":d["sha256"]} for d in lock["dependencies"]],"modules":{},"tests":[]}
    def cp(*extra):
        return os.pathsep.join(map(str,[*deps,*extra]))
    def compile(name, sources, classes, extras=()):
        classes.mkdir()
        arg=out/(name+"-sources.txt")
        argfile(arg,sources)
        run(javac,"-encoding","UTF-8","-proc:none","-cp",cp(*extras),"-d",classes,"@"+str(arg))
    def snapshot(jar_path):
        with zipfile.ZipFile(jar_path) as j:
            return {n:hashlib.sha256(j.read(n)).hexdigest() for n in j.namelist() if not n.endswith("/")}
    built={}
    for module,(plugin,main_entry,refname) in MODULES.items():
        base=ROOT/"plugins"/module
        sources=list((base/"src").rglob("*.java"))
        classes=out/(module+"-classes")
        compile(module,sources,classes,tuple(built.values()))
        # Copy only the declared resource tree, never server runtime files.
        shutil.copytree(base/"resources",classes,dirs_exist_ok=True)
        dest=out/(module+".jar")
        run(jar,"--create","--file",dest,"-C",classes,".")
        with zipfile.ZipFile(dest) as z:
            plugin_yaml=z.read("plugin.yml").decode("utf-8")
            check(any(l.strip()=="name: "+plugin for l in plugin_yaml.splitlines()),"Plugin metadata mismatch: "+module)
            check(main_entry in z.namelist(),"Main class missing: "+module)
            header=z.read(main_entry)[:8]
            check(header[:4]==bytes.fromhex("cafebabe") and int.from_bytes(header[6:8],"big")==69,"Unexpected class file target: "+module)
        row={"jar":dest.name,"sha256":sha(dest),"source_files":len(sources),"class_files":len(list(classes.rglob("*.class"))),"reference_name":refname}
        if a.reference:
            orig=(a.reference/refname).resolve()
            check(orig.is_file(),"Reference jar missing: "+refname)
            old,new=snapshot(orig),snapshot(dest)
            row["reference"]={"sha256":sha(orig),"missing":sorted(old.keys()-new.keys()),"extra":sorted(new.keys()-old.keys()),"changed":sorted(k for k in old.keys()&new.keys() if old[k]!=new[k])}
        result["modules"][module]=row
        built[module]=dest
        print("BUILT",module,row["source_files"],row["class_files"],row["sha256"],flush=True)
    if a.verify:
        cases=[
            ("plugins/progression/tests/EventRewardLedgerTest.java","io.wasteland.progression.EventRewardLedgerTest",True),
            ("plugins/progression/tests/P4WorldRewardPolicyTest.java","io.wasteland.progression.season.P4WorldRewardPolicyTest",False),
            ("plugins/progression/tests/P4WorldRewardStateTest.java","io.wasteland.progression.season.P4WorldRewardStateTest",False),
            ("plugins/tpa-bridge/tests/DurableTpaCouponBridgeTest.java","io.wasteland.tpacoupon.DurableTpaCouponBridgeTest",True),
            ("plugins/tpa-bridge/tests/IncomingPromptTest.java","io.wasteland.tpacoupon.IncomingPromptTest",False),
            ("plugins/progression/tests/QuestObjectiveDisplayTest.java","io.wasteland.progression.QuestObjectiveDisplayTest",False),
            ("plugins/progression/tests/HandbookClickTest.java","io.wasteland.progression.HandbookClickTest",False),
            ("plugins/progression/tests/NicknameEventDisplayTest.java","io.wasteland.progression.NicknameEventDisplayTest",False),
            ("plugins/progression/tests/NicknameMapDisplayTest.java","io.wasteland.progression.NicknameMapDisplayTest",False),
            ("plugins/tpa-bridge/tests/NicknameLangBridgeTest.java","io.wasteland.tpacoupon.NicknameLangBridgeTest",False),
            ("build/tests/ActivityPolicySmoke.java","io.wasteland.progression.ActivityPolicySmoke",True),
            ("plugins/progression/tests/io/wasteland/progression/ActivityAccessCheck.java","io.wasteland.progression.ActivityAccessCheck",False),
            ("plugins/progression/tests/NativeQuestViewsRegression.java","io.wasteland.progression.NativeQuestViewsRegression",False),
        ]
        source=[ROOT/s[0] for s in cases]
        check(all(s.is_file() for s in source),"Missing representative test source(s)")
        test_classes=out/"test-classes"
        compile("representative-tests",source,test_classes,tuple(built.values()))
        for _,class_name,needs_state in cases:
            state=out/"test-state"/class_name
            state.mkdir(parents=True)
            args=(state,) if needs_state else ()
            run(java,"-ea","-cp",cp(*built.values(),test_classes),class_name,*args,cwd=state)
            result["tests"].append({"class":class_name,"status":"PASS"})
    (out/"build-report.json").write_text(json.dumps(result,indent=2)+"\n",encoding="utf-8")
    print("BUILD_OK",version,"representative_tests",len(result["tests"]),flush=True)
if __name__=="__main__":
    main()
