#!/usr/bin/env python3
"""Exercise the real local cold archive and sync entry with an in-memory repo; no remote calls."""
import tempfile,json,os,shutil
from pathlib import Path
import backup
import restic_backup as r
from test_resource_offsite import fixture,DISCARD

class Fake:
 def __init__(self):
  self.calls=[];self.snap=None
 def snapshots(self,*args):
  return [self.snap] if self.snap else []
 def run(self,*args,**kwargs):
  self.calls.append(args)
  assert args[0]=="backup",args
  stage=Path(args[1])
  assert all((stage/p).exists() for p in DISCARD)
  assert (stage/r.OFFSITE_MANIFEST).is_file()
  self.snap={"id":"e"*64,"tags":[args[i+1] for i,n in enumerate(args) if n=="--tag"]}
  return "simulated success"
def main():
 with tempfile.TemporaryDirectory(prefix="vmc-resource-sync-policy-") as t:
  base=Path(t);root=base/"cold";fixture(root)
  (root/".vmc-restore.json").unlink() # reserved path is added by restoration, not the live source
  (root/"backup-config.json").write_text(json.dumps({"profile":"instance","keep":1}))
  s=backup.settings(root)
  archive=backup.make_archive(s,"manual");archive_sha=backup.expected(archive)
  assert backup.verified(archive)
  # This uses the genuine full archive, extraction, budget check, payload plan and sync paths.
  meta=root/".maintenance";meta.mkdir()
  work=base/"work";work.mkdir()
  stage=work/"instance"
  r.storage_review=lambda remote,meta:{"remote_bytes":1_660_000_000}
  fake=Fake()
  r.sync(s,fake,stage,meta,upload_only=True)
  assert len(fake.calls)==1 and "--exclude" in fake.calls[0]
  assert "archive-sha256:"+archive_sha in fake.snap["tags"]
  assert "offsite-profile:"+r.OFFSITE_PROFILE in fake.snap["tags"]
  assert not stage.exists() and backup.verified(archive)
  status=json.loads((meta/"remote-status.json").read_text())
  assert status["status"]=="success" and status["resource_rebuild_required"] is True
  r.sync(s,fake,stage,meta,upload_only=True)
  assert len(fake.calls)==1 # previous archive tag still suppresses duplicate uploads
  # Legacy FULL marker must never be written for this subset policy.
  try:r.sync(s,Fake(),stage,meta,initial_verify=True)
  except ValueError as e:assert "cannot attest a full terrain restore" in str(e)
  else:raise AssertionError("subset falsely granted full verification")
  assert not (meta/"restic-restore-verified.json").exists() and not stage.exists()
  assert backup.verified(archive)
  # 8GB blocks new data under the same upload-only policy.
  r.storage_review=lambda remote,meta:{"remote_bytes":8_000_000_000}
  f=Fake()
  try:r.sync(s,f,stage,meta,upload_only=True)
  except ValueError as e:assert "threshold" in str(e)
  else:raise AssertionError("soft threshold failed")
  assert not f.calls and backup.verified(archive)
  r.storage_review=lambda remote,meta:{"remote_bytes":7_900_000_000}
  original=r.prepare_offsite
  def over_budget(stage,sha):
   plan=original(stage,sha)
   assert plan["excluded_bytes"]>0
   plan["retained_bytes"]=1_000_000_001 # simulate a large retained payload, without creating GB-size fixtures
   return plan
  r.prepare_offsite=over_budget
  f=Fake()
  try:r.sync(s,f,stage,meta,upload_only=True)
  except ValueError as e:assert "budget guard" in str(e)
  else:raise AssertionError("hard quota estimate not enforced")
  assert not f.calls and not stage.exists() and backup.verified(archive)
  print("REAL_COLD_ARCHIVE_SYNC_ENTRY_FULL_LOCAL_DEDUP_SUBSET_MARKER_8_9GB_LIMIT_PASS")
if __name__=="__main__":main()
