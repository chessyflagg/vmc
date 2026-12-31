"""Narrow, pinned xApocalypse 1.8.0-volcano nameplate overlay. No instruction or enum changes."""
import argparse,hashlib,struct,zipfile,json
from pathlib import Path
BASE='2635c001f6058a2617b71aad6dfe1b3117050219f53a83824c9e02a15ba72b0a'
CLASS='com/deleted/xapocalypse/xApocalypseUtils.class'
# Exact CONSTANT_String indices used by getZombieDisplayName in the reviewed JAR.
NAMES={
524:('Zombie','§8感染者'),526:(' Swarmer','§7感染者'),528:(' Miner','§6掘地感染者'),
530:(' Nurse','§d医疗感染者'),532:(' Runner','§b疾行感染者'),534:(' Spitter','§a吐酸感染者'),
536:(' Psychopath','§c狂暴感染者'),538:(' Scorched','§6灼烧感染者'),540:(' Tank','§6重甲感染者'),
542:(' Veteran','§e老兵感染者'),544:(' Webber','§8织网感染者'),546:(' Burster','§c爆裂感染者'),
548:(' Frost','§b寒霜感染者'),550:('Zombie','§7感染者')}
def parse(b):
 assert b[:4]==b'\xca\xfe\xba\xbe'
 n=struct.unpack_from('>H',b,8)[0];i=10;k=1;pool={}
 while k<n:
  start=i;tag=b[i];i+=1
  if tag==1:
   ln=struct.unpack_from('>H',b,i)[0];i+=2;value=b[i:i+ln];i+=ln
  elif tag in (3,4,9,10,11,12,17,18):value=b[i:i+4];i+=4
  elif tag in (5,6):value=b[i:i+8];i+=8
  elif tag in (7,8,16,19,20):value=b[i:i+2];i+=2
  elif tag==15:value=b[i:i+3];i+=3
  else:raise ValueError(tag)
  pool[k]=(tag,value,start,i)
  k+=2 if tag in (5,6) else 1
 return pool,i
def overlay(b):
 pool,end=parse(b);sub={}
 for idx,(suffix,cn) in NAMES.items():
  tag,v,_,_=pool[idx];assert tag==8
  key=struct.unpack('>H',v)[0];t,s,a,z=pool[key]
  assert t==1 and s.endswith(suffix.encode()) and s.startswith('§'.encode()) and key not in sub,(idx,s)
  # No other CONSTANT_String refers to this UTF8 entry.
  assert sum(t==8 and v==struct.pack('>H',key) for t,v,_,_ in pool.values())==1
  sub[key]=cn.encode('utf-8')
 out=bytearray(b[:10])
 for k,(tag,v,a,z) in pool.items():
  if k in sub:out.extend(b'\x01'+struct.pack('>H',len(sub[k]))+sub[k])
  else:out.extend(b[a:z])
 out.extend(b[end:]);new,newend=parse(out)
 assert b[end:]==out[newend:] and set(new)==set(pool)
 assert {k for k in pool if pool[k][:2]!=new[k][:2]}==set(sub)
 return bytes(out)
def main():
 a=argparse.ArgumentParser();a.add_argument('base',type=Path);a.add_argument('out',type=Path);a=a.parse_args()
 assert hashlib.sha256(a.base.read_bytes()).hexdigest()==BASE and not a.out.exists()
 with zipfile.ZipFile(a.base) as z,zipfile.ZipFile(a.out,'w') as w:
  assert not any(n.upper().startswith('META-INF/') and n.upper().endswith(('.SF','.RSA','.DSA','.EC')) for n in z.namelist())
  assert CLASS in z.namelist()
  for e in z.infolist():w.writestr(e,overlay(z.read(e.filename)) if e.filename==CLASS else z.read(e.filename))
 with zipfile.ZipFile(a.base) as z,zipfile.ZipFile(a.out) as w:
  assert z.namelist()==w.namelist() and w.testzip() is None
  assert {n for n in z.namelist() if z.read(n)!=w.read(n)}=={CLASS}
 print('NAME_ONLY_PATCH',len(NAMES), 'name constants; bytecode unchanged',hashlib.sha256(a.out.read_bytes()).hexdigest())
if __name__=='__main__':main()
