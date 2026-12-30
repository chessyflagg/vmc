#!/usr/bin/env python3
"""Create a NEW fresh-C1 template, never activate or update an existing server."""
import argparse, hashlib, json, re, shutil, sys
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/"ops"))
import dev

def require(ok,msg):
    if not ok:raise SystemExit(msg)
def digest(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def within(a,b):return a==b or b in a.parents
def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--out",type=Path,required=True)
    ap.add_argument("--assets",type=Path,action="append",default=[],help="authorized local flat JAR or Paper layout")
    ap.add_argument("--build-repo-plugin",action="append",default=[],help="stage without this project JAR; quick setup builds it after Paper bootstrap")
    ap.add_argument("--candidate-manifest",type=Path,help="reviewed repo build for own plugins")
    ap.add_argument("--locale-dir",type=Path,help="authorized SlimefunLegacyTranslation resource directory")
    ap.add_argument("--install-artifacts",action="store_true",help="stage all exact reference JARs, no start")
    ap.add_argument("--accept-eula",action="store_true",help="only if you have read and accepted Minecraft EULA")
    ap.add_argument("--offline-auth",action="store_true",help="explicit local sandbox offline authentication; loopback remains")
    a=ap.parse_args()
    out=a.out.resolve();require(not within(out,ROOT) and not within(ROOT,out),"output must be outside source")
    require(not out.exists() or(out.is_dir() and not any(out.iterdir())),"output must be new and empty")
    assets=[p.resolve() for p in a.assets]
    require(all(not within(out,p) and not within(p,out) for p in assets),"output may not overlap asset source")
    profile=json.loads((ROOT/"fresh/profile.json").read_text(encoding="utf-8"))
    require(profile["schema"]==1 and profile["profile"]=="fresh-c1" and profile["status"]=="static-template-candidate","profile schema")
    d,names=dev.manifest()
    files={}
    for row in profile["files"]:
        src=ROOT/row["source"];rel=Path(row["target"])
        require(src.is_file() and not src.is_symlink() and within(src.resolve(),ROOT) and digest(src)==row["sha256"],"source changed: "+row["source"])
        require(not rel.is_absolute() and ".." not in rel.parts and str(rel) not in files,"unsafe/duplicate target")
        require(rel.name not in ("entry-hints.tsv","feedback-private.json","usercache.json","ops.json","whitelist.json")
                and rel.suffix not in (".ledger",".mca",".nbt",".dat",".lock"),"runtime state forbidden")
        files[str(rel)]=src
    jars=[]
    candidates=dev.candidate_jars(a.candidate_manifest)
    locales=[]
    if a.locale_dir:
        loc=a.locale_dir.resolve()
        require(not within(out,loc) and not within(loc,out),"locale source overlaps output")
        for name,checksum in profile["authorized_locale_resources"].items():
            f=loc/name;require(f.is_file() and not f.is_symlink() and digest(f)==checksum,"missing/changed authorized locale resource "+name)
            locales.append(("plugins/SlimefunLegacyTranslation/"+name,f,checksum))
    if a.install_artifacts:
        paper=d["paper"];src=dev.locate(assets,"paper.jar",paper["sha256"])
        missing=[]
        if src:jars.append(("paper.jar",src,paper["sha256"]))
        else:print("Paper will be downloaded from the exact official locked URL.")
        for name in a.build_repo_plugin:require(name in names and names[name]["kind"]=="project-source","can only defer building project plugins")
        for name in dev.order(names,list(names)):
            r=names[name]
            if name in a.build_repo_plugin:continue
            if name in candidates:
                require(r["kind"]=="project-source" and candidates[name]["version"]==r["version"] and candidates[name]["requires"]==set(r["requires"]),"candidate identity mismatch "+name)
                c=candidates[name]
                if r.get("fresh_requires_source_build"):
                    import zipfile
                    with zipfile.ZipFile(c["path"]) as z:
                        require(all("io/wasteland/progression/"+n in z.namelist() for n in ("ResourceWorldService.class","MultiverseResourceAdapter.class","ResourceWorldNativeGuards.class")),"fresh resource module missing; rebuild current source")
                jars.append(("plugins/"+r["file"],c["path"],c["sha256"]));continue
            require(not r.get("fresh_requires_source_build"),"fresh resource module requires current source build: "+name)
            f=dev.locate(assets,r["file"],r["sha256"],"plugins/"+r["file"])
            if not f: missing.append(r["file"]+" ("+r["source"]+")")
            else:
                nm,v,deps=dev.plugin_meta(f);require(nm==name and v==r["version"] and deps==set(r["requires"]),"descriptor drift "+name)
                jars.append(("plugins/"+r["file"],f,r["sha256"]))
        require(not missing,"Missing authorized exact artifacts:\n"+"\n".join(missing))
    out.mkdir(parents=True,exist_ok=True)
    for n,src in files.items():
        dst=out/n;dst.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src,dst)
    for n,src,expected in jars:
        dest=out/n;dest.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src,dest);require(digest(dest)==expected,"artifact copy mismatch")
    if a.install_artifacts and not (out/"paper.jar").is_file():
        dev.paper_download(out/"paper.jar",d["paper"])
        jars.append(("paper.jar",out/"paper.jar",d["paper"]["sha256"]))
    for n,src,expected in locales:
        dest=out/n;dest.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src,dest);require(digest(dest)==expected,"locale copy mismatch")
    if not locales: print("Full Chinese text requires authorized --locale-dir; no private dictionary is bundled.")
    if a.offline_auth:
        f=out/"server.properties";t=f.read_text();f.write_text(t.replace("online-mode=true","online-mode=false"))
    (out/"eula.txt").write_text("# https://aka.ms/MinecraftEULA\neula="+("true" if a.accept_eula else "false")+"\n")
    # Fresh marker limits subsequent initialization to explicitly prepared new roots.
    (out/".VMC-FRESH-ONLY").write_text("VMC-FRESH-C1-STATIC\n")
    (out/"fresh-stage.json").write_text(json.dumps({"status":"STATIC_ONLY_NOT_PLAYABLE","source_profile":digest(ROOT/"fresh/profile.json"),
        "catalog_sha256":profile["reward_sha256"],"season_id":profile["season_id"],"artifacts":[{"path":n,"sha256":h} for n,_,h in jars],
        "activation_flags":profile["activation_flags"],"next":"Scene setup, zero-state season preparation, activation and real play acceptance still required."},indent=2,ensure_ascii=False)+"\n")
    print("FRESH_STATIC_READY",out,len(files),"settings",len(jars),"artifacts; NOT activated, no world or player state copied")
if __name__=="__main__":main()
