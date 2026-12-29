#!/usr/bin/env python3
"""Small round-trip fixtures; does not touch a real game instance."""
import io,json,subprocess,sys,tarfile,tempfile,time
from pathlib import Path
import backup

def invoke(*args,ok=True):
    q=subprocess.run([sys.executable,"-B",str(Path(__file__).with_name("backup.py")),*map(str,args)],capture_output=True,text=True)
    assert (q.returncode==0)==ok,(args,q.returncode,q.stdout,q.stderr)
    return q.stdout

def main():
    with tempfile.TemporaryDirectory(prefix="vmc-backup-test-") as t:
        base=Path(t);root=base/"source";root.mkdir();(root/"wasteland/playerdata").mkdir(parents=True);(root/"wasteland/level.dat").write_bytes(b"synthetic level");(root/"wasteland/playerdata/test.dat").write_bytes(b"synthetic progress")
        (root/"plugins/Test").mkdir(parents=True);(root/"plugins/Test/config.yml").write_text("sample: true\n");(root/"paper.jar").write_bytes(b"synthetic jar");(root/"server.properties").write_text("level-name=wasteland\nserver-port=49171\nserver-ip=127.0.0.1\n");(root/"notes.txt").write_text("synthetic config\n")
        cfg=root/"backup-config.json";cfg.write_text(json.dumps({"root":".","backup_dir":"../archive-store","profile":"instance","min_free_gib":0,"keep":2,"mode":"offline","extra_paths":["notes.txt"]}))
        invoke("--config",cfg,"create","--stopped");s=backup.settings(config=cfg);p=backup.listed(s.backup_dir)[0];assert p.name in invoke("--config",cfg,"list")
        d=json.loads(invoke("verify",p));assert d["checksum_matched"] and d["files"]>=5
        dst=base/"restored";assert "RESTORE_OK" in invoke("restore",p,"--target",dst);assert (dst/"wasteland/playerdata/test.dat").read_bytes()==b"synthetic progress" and (dst/"notes.txt").read_bytes()==(root/"notes.txt").read_bytes();assert "not started" in (dst/".vmc-restore.json").read_text()
        invoke("restore",p,"--target",dst,ok=False)
        bad=base/"bad.tar.gz";bad.write_bytes(p.read_bytes()+b"corrupt");backup.sidecar(bad).write_text(backup.digest(p));invoke("restore",bad,"--target",base/"bad-out",ok=False);assert not (base/"bad-out").exists()
        evil=base/"evil.tar.gz"
        with tarfile.open(evil,"w:gz") as a:
            m=tarfile.TarInfo("../outside");m.size=1;a.addfile(m,io.BytesIO(b"x"))
        backup.sidecar(evil).write_text(backup.digest(evil));invoke("restore",evil,"--target",base/"evil-out",ok=False);assert not (base/"outside").exists() and not (base/"evil-out").exists()
        assert "5 4,5,6,7 * * *" in invoke("--config",cfg,"schedule")
        for k in ("auto-20261201-000000.tar.gz","auto-20261202-000000.tar.gz"):
            f=s.backup_dir/k;f.write_bytes(b"sample");backup.sidecar(f).write_text(backup.digest(f))
        assert len(backup.rotate(s.backup_dir,2))==2 and len(backup.listed(s.backup_dir))==2
    print("BACKUP_RESTORE_ROUNDTRIP_PASS")
if __name__=="__main__":main()
