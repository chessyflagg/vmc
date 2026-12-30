#!/usr/bin/env python3
"""Apply our reviewed display-only SlimeTinker overlay to an authorized local locale file."""
from pathlib import Path
import argparse,hashlib,json,re
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--english',type=Path,required=True)
p.add_argument('--locale',type=Path,required=True)
p.add_argument('--out',type=Path,required=True)
a=p.parse_args()
d=Path(__file__).resolve().parent
overlay=json.loads((d/'tinker-display-overlay.json').read_text())
en=json.loads(a.english.read_text()); zh=json.loads(a.locale.read_text())
assert overlay['schema']==1 and overlay['plugin']=='SlimeTinker'
assert a.out.resolve()!=a.locale.resolve() and a.out.resolve()!=a.english.resolve() and not a.out.exists()
token=re.compile(r'[0-9]+(?:[.,][0-9]+)*|%|\{[^}]+\}|%[A-Za-z_]+%')
for k,v in overlay['entries'].items():
 assert k in zh and k in en,k
 assert hashlib.sha256(json.dumps(en[k],sort_keys=True,ensure_ascii=False,separators=(',',':')).encode()).hexdigest()==v['source_sha256'],f'Source changed: {k}; review before applying'
 new=v['translation'];old=en[k]['lore']
 assert len(old)==len(new['lore'])==len(zh[k]['lore']),k
 assert all(bool(x.strip())==bool(y.strip()) and token.findall(x)==token.findall(y) for x,y in zip(old,new['lore'])),k
 zh[k]=new
with a.out.open('x',encoding='utf-8') as f:json.dump(zh,f,ensure_ascii=False,indent=2);f.write('\n')
print('TINKER_DISPLAY_OVERLAY_OK',len(overlay['entries']))
