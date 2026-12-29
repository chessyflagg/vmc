#!/usr/bin/env python3
"""Run the reusable reward/activity walkthrough against a verified existing progression artifact.
No server start, no real player/world files; all writes are in a temporary directory."""
import argparse, hashlib, json, os, subprocess, tempfile
from pathlib import Path

HERE=Path(__file__).resolve().parent
ROOT=HERE.parent.parent
def sha(p):
    with p.open("rb") as f:return hashlib.file_digest(f,"sha256").hexdigest()
def require(b,msg):
    if not b:raise SystemExit(msg)
def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--repo",type=Path,default=ROOT,help="clean repository root with build/dependencies.lock.json")
    p.add_argument("--jdk",type=Path,required=True)
    dep=p.add_mutually_exclusive_group(required=True)
    dep.add_argument("--deps",type=Path,help="locked JAR directory")
    dep.add_argument("--server-root",type=Path,help="read-only dependency layout, no runtime state read")
    artifact=p.add_mutually_exclusive_group(required=True)
    artifact.add_argument("--build-output",type=Path,help="existing build/build.py output and build-report.json")
    artifact.add_argument("--jar",type=Path,help="explicit reviewed progression JAR; requires --expected-sha")
    p.add_argument("--expected-sha",help="known release SHA256, required with --jar")
    a=p.parse_args()
    lock=json.loads((a.repo/"build/dependencies.lock.json").read_text(encoding="utf-8"))
    libs=[]
    for d in lock["dependencies"]:
        f=(a.deps/d["file"] if a.deps else a.server_root/d["layout"]).resolve()
        require(f.is_file() and sha(f)==d["sha256"],"Locked dependency missing or changed: "+d["file"])
        libs.append(f)
    if a.build_output:
        require(a.expected_sha is None,"build report supplies expected SHA")
        report=json.loads((a.build_output/"build-report.json").read_text(encoding="utf-8"))
        progression=a.build_output/"progression.jar"
        expected=report["modules"]["progression"]["sha256"]
        require(report["modules"]["progression"]["jar"]=="progression.jar","unexpected module")
        require({d["file"]:d["sha256"] for d in report["dependencies"]}=={d["file"]:d["sha256"] for d in lock["dependencies"]},"build report dependency drift")
    else:
        require(a.expected_sha is not None,"--jar requires reviewed --expected-sha")
        progression=a.jar
        expected=a.expected_sha
    progression=progression.resolve()
    require(progression.is_file() and sha(progression)==expected,"progression SHA mismatch")
    suffix=".exe" if os.name=="nt" else ""
    javac=a.jdk.resolve()/"bin"/("javac"+suffix);java=a.jdk.resolve()/"bin"/("java"+suffix)
    require(javac.is_file() and java.is_file(),"JDK25 tools missing")
    version=subprocess.check_output([str(javac),"-version"],text=True,stderr=subprocess.STDOUT).strip()
    require(version.startswith("javac 25."),"requires Java25")
    with tempfile.TemporaryDirectory(prefix="vmc-reward-demo-") as td:
        root=Path(td);classes=root/"classes";state=root/"state";classes.mkdir();state.mkdir()
        cp=lambda *extra:os.pathsep.join(str(x) for x in [*extra,progression,*libs])
        print("VERIFIED_REFERENCE",expected,"DEPENDENCIES",len(libs),flush=True)
        subprocess.run([str(javac),"-encoding","UTF-8","-proc:none","-cp",cp(),"-d",str(classes),str(HERE/"ActivityReuseExample.java")],cwd=root,check=True)
        subprocess.run([str(java),"-ea","-cp",cp(classes),"io.wasteland.progression.ActivityReuseExample",str(HERE/"scenarios.properties"),str(HERE/"templates"),str(state)],cwd=root,check=True)
if __name__=="__main__":main()
