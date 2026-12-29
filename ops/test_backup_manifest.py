#!/usr/bin/env python3
"""Synthetic isolated archive/restore check. No access to live filesystem or services."""
from pathlib import Path
import tempfile, subprocess, tarfile, hashlib, shutil
from backup_manifest import *

def reject(fn, kind, marker):
    try:fn()
    except kind as e:assert marker in str(e),str(e)
    else:raise AssertionError("invalid input accepted: "+marker)

def main():
    with tempfile.TemporaryDirectory() as td:
        base=Path(td); root=base/"root"; root.mkdir()
        for n in REQUIRED:
            p=root/n
            if n in DIRS:p.mkdir(parents=True,exist_ok=True)
            else:
                p.parent.mkdir(parents=True,exist_ok=True)
                p.write_text("# synthetic\n" if p.suffix==".py" else "synthetic "+n+"\n")
        script=root/"guide/build.py"; script.write_text("from p4_policy_projection import project\n")
        projection=root/"guide/p4_policy_projection.py"
        projection.write_text("def project(*args): return True\n")
        selected=targets(root);assert "guide/p4_policy_projection.py" in selected
        assert "guide/content" in selected and "guide/content/tech.tsv" not in selected
        archive=base/"backup.tar.gz"
        with tarfile.open(archive,"w:gz") as t:
            for n in selected:t.add(root/n,arcname=n)
        verified_count=verify_archive(archive,selected)
        # Restore only the intended synthetic file; no archive-wide extract.
        dest=base/"restored-projection.py"
        with tarfile.open(archive,"r:gz") as t:
            with t.extractfile("guide/p4_policy_projection.py") as f:dest.write_bytes(f.read())
        assert hashlib.sha256(dest.read_bytes()).digest()==hashlib.sha256(projection.read_bytes()).digest()
        missing=base/"missing.tar.gz"
        with tarfile.open(missing,"w:gz") as t:
            for n in selected:
                if n!="guide/p4_policy_projection.py":t.add(root/n,arcname=n)
        reject(lambda:verify_archive(missing,selected),ValueError,"guide/p4_policy_projection.py")
        projection.unlink()
        reject(lambda:targets(root),FileNotFoundError,"guide/p4_policy_projection.py")
        projection.write_text("def project(*args): return True\n")
        extra=root/"guide/new_projection.py";extra.write_text("# synthetic\n")
        script.write_text("from new_projection import project\n")
        reject(lambda:targets(root),ValueError,"new_projection absent")
        script.write_text("# synthetic\n")
        print("BACKUP_MANIFEST_PASS",verified_count,"metadata entries; missing source/omitted member/local-import drift refused; file restored and SHA256 matched")
if __name__=="__main__":main()
