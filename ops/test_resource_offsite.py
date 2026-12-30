#!/usr/bin/env python3
"""Synthetic fixture + real Restic on a local disposable repository. No B2 credentials/network."""
import json, os, subprocess, tempfile, shutil
from pathlib import Path
import restic_backup as r

STATE = {"schema":1,"world_key":"vmc:resource","world_path":"wasteland/dimensions/vmc/resource",
         "epoch":2,"seed":-12345,"next_reset_at":1950000000,
         "world_uid":"65c04027-6f42-4d03-b8f4-30f47dce4145","state":"OPEN"}
SHA="a"*64
REGEN=STATE["world_path"]
PERSIST={
 "server.properties":b"level-name=wasteland\n",
 "paper.jar":b"synthetic jar",
 "wasteland/level.dat":b"level",
 "wasteland/players/data/player.dat":b"inventory and personal position",
 "wasteland/players/stats/player.json":b"stats",
 "wasteland/players/advancements/player.json":b"advancements",
 "wasteland/dimensions/minecraft/overworld/region/r.0.0.mca":b"main world never excluded",
 "wasteland/dimensions/minecraft/the_nether/region/r.0.0.mca":b"nether",
 "wasteland/dimensions/minecraft/the_end/region/r.0.0.mca":b"end",
 REGEN+"/paper-world.yml":b"world settings",
 REGEN+"/data/minecraft/world_gen_settings.dat":b"generation settings",
 REGEN+"/data/minecraft/world_border.dat":b"border",
 REGEN+"/data/paper/metadata.dat":b"uid",
 "plugins/WastelandProgression/progress.json":b"task ledger",
 "plugins/Slimefun/research.json":b"research",
 "plugins/LandClaimPlugin/claim.json":b"land",
 "data-storage/tasks.json":b"other task data",
 "guide/content/start.html":b"guide",
 REGEN+"-old/region/r.0.0.mca":b"similar sibling not excluded",
 "bluemap/web/maps/overworld/tile":b"main map cache not excluded",
 ".vmc-restore.json":json.dumps({"sha256":SHA}).encode(),
 str(r.RESOURCE_STATE):json.dumps(STATE).encode(),
}
DISCARD={REGEN+"/region/r.0.0.mca":b"region"*200,
         REGEN+"/entities/r.0.0.mca":b"entity"*300,
         REGEN+"/poi/r.0.0.mca":b"poi"*400}
def put(root,name,data):
 p=root/name;p.parent.mkdir(parents=True,exist_ok=True);p.write_bytes(data)
def fixture(root):
 root.mkdir()
 for n,v in PERSIST.items()|DISCARD.items():put(root,n,v)
def main():
 with tempfile.TemporaryDirectory(prefix="vmc-resource-local-test-") as t:
  base=Path(t).resolve()
  stage=base/"instance"
  fixture(stage)
  before=r.stage_logical_bytes(stage)[0]
  plan=r.prepare_offsite(stage,SHA)
  assert plan["profile"]==r.OFFSITE_PROFILE
  assert plan["excluded_bytes"]==sum(map(len,DISCARD.values()))
  assert plan["retained_bytes"]==before-plan["excluded_bytes"]+(stage/r.OFFSITE_MANIFEST).stat().st_size
  assert r.LIMIT==9_000_000_000 and r.SOFT==8_000_000_000 and r.WARN==6_000_000_000
  assert len(plan["exclude_args"])==6 and all(plan["exclude_args"][i]=="--exclude" for i in (0,2,4))
  assert {plan["exclude_args"][i] for i in (1,3,5)}=={str(stage/REGEN/s) for s in ("region","entities","poi")}
  assert all((stage/n).read_bytes()==v for n,v in (PERSIST|DISCARD).items()) # local stage/full cold source untouched
  restic=Path(os.environ.get("RESTIC_TEST_BINARY") or shutil.which("restic") or str(Path.home()/".local/bin/restic"))
  assert restic.is_file()
  pw=base/"test-password";pw.write_text("temporary disposable repo password\n")
  env={"PATH":os.environ["PATH"],"HOME":str(base)}
  def local(*args):
   p=subprocess.run([str(restic),"-r",str(base/"repo"),"--password-file",str(pw),"--no-cache",*map(str,args)],
      capture_output=True,text=True,check=True,env=env)
   return p.stdout
  local("init")
  local("backup",str(stage),*plan["exclude_args"],"--tag","offsite-profile:"+r.OFFSITE_PROFILE)
  local("restore","latest","--target",str(base/"target"),"--verify")
  matches=list((base/"target").rglob(".vmc-restore.json"));assert len(matches)==1
  restored=matches[0].parent
  assert all((restored/n).read_bytes()==v for n,v in PERSIST.items())
  assert not any((restored/n).exists() for n in DISCARD)
  assert r.validate_offsite_restore(restored)["resource"]==STATE
  # No automatic new map/cache exclusion; similarly named siblings remain.
  assert (restored/(REGEN+"-old/region/r.0.0.mca")).exists()
  print("REAL_LOCAL_RESTIC_RESOURCE_EXCLUSION_AND_RESTORE_PASS",plan["excluded_bytes"],"bytes")
  # Missing/closed/invalid states or invalid root: all data kept.
  for case in ("missing","FAILED","wrong_path","missing_metadata","symlink_root"):
   root=base/("fallback-"+case);fixture(root)
   d=dict(STATE)
   if case=="missing":(root/r.RESOURCE_STATE).unlink()
   elif case=="FAILED":d["state"]="FAILED";put(root,str(r.RESOURCE_STATE),json.dumps(d).encode())
   elif case=="wrong_path":d["world_path"]="wasteland/dimensions/minecraft/overworld";put(root,str(r.RESOURCE_STATE),json.dumps(d).encode())
   elif case=="missing_metadata":(root/REGEN/"data/minecraft/world_gen_settings.dat").unlink()
   elif case=="symlink_root":
    src=root/REGEN/"region";new=root/"elsewhere";src.rename(new);src.symlink_to(new,target_is_directory=True)
   q=r.prepare_offsite(root,SHA)
   assert q["profile"]=="full" and not q["exclude_args"] and not (root/r.OFFSITE_MANIFEST).exists(),case
  # Tampered restore metadata is not treated as a complete data set.
  tampered=json.loads((restored/r.OFFSITE_MANIFEST).read_text());tampered["excluded_paths"]=["wasteland/players"]
  put(restored,r.OFFSITE_MANIFEST,json.dumps(tampered).encode())
  try:r.validate_offsite_restore(restored)
  except RuntimeError:pass
  else:raise AssertionError("unsafe exclusion accepted")
  # Prove guard executes before credentials: no need to get a real token.
  root=base/"hold";root.mkdir();(root/".maintenance").mkdir();(root/".maintenance/restic-data-read-hold").touch()
  p=subprocess.run(["python3","-B",str(Path(r.__file__).resolve()),"--root",str(root),
                  "--credentials",str(base/"nonexistent"),"restore","latest","--target",str(base/"never")],
                 capture_output=True,text=True,env=env)
  assert p.returncode!=0 and "data-heavy Restic operations paused" in p.stderr and not (base/"never").exists()
  print("FALLBACK_FAIL_CLOSED_RESTORE_MANIFEST_HOLD_PASS")
if __name__=="__main__":main()
