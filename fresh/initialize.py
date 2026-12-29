#!/usr/bin/env python3
"""Initialize C1 of the explicitly staged and provisioned fresh world; no legacy player input."""
import argparse, json, os, subprocess, sys, time, tempfile,zipfile
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/"ops"))
import dev

def run(*args):subprocess.run([str(x) for x in args],check=True)
def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--root",required=True,type=Path);p.add_argument("--jdk",type=Path)
    p.add_argument("--port",type=int,default=25565,help="new instance game port, non-QA")
    a=p.parse_args();root=a.root.resolve()
    dev.require(not dev.within(root,ROOT) and not dev.within(ROOT,root),"independent new instance required")
    dev.require((root/".VMC-FRESH-ONLY").read_text().strip()=="VMC-FRESH-C1-STATIC" and
      (root/"fresh-scene.ready").read_text().strip()=="VMC-FRESH-SCENE-READY","fresh scene not provisioned")
    dev.require(1024<=a.port<=65535 and a.port!=25579,"new production port must not be QA port")
    stage=json.loads((root/"fresh-stage.json").read_text());profile=json.loads((ROOT/"fresh/profile.json").read_text())
    dev.require(stage["status"]=="STATIC_ONLY_NOT_PLAYABLE" and stage["source_profile"]==dev.digest(ROOT/"fresh/profile.json"),
        "profile or stage changed; prepare a new fresh instance")
    artifacts={x["path"]:x["sha256"] for x in stage["artifacts"]}
    for path,h in artifacts.items():
        pth=Path(path);dev.require(not pth.is_absolute() and ".." not in pth.parts,"artifact path")
        f=root/pth;dev.require(f.is_file() and not f.is_symlink() and dev.digest(f)==h,"changed staged artifact "+path)
    _,names=dev.manifest();main=root/"plugins"/names["WastelandProgression"]["file"]
    dev.require(main.is_file(),"main plugin missing; use fresh/setup.py or install reviewed candidate")
    bridge=root/"plugins"/names["P3TpaCouponDurableBridge"]["file"]
    with zipfile.ZipFile(main) as z:
        dev.require(b"isProvisionedFreshRoot" in z.read("io/wasteland/progression/season/SeasonPluginGate.class")
                    and b"firstFullTierChapter" in z.read("io/wasteland/progression/season/SeasonLedger.class"),
                    "use updated repository build for fresh port and reward boundary")
    with zipfile.ZipFile(bridge) as z:
        dev.require(b"active approved progression" in z.read("io/wasteland/tpacoupon/TpaCouponDurablePlugin.class"),
                    "use updated repository build for portable TPA bridge")
    dev.require(not (root/"plugins/WastelandProgression/production-season.release").exists(),"new season already activated")
    g=next(x for x in dev.dep_entries() if x["file"].startswith("gson-"))
    gson=root/g["layout"];dev.require(gson.is_file() and dev.digest(gson)==g["sha256"],"scene start did not produce expected Paper Gson")
    # One reviewed local operation; no historical data or repeated release approvals.
    java=dev.java_path(a.jdk);javac=dev.java_path(a.jdk,compiler=True)
    prop=root/"server.properties"
    prop.write_text("\n".join("server-port="+str(a.port) if l.startswith("server-port=") else l for l in prop.read_text().splitlines())+"\n")
    with tempfile.TemporaryDirectory(prefix="vmc-fresh-init-") as td:
        classes=Path(td)
        run(javac,"-proc:none","-encoding","UTF-8","-cp",str(main),"-d",classes,
            ROOT/"fresh/tools/P3PhysicalCatalogPreflight.java",ROOT/"fresh/tools/FreshSeasonBootstrap.java")
        cp=os.pathsep.join(map(str,(classes,main,gson)))
        for action in ("prepare-empty","activate-empty"):
            run(java,"-cp",cp,"io.wasteland.progression.FreshSeasonBootstrap",action,root,profile["reward_sha256"])
    yaml=dev.yaml_module();cfg=root/"plugins/WastelandProgression/config.yml";v=yaml.safe_load(cfg.read_text())
    v.update(profile["activation_flags"]);v["season-production-daily-coupons-start-ms"]=int(time.time()*1000)
    cfg.write_text(yaml.safe_dump(v,allow_unicode=True,sort_keys=False,width=140),encoding="utf-8")
    stage["status"]="C1_INITIALIZED_STARTUP_PENDING";stage["port"]=a.port
    (root/"fresh-stage.json").write_text(json.dumps(stage,indent=2,ensure_ascii=False)+"\n")
    print("FRESH_C1_READY",root,"port",a.port,"run start in this directory, then verify status. No old data transferred.")
if __name__=="__main__":main()
