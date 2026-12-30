#!/usr/bin/env python3
"""Refresh only a read-only permanent-world report; never trim."""
from pathlib import Path
import argparse, datetime as dt, json, os, subprocess, sys, tempfile
ap=argparse.ArgumentParser(description=__doc__)
ap.add_argument('--root',type=Path,required=True)
ap.add_argument('--world',default='wasteland')
ap.add_argument('--nether-radius',type=int,default=3200)
args=ap.parse_args()
root=args.root.resolve(strict=True)
if not (root/'server.properties').is_file():raise ValueError('not a server root')
meta=root/'.maintenance';meta.mkdir(mode=0o700,parents=True,exist_ok=True);report=meta/'boundary-report.json'
def read(p):
    try:return json.loads(p.read_text())
    except (OSError,ValueError):return {}
now=dt.datetime.now().astimezone()
prior=read(report)
try:last=dt.datetime.fromisoformat(prior.get('reviewed_at',''))
except (ValueError,TypeError):last=None
warning=read(meta/'capacity.json').get('level') in ('warning','urgent') or read(meta/'remote-capacity.json').get('level') in ('warning','upload_paused')
if last and (now.year,now.month)==(last.year,last.month) and (not warning or (now-last).total_seconds()<7*86400):
    print('BOUNDARY_REVIEW_SKIP');sys.exit(0)
p=subprocess.run([sys.executable,'-B',str(Path(__file__).resolve().with_name('boundary_audit.py')),'--root',str(root),'--world',args.world,'--nether-radius',str(args.nether_radius),'--deep'],capture_output=True,text=True,check=True,timeout=120)
d=json.loads(p.stdout);d['reviewed_at']=now.isoformat()
with tempfile.NamedTemporaryFile('w',dir=meta,prefix='.boundary-report-',delete=False,encoding='utf-8') as f:
    json.dump(d,f,ensure_ascii=False,indent=2);f.write('\n');tmp=Path(f.name)
os.replace(tmp,report)
print('BOUNDARY_REVIEW_OK',d.get('border_preflight_generated_and_known_points_fit'),d.get('auto_delete_enabled'))
