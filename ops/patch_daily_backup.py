#!/usr/bin/env python3
"""Create (never activate) a pinned candidate daily-backup.py.
The original file contains environment-specific paths; do not commit the generated copy."""
import argparse, hashlib
from pathlib import Path
PIN="6309c1f12a1f5d5d7afe4ccb6de19cc7878f2d881170a1189f204a8fb3d5902b"
def patch(raw):
    if hashlib.sha256(raw).hexdigest()!=PIN:
        raise ValueError("unexpected daily-backup.py baseline; review before adapting patch")
    s=raw.decode("utf-8")
    newline="\r\n" if "\r\n" in s else "\n"
    s=s.replace("\r\n","\n")
    old="os.umask(0o077)"
    if s.count(old)!=1: raise ValueError("import anchor changed")
    s=s.replace(old,old+"\nfrom backup_manifest import targets as backup_targets, verify_archive")
    old=" token='daily-backup:'+str(os.getpid())+'\\n'"
    if s.count(old)!=1: raise ValueError("preflight anchor changed")
    s=s.replace(old," # A missing source dependency must not trigger a needless stop.\n backup_targets(ROOT)\n"+old)
    lo=s.index("  targets=[")
    # Exact baseline pin allows this narrowly scoped block replacement. Preserve stop,
    # archive timeout, digest, cleanup and retention behavior.
    hi=s.index("  run(['/usr/bin/nice'",lo)
    s=s[:lo]+"  targets=backup_targets(ROOT)\n"+s[hi:]
    old="  with tarfile.open(tmp,'r|gz') as t:\n   tops={m.name.split('/')[0] for m in t}\n  assert {'wasteland','plugins','paper.jar','server.properties','data-storage'}<=tops"
    if s.count(old)!=1: raise ValueError("verification anchor changed")
    s=s.replace(old,"  verify_archive(tmp,targets)")
    compile(s,"daily-backup-candidate.py","exec")
    return s.replace("\n",newline).encode("utf-8")
if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--source",type=Path,required=True)
    p.add_argument("--out",type=Path,required=True)
    a=p.parse_args()
    if a.source.resolve()==a.out.resolve() or a.out.exists():
        raise ValueError("output must be a new candidate file")
    out=patch(a.source.read_bytes())
    with a.out.open("xb") as f:f.write(out)
    print("CANDIDATE_SHA256",hashlib.sha256(out).hexdigest())
