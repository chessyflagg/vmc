#!/usr/bin/env python3
"""Read-only VMC permanent-world region inventory. No deletion, loading or writes."""
import argparse, collections, datetime, gzip, hashlib, io, json, math, pathlib, re, sqlite3, struct, time, zlib
from pathlib import Path
DIMS={'overworld':12000,'the_nether':2400,'the_end':5000}
ALIASES={'wasteland':'overworld','wasteland_nether':'the_nether','wasteland_the_end':'the_end','world':'overworld','world_nether':'the_nether','world_the_end':'the_end',**{k:k for k in DIMS},**{'minecraft:'+k:k for k in DIMS}}
REGION_RX=re.compile(r'r\.(-?\d+)\.(-?\d+)\.mca$')
KINDS=('region','entities','poi')
BUFFER=512
def nbt(raw):
    """Strict bounded NBT reader supporting all tag types; fail closed."""
    f=io.BytesIO(raw)
    def get(n):
        if n<0 or n>64*1024*1024: raise ValueError('NBT length')
        v=f.read(n)
        if len(v)!=n:raise ValueError('truncated NBT')
        return v
    def num(fmt): return struct.unpack('>'+fmt,get(struct.calcsize(fmt)))[0]
    def string():return get(num('H')).decode('utf-8','replace')
    def read(t,depth=0):
        if depth>96: raise ValueError('NBT nesting')
        if t in range(1,7): return num({1:'b',2:'h',3:'i',4:'q',5:'f',6:'d'}[t])
        if t==8:return string()
        if t==7:return get(num('i'))
        if t in (11,12):
            n=num('i');fmt='i' if t==11 else 'q'
            if not 0<=n<=1_000_000:raise ValueError('NBT array')
            return [num(fmt) for _ in range(n)]
        if t==9:
            k=num('B');n=num('i')
            if not 0<=n<=1_000_000:raise ValueError('NBT list')
            return [read(k,depth+1) for _ in range(n)]
        if t==10:
            d={}
            while (k:=num('B')):
                key=string();d[key]=read(k,depth+1)
            return d
        raise ValueError('unknown NBT tag')
    tag=num('B');string();v=read(tag)
    if tag!=10:raise ValueError('NBT root')
    return v
def load_nbt(path):return nbt(gzip.decompress(path.read_bytes()))
def dim(w):
    if w not in ALIASES:raise ValueError('unknown world key')
    return ALIASES[w]
def region_bounds(rx,rz):return [rx*512,rx*512+511,rz*512,rz*512+511]
def outside(rect,r):return rect[0]>=r or rect[1]<-r or rect[2]>=r or rect[3]<-r
def inside(rect,r):return rect[0]>=-r and rect[1]<r and rect[2]>=-r and rect[3]<r
def overlap(a,b):return a[0]<=b[1] and a[1]>=b[0] and a[2]<=b[3] and a[3]>=b[2]
def header(p):
    if p.is_symlink() or not p.is_file():raise ValueError('nonregular region file')
    fstat=p.stat()
    with p.open('rb') as f: raw=f.read(8192)
    if len(raw)!=8192:raise ValueError('region header short')
    entries=[]
    for i in range(1024):
        e=int.from_bytes(raw[4*i:4*i+4],'big');off=e>>8;sectors=e&255
        if not e:continue
        if off<2 or not sectors or (off+sectors)*4096>((fstat.st_size+4095)//4096)*4096 or off*4096+5>fstat.st_size:raise ValueError('invalid region sector')
        ts=int.from_bytes(raw[4096+4*i:4100+4*i],'big')
        entries.append((i,off,sectors,ts))
    used=[]
    for _,off,n,_ in entries:used.extend(range(off,off+n))
    if len(used)!=len(set(used)):raise ValueError('overlap region sectors')
    return entries, fstat.st_blocks*512, hashlib.sha256(raw).hexdigest()
def chunk(p,entry):
    _,off,sectors,_=entry
    with p.open('rb') as f:
        f.seek(off*4096);n=struct.unpack('>I',f.read(4))[0];t=f.read(1)[0]
        if not 1<=n<=sectors*4096-4 or t&128:raise ValueError('external or invalid chunk payload')
        data=f.read(n-1)
    if len(data)!=n-1:raise ValueError('short chunk payload')
    if t in (1,2):
        ob=zlib.decompressobj(31 if t==1 else 15)
        raw=ob.decompress(data,64*1024*1024)
        if ob.unconsumed_tail or not ob.eof:raise ValueError('oversized/truncated compressed NBT')
    elif t==3:raw=data
    else:raise ValueError('unsupported compression')
    return nbt(raw)
def walk(obj):
    if isinstance(obj,dict):
        yield obj
        for v in obj.values():yield from walk(v)
    elif isinstance(obj,list):
        for v in obj:
            if isinstance(v,(dict,list)):yield from walk(v)
def protect(root,world):
    boxes=collections.defaultdict(list);unknown=[];stats=collections.Counter()
    def add(src,w,x,z,r=0):
        d=dim(w);x=float(x);z=float(z);r=float(r)
        if not all(map(math.isfinite,(x,z,r))) or r<0:raise ValueError('invalid coordinate')
        boxes[d].append((src,[math.floor(x-r),math.floor(x+r),math.floor(z-r),math.floor(z+r)]));stats[src]+=1
    def get_ro(p):
        if not p.is_file() or p.is_symlink():raise ValueError('missing database')
        for suffix in ('-wal','-journal','-shm'):
            q=Path(str(p)+suffix)
            if q.exists() and q.stat().st_size:raise ValueError('database journal active')
        return sqlite3.connect(p.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
    def batch(src,fn):
        try:fn()
        except Exception as e:unknown.append(f'{src}: {type(e).__name__}')
    def player():
        files=list((world/'players/data').glob('*.dat'))
        if not files:raise ValueError('player data absent')
        for p in files:
            if p.is_symlink():raise ValueError('player symlink')
            d=load_nbt(p);pos=d['Pos'];add('player_last_position',d['Dimension'],pos[0],pos[2],1)
            if 'SpawnX' in d or 'SpawnZ' in d:
                add('player_respawn',d.get('SpawnDimension','minecraft:overworld'),d['SpawnX'],d['SpawnZ'],1)
            for key in ('respawn','Respawn'):
                v=d.get(key)
                if isinstance(v,dict):
                    pos=v.get('pos') or v.get('Pos')
                    w=v.get('dimension') or v.get('Dimension')
                    if isinstance(pos,list) and len(pos)>=3 and w:add('player_respawn',w,pos[0],pos[2],1)
                    else:unknown.append('unparsed player respawn')
    def claim():
        with get_ro(root/'plugins/LandClaimPlugin/PlayerData/database.db') as c:
            for (key,) in c.execute('SELECT chunk_id FROM lc_claimed_chunks'):
                w,x,z=key.rsplit(':',2);add('claim',w,int(x)*16+7.5,int(z)*16+7.5,7.5)
            for w,x,z in c.execute('SELECT world,x,z FROM lc_warps'):add('warp',w,x,z,1)
    def home():
        with get_ro(root/'plugins/TPHandler/tphandler.db') as c:
            for w,x,z in c.execute('SELECT world,x,z FROM player_homes'):add('home',w,x,z,1)
    def sites():
        w=root/'plugins/WastelandProgression/p3-season'
        for s in (w/'site-bindings.lines').read_text().splitlines():
            if not s.strip():continue
            key,loc,*_=s.split('|');d,x,y,z=loc.split(',');add('task_site',d,x,z,16)
        for s in (w/'routes.lines').read_text().splitlines():
            if not s.strip():continue
            key,pts,bounds,*_=s.split('|')
            for q in pts.split(';'):
                x,y,z,r=q.split(',');add('task_route','wasteland',x,z,r)
            x0,x1,z0,z1,*_=map(float,bounds.split(','))
            add('route_bounds','wasteland',(x0+x1)/2,(z0+z1)/2,max(x1-x0,z1-z0)/2)
    def yaml_configs():
        import yaml
        rf=root/'plugins/WastelandProgression/regions.yml'
        obj=yaml.safe_load(rf.read_text())
        for d in obj['regions'].values():
            v=d['bounds'];x,y,z=v['center']
            r=max(float(v.get(k,0)) for k in ('active_radius','safe_radius','discover_radius'))
            add('region_bounds',v.get('world',obj.get('world')),x,z,r)
            for x,z in v.get('protected_core_chunks',[]):add('region_core',v.get('world',obj.get('world')),int(x)*16+7.5,int(z)*16+7.5,7.5)
        obj=yaml.safe_load((root/'plugins/FancyNpcs/npcs.yml').read_text())
        found=0
        for v in walk(obj):
            if 'world' in v and 'x' in v and 'z' in v:add('npc',v['world'],v['x'],v['z'],2);found+=1
        if not found:raise ValueError('no npc locations recognized')
    for src,fn in [('players',player),('claims_warps',claim),('homes',home),('task_sites_routes',sites),('regions_npcs',yaml_configs)]:batch(src,fn)
    # Do not equate unclaimed/unvisited chunks with unused terrain. This deployment
    # has more persistent state than the sources above; no auto-delete token is made.
    unknown.append('manual_review_required: spawn/bed variants, forced chunks, plugin machine/teleport and future task bindings, unlabeled construction')
    return boxes,dict(stats),unknown
def audit(root,world_name='wasteland',deep=False,nether_radius=3200):
    if not 1<=nether_radius<=29999984:raise ValueError('invalid Nether radius')
    radii=dict(DIMS,the_nether=nether_radius)
    root=root.resolve(strict=True);world=(root/world_name)
    if world.parent!=root or world.resolve()!=world or not world.is_dir():raise ValueError('world path outside expected root')
    boxes,counts,unknown=protect(root,world)
    report={'checked_at':datetime.datetime.now().astimezone().isoformat(),'mode':'READ_ONLY_NO_DELETE','world':world_name,'buffer_blocks':BUFFER,'deep_portal_scan':deep,'protection_counts':counts,'unknown_protection':unknown,'dimensions':{}}
    for d,r in radii.items():
        base=world/'dimensions/minecraft'/d
        if not base.is_dir() or base.resolve()!=base:raise ValueError('missing/linked dimension')
        border=load_nbt(base/'data/minecraft/world_border.dat')['data']
        b={k:border[k] for k in ('center_x','center_z','size','lerp_target','lerp_time')}
        info={'planned_radius':r,'actual_border':b,'files':0,'allocated_bytes':0,'chunks':{},'outside_chunks':{},'edge_chunks':{},'bounds':None,'errors':[],'candidates':[],'protected_outside':{},'portal_count':0,'portal_outside_projection':0}
        for src,rect in boxes[d]:
            if not inside(rect,r):info['protected_outside'][src]=info['protected_outside'].get(src,0)+1
        cells=collections.defaultdict(dict)
        for kind in KINDS:
            folder=base/kind
            if not folder.exists():continue
            if folder.resolve()!=folder:raise ValueError('linked region directory')
            for p in sorted(folder.iterdir()):
                if p.name.endswith('.mcc'):
                    info['errors'].append(f'{kind}: external chunk exists');continue
                m=REGION_RX.fullmatch(p.name)
                if not m:
                    info['errors'].append(f'{kind}: unknown file suffix');continue
                rx,rz=map(int,m.groups())
                try: entries,alloc,h=header(p)
                except Exception as e:
                    info['errors'].append(f'{kind}/{p.name}: {type(e).__name__}');continue
                cells[(rx,rz)][kind]=(p,entries,alloc,h)
                info['files']+=1;info['allocated_bytes']+=alloc
                for e in entries:
                    i=e[0];x=(rx*32+i%32)*16;z=(rz*32+i//32)*16;rect=[x,x+15,z,z+15]
                    info['chunks'][kind]=info['chunks'].get(kind,0)+1
                    if not inside(rect,r):info['outside_chunks'][kind]=info['outside_chunks'].get(kind,0)+1
                    if not inside(rect,r-BUFFER):info['edge_chunks'][kind]=info['edge_chunks'].get(kind,0)+1
                    if kind=='region':
                        bb=info['bounds'];info['bounds']=rect if bb is None else [min(bb[0],rect[0]),max(bb[1],rect[1]),min(bb[2],rect[2]),max(bb[3],rect[3])]
                    if deep and kind=='poi' and d in ('the_nether','overworld'):
                        try:
                            for v in walk(chunk(p,e)):
                                if v.get('type')=='minecraft:nether_portal':
                                    pos=v.get('pos')
                                    if not isinstance(pos,list) or len(pos)!=3:raise ValueError('portal pos format')
                                    info['portal_count']+=1
                                    scale=8 if d=='the_nether' else 1/8
                                    other=radii['overworld' if d=='the_nether' else 'the_nether']
                                    if max(abs(pos[0]*scale),abs(pos[2]*scale))>=other:info['portal_outside_projection']+=1
                        except Exception as e:
                            info['errors'].append(f'{kind}/{p.name}: unreadable portal metadata');break
        for (rx,rz),triplet in sorted(cells.items()):
            rect=region_bounds(rx,rz)
            if not outside(rect,r+BUFFER):continue
            reasons=['manual approval required','unknown protected sources','no verified destructive compatibility','no rollback-verified cold copy']
            if b['center_x'] or b['center_z'] or b['size']!=r*2 or b['lerp_time']:reasons.append('planned border not active')
            if any(overlap(rect,q) for _,q in boxes[d]):reasons.append('protected location conflict')
            if any(triplet[k][1] for k in ('entities','poi') if k in triplet):reasons.append('entity/POI data present')
            if 'region' not in triplet:reasons.append('no terrain region')
            elif deep:
                p,entries,*_=triplet['region']
                for e in entries:
                    try:
                        v=chunk(p,e)
                        if v.get('InhabitedTime')!=0 or v.get('block_entities') or v.get('TileEntities'):
                            reasons.append('used or block entity data');break
                    except Exception:reasons.append('unknown chunk content');break
                else:reasons.append('uninhabited metadata is not proof of no construction')
            else:reasons.append('unverified inhabited time/content')
            info['candidates'].append({'region':[rx,rz],'allocated_bytes':sum(v[2] for v in triplet.values()),'header_sha256':{k:v[3] for k,v in triplet.items()},'status':'SKIP','reasons':reasons})
        info['candidate_bytes_upper_bound']=sum(v['allocated_bytes'] for v in info['candidates'])
        info['outside_confirmed_deletable_bytes']=0
        report['dimensions'][d]=info
    report['border_preflight_generated_and_known_points_fit']=not any(not x.startswith('manual_review_required:') for x in unknown) and all(not v['outside_chunks'] and not v['protected_outside'] and not v['errors'] and not v['portal_outside_projection'] for v in report['dimensions'].values())
    report['auto_delete_enabled']=False
    return report
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--root',type=Path,required=True);p.add_argument('--world',default='wasteland');p.add_argument('--deep',action='store_true');p.add_argument('--nether-radius',type=int,default=3200)
    a=p.parse_args();print(json.dumps(audit(a.root,a.world,a.deep,a.nether_radius),ensure_ascii=False,indent=2))
