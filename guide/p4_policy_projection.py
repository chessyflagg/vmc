"""Read-only P4 chapter projection: never display unbound revision data in an opened chapter."""
import copy, hashlib, json

_ENCH={"efficiency":"效率","unbreaking":"耐久","protection":"保护","sharpness":"锋利","quick_charge":"快速装填","piercing":"穿透","feather_falling":"摔落缓冲","frost_walker":"冰霜行者","respiration":"水下呼吸","aqua_affinity":"水下速掘","projectile_protection":"弹射物保护","fortune":"时运"}
def _digest(raw):return hashlib.sha256(raw).hexdigest()
def project(plan,status,base_raw,rev_raw=None,midgame_raw=None,scarcity_raw=None):
    base_sha=_digest(base_raw);catalog=plan.get('catalogSha256')
    if status.get('p4PolicySha')!=base_sha or status.get('catalogSha256')!=catalog:return False
    base=json.loads(base_raw);first=status['p4FirstChapter']
    if base.get('schema')!='p4-world-reward-policy-v3' or base['baseline_catalog_sha256']!=catalog or not 1<=first<=17 or base.get('seasonId')!=status.get('seasonId'):raise ValueError('P4 base binding')
    known={base_sha:base}
    for revision_raw in (rev_raw,midgame_raw,scarcity_raw):
        if not revision_raw:continue
        rev_sha=_digest(revision_raw);r=json.loads(revision_raw)
        if r.get('schema')!='p4-world-reward-policy-v4' or r.get('seasonId')!=base.get('seasonId') or r.get('baseline_catalog_sha256')!=catalog:raise ValueError('P4 revision identity')
        if r['chapters'][:3]!=base['chapters'][:3]:raise ValueError('P4 historical drift')
        known[rev_sha]=r
    chapter_rows=status.get('chapters',[])
    rows={x['id']:x for x in chapter_rows}
    if len(rows)!=16 or set(rows)!=set(range(1,17)) or len(chapter_rows)!=16:raise ValueError('P4 public chapter sequence')
    has_bindings=any('p4ChapterPolicySha' in x for x in rows.values())
    if has_bindings and any('p4ChapterPolicySha' not in rows[c] for c in range(first,17)):raise ValueError('P4 per-chapter binding missing')
    selected=copy.deepcopy(base);names={};locks={};versions={}
    honors=copy.deepcopy(plan.get('chapterHonors',{'schema':'p3-chapter-honors-v1','rewards':[]}));decor=copy.deepcopy(plan.get('chapterDecor',{'schema':'p3-chapter-decor-v1','kits':[]}));
    hc={x['chapter'] for x in honors['rewards']};dc={x['chapter'] for x in decor['kits']};hi={x['titleId'] for x in honors['rewards']}
    for n in range(first,17):
        row=rows[n];h=row.get('p4ChapterPolicySha',base_sha);frozen=row['state']!='locked'
        if has_bindings and (row.get('p4PolicyFrozen') is not frozen):raise ValueError('P4 chapter frozen marker mismatch')
        if h not in known:raise ValueError('P4 unknown chapter hash: refuse to relabel rewards')
        source=known[h];selected['chapters'][n-1]=copy.deepcopy(source['chapters'][n-1]);versions[str(n)]=h;locks[str(n)]=frozen
        # New symbols exist only in immutable hashed revision data; collisions are errors.
        for k,g in source.get('specialGear',{}).items():
            label=g['name']+'（'+'、'.join(_ENCH.get(a,a)+' '+str(v) for a,v in sorted(g['enchants'].items()))+'）'
            if k in names and names[k]!=label:raise ValueError('P4 gear label collision')
            names[k]=label
        ex=source.get('extraHonors',{}).get(str(n));kit=source.get('extraDecor',{}).get(str(n))
        if ex:
            if n in hc or ex['titleId'] in hi or ex['chapter']!=n:raise ValueError('P4 honor collision')
            honors['rewards'].append(copy.deepcopy(ex));hc.add(n);hi.add(ex['titleId'])
        if kit:
            if n in dc or kit['chapter']!=n:raise ValueError('P4 decor collision')
            decor['kits'].append(copy.deepcopy(kit));dc.add(n)
    honors['rewards'].sort(key=lambda x:x['chapter']);decor['kits'].sort(key=lambda x:x['chapter']);plan['chapterHonors']=honors;plan['chapterDecor']=decor
    plan['p4_policy']=selected;plan['p4_first']=first;plan['p4_versions']=versions;plan['p4_frozen']=locks;plan['p4_gear_names']=names
    return True
