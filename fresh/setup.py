#!/usr/bin/env python3
"""One-command fresh C1 setup; no existing instance or player data is copied."""
import argparse, json, shutil, subprocess, sys, tempfile,zipfile
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/"ops"))
import dev
CORE={"WastelandProgression":"progression.jar","P3TpaCouponDurableBridge":"tpa-bridge.jar"}
EXTRAS={"WastelandTPGuard":"tp-guard","WastelandGuideLocale":"guide-locale","WastelandMechanicalLocale":"mechanical-locale"}

def call(name,*args):subprocess.run([sys.executable,"-B",str(ROOT/name),*map(str,args)],check=True)
def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--out",required=True,type=Path);p.add_argument("--assets",action="append",required=True,type=Path)
    p.add_argument("--jdk",type=Path,required=True);p.add_argument("--locale-dir",type=Path)
    p.add_argument("--candidate-manifest",type=Path)
    res=p.add_mutually_exclusive_group();res.add_argument("--resource-jars",type=Path);res.add_argument("--private-resources",type=Path)
    p.add_argument("--port",type=int,default=25565);p.add_argument("--scene-port",type=int,default=25591)
    p.add_argument("--heap-mib",type=int,default=2048);p.add_argument("--offline-auth",action="store_true")
    p.add_argument("--accept-eula",action="store_true",help="read/accept Minecraft EULA before creating/running new world")
    a=p.parse_args();root=a.out.resolve()
    dev.require(a.accept_eula,"Read https://aka.ms/MinecraftEULA before using --accept-eula")
    dev.java_path(a.jdk,compiler=True)
    _,names=dev.manifest();candidate=dev.candidate_jars(a.candidate_manifest)
    # Reuse approved build output when supplied, otherwise build repository-owned components on the fresh host.
    core_ready=all(n in candidate for n in CORE)
    if core_ready:
        with zipfile.ZipFile(candidate["WastelandProgression"]["path"]) as z:
            core_ready=b"isProvisionedFreshRoot" in z.read("io/wasteland/progression/season/SeasonPluginGate.class") and b"firstFullTierChapter" in z.read("io/wasteland/progression/season/SeasonLedger.class") and all("io/wasteland/progression/"+n in z.namelist() for n in ("ResourceWorldService.class","MultiverseResourceAdapter.class","ResourceWorldNativeGuards.class"))
        with zipfile.ZipFile(candidate["P3TpaCouponDurableBridge"]["path"]) as z:
            core_ready=core_ready and b"active approved progression" in z.read("io/wasteland/tpacoupon/TpaCouponDurablePlugin.class")
    tobuild=[] if core_ready else list(CORE)
    for name,mod in EXTRAS.items():
        r=names[name]
        if name not in candidate and not dev.locate([p.resolve() for p in a.assets],r["file"],r["sha256"],"plugins/"+r["file"]):
            tobuild.append(name)
            if mod!="tp-guard":dev.require(a.resource_jars or a.private_resources,
                "Full locale plugin needs authorized --resource-jars or --private-resources, or provide its reviewed built JAR")
    args=["--out",root,"--install-artifacts","--accept-eula"]
    for path in a.assets:args.extend(("--assets",path))
    for name in tobuild:args.extend(("--build-repo-plugin",name))
    if a.locale_dir:args.extend(("--locale-dir",a.locale_dir))
    if a.candidate_manifest:args.extend(("--candidate-manifest",a.candidate_manifest))
    if a.offline_auth:args.append("--offline-auth")
    call("fresh/prepare.py",*args)
    call("fresh/scene.py","--root",root,"--jdk",a.jdk,"--port",a.scene_port,"--heap-mib",a.heap_mib,"--apply")
    manifest=root/"fresh-stage.json";stage=json.loads(manifest.read_text())
    def install(name,jar):
        item=names[name];nm,version,req=dev.plugin_meta(jar)
        dev.require(nm==name and version==item["version"] and req==set(item["requires"]),"built plugin identity changed")
        f=root/"plugins"/item["file"]
        dev.require(not f.exists(),"refusing to overwrite staged plugin "+name)
        shutil.copyfile(jar,f)
        stage["artifacts"].append({"path":f.relative_to(root).as_posix(),"sha256":dev.digest(f)})
    if tobuild:
        with tempfile.TemporaryDirectory(prefix="vmc-fresh-build-") as td:
            path=Path(td)
            if any(n in tobuild for n in CORE):
                call("build/build.py","--jdk",a.jdk,"--server-root",root,"--out",path/"core","--verify")
                for n,f in CORE.items():install(n,path/"core"/f)
            mods=[EXTRAS[n] for n in tobuild if n in EXTRAS]
            if mods:
                progression=root/"plugins"/names["WastelandProgression"]["file"]
                args=["--jdk",a.jdk,"--server-root",root,"--out",path/"extras","--progression-jar",progression,"--modules",*mods,"--verify"]
                if a.resource_jars:args.extend(("--resource-jars",a.resource_jars))
                if a.private_resources:args.extend(("--private-resources",a.private_resources))
                call("build/build-extras.py",*args)
                for n,mod in EXTRAS.items():
                    if n in tobuild:install(n,path/"extras"/(mod+".jar"))
        manifest.write_text(json.dumps(stage,indent=2,ensure_ascii=False)+"\n")
    call("fresh/initialize.py","--root",root,"--jdk",a.jdk,"--port",a.port)
    print("INITIALIZED. Start Paper from",root,"and verify /wq status. Default localhost; configure network/auth separately.")
if __name__=="__main__":main()
