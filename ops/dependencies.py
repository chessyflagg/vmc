#!/usr/bin/env python3
"""List, verify and collect pinned artifacts from public publisher URLs or local inputs."""
import argparse, json, shutil, urllib.request, tempfile, zipfile, hashlib
from pathlib import Path
from urllib.parse import urlparse
import dev
ROOT=dev.ROOT

def catalog():
    lock,names=dev.manifest()
    result={r["file"]:dict(r,layout="plugins/"+r["file"]) for r in names.values()}
    result["paper.jar"]=dict(lock["paper"],file="paper.jar",name="Paper",kind="external",layout="paper.jar",download={k:lock["paper"][k] for k in ("url","size")})
    for d in dev.dep_entries():
        row=result.setdefault(d["file"],dict(d,kind="library",name=d["file"]))
        if d["layout"].startswith("libraries/") and not d["layout"].startswith(("libraries/io/papermc/","libraries/net/md-5/")):
            path=d["layout"].removeprefix("libraries/")
            base="https://libraries.minecraft.net/" if path.startswith("com/mojang/") else "https://repo.maven.apache.org/maven2/"
            row.setdefault("download",{"url":base+path})
    for d in dev.jsonfile(ROOT/"dev/patch-inputs.json")["artifacts"]:
        dev.require(dev.valid_name(d["file"]) and dev.valid_sha(d["sha256"]),"invalid patch artifact lock")
        result[d["file"]]=d
    return result,names

def select(scope,catalog,names,progression=False):
    optional=dev.jsonfile(ROOT/"build/optional-plugins.lock.json")
    core={d["file"] for d in dev.jsonfile(ROOT/"build/dependencies.lock.json")["dependencies"]}
    if scope=="server":return {"paper.jar"}|{p["file"] for p in names.values() if p["kind"]!="repo-owned" and not str(p["source"]).startswith("repository ")}
    if scope=="core":return core
    if scope=="patches":
        return {x["file"] for x in dev.jsonfile(ROOT/"dev/patch-inputs.json")["artifacts"]}|set(optional["common_dependencies"])|{names["Slimefun"]["file"]}
    if scope=="all":return select("server",catalog,names)|select("patches",catalog,names)|core|set(optional["common_dependencies"])|{f for m in optional["modules"].values() for f in m["dependencies"]}
    result=set(optional["common_dependencies"])|set(optional["modules"][scope]["dependencies"])
    if scope=="tp-guard" and not progression:result|=core
    return result

def download(row,target):
    info=row["download"]; url=info["url"]; host=urlparse(url).hostname
    if host not in {"cdn.modrinth.com","fill-data.papermc.io","repo.maven.apache.org","libraries.minecraft.net","github.com","release-assets.githubusercontent.com","hangarcdn.papermc.io","repo.onarandombox.com"} or not url.startswith("https://"):
        raise ValueError("publisher URL is not allowed")
    with tempfile.NamedTemporaryFile(dir=target.parent,prefix=".download-",delete=False) as out:
        tmp=Path(out.name)
        try:
            req=urllib.request.Request(url,headers={"User-Agent":dev.UA})
            with urllib.request.urlopen(req,timeout=25) as src:
                if urlparse(src.geturl()).hostname not in {host,"release-assets.githubusercontent.com","objects.githubusercontent.com"}:raise ValueError("unexpected redirect")
                total=0
                while True:
                    buf=src.read(1024*1024)
                    if not buf:break
                    total+=len(buf)
                    if total>info.get("size",100*1024*1024):raise ValueError("size exceeds limit")
                    out.write(buf)
            out.close()
            if ("size" in info and total!=info["size"]) or dev.digest(tmp)!=info.get("archive_sha256",row["sha256"]):raise ValueError("publisher file does not match pinned SHA256/size")
            if "member" in info:
                with zipfile.ZipFile(tmp) as archive:
                    entry=archive.getinfo(info["member"])
                    if entry.file_size!=info["member_size"]:raise ValueError("archive member size mismatch")
                    data=archive.read(entry)
                if hashlib.sha256(data).hexdigest()!=row["sha256"]:raise ValueError("archive member hash mismatch")
                tmp.write_bytes(data)
            if target.exists():raise ValueError("target appeared during download")
            tmp.rename(target)
        finally:
            out.close()
            tmp.unlink(missing_ok=True)

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument("--scope",choices=("server","core","tp-guard","guide-locale","mechanical-locale","patches","all"),default="all")
    p.add_argument("--out",type=Path,help="local artifact directory outside source/server directories")
    p.add_argument("--assets",type=Path,action="append",default=[],help="local authorized inputs; can be a Paper layout")
    p.add_argument("--download",action="store_true",help="download public exact publisher files")
    p.add_argument("--require-all",action="store_true",help="exit nonzero if any selected files are missing")
    p.add_argument("--has-progression",action="store_true",help="TPGuard only: already built Progression API")
    a=p.parse_args();cat,names=catalog();needed=select(a.scope,cat,names,a.has_progression); dev.require(not a.download or a.out,"--download requires --out")
    dest=a.out.resolve() if a.out else None
    if dest:
        dev.require(not dev.within(dest,ROOT) and not dev.within(ROOT,dest),"use an artifact directory outside checkout")
        dev.require(dest.name.lower() not in {"plugins","libraries","world","wasteland"} and not any((d/"server.properties").exists() for d in [dest,*dest.parents]),"do not collect into a game instance")
        dest.mkdir(parents=True,exist_ok=True)
    missing=[]; ready=0
    for n in sorted(needed):
        row=cat[n]; target=dest/n if dest else None
        if target and target.exists():
            if not target.is_file() or target.is_symlink() or dev.digest(target)!=row["sha256"]:raise SystemExit("different existing artifact: "+n)
            print("OK",n);ready+=1;continue
        local=dev.locate([x.resolve() for x in a.assets],n,row["sha256"],row.get("layout"))
        if local:
            if target: shutil.copyfile(local,target)
            print("LOCAL",n);ready+=1;continue
        if target and a.download and row.get("download"):
            try:download(row,target); print("DOWNLOADED",n);ready+=1;continue
            except Exception as exc:print("DOWNLOAD FAILED",n,str(exc))
        print("AVAILABLE" if row.get("download") else "LOCAL REQUIRED",n,"|",row.get("source",""),"| SHA256",row["sha256"])
        missing.append(n)
    print(f"Dependencies: {ready}/{len(needed)} available; {len(missing)} missing")
    if a.require_all and missing:raise SystemExit(1)
if __name__=="__main__":main()
