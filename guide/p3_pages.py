"""P3 public frozen chapter plan; no player identity or hidden coordinates."""
import json,csv
from pathlib import Path
from html import escape
from game_data import MATERIALS
ROOT=Path(__file__).resolve().parent
E=lambda x:escape(str(x),quote=True)
EXTRA={'WHEAT':'小麦','POTATO':'马铃薯','CARROT':'胡萝卜','OAK_FENCE':'橡木栅栏','WHITE_BED':'白床','CRAFTING_TABLE':'工作台','FURNACE':'熔炉','GLASS':'玻璃','WHITE_WOOL':'白羊毛','GLISTERING_MELON_SLICE':'闪烁的西瓜片','BEETROOT_SEEDS':'甜菜种子','SMOOTH_STONE':'平滑石','IRON_BLOCK':'铁块','COPPER_BLOCK':'铜块','REDSTONE_BLOCK':'红石块','GOLD_BLOCK':'金块','LIGHTNING_ROD':'避雷针','SUGAR':'糖','IRON_SWORD':'铁剑','TPA_COOLDOWN_COUPON':'TPA免冷却券','CAMP_RESET_COUPON':'营地重设券','PUBLIC_ROUTE_COUPON':'公共航线券','ERA_COORD_COUPON':'时代坐标券','MEMENTO_POWER_HUB_TROPHY':'电力枢纽纪念奖杯','MEMENTO_FROST_CORE_TROPHY':'霜核纪念奖杯','MEMENTO_DAWN_CROWN_TROPHY':'黎明纪念冠'}
EXTRA.update({'GLOWSTONE_DUST':'荧石粉','BEACON':'信标','BLAZE_ROD':'烈焰棒','ENCHANTED_GOLDEN_APPLE':'附魔金苹果','ENDER_PEARL':'末影珍珠','GLOW_INK_SAC':'荧光墨囊','HEART_OF_THE_SEA':'海洋之心','LAVA_BUCKET':'岩浆桶','LEAD':'拴绳','NETHERITE_INGOT':'下界合金锭','NETHERITE_SCRAP':'下界合金碎片','NETHER_STAR':'下界之星','PACKED_ICE':'浮冰','SHULKER_SHELL':'潜影壳','SPECTRAL_ARROW':'光灵箭','TOTEM_OF_UNDYING':'不死图腾','DRAGON_BREATH':'龙息','ANVIL':'铁砧'})
EXTRA.update({'MOUNT_RESCUE_COUPON':'坐骑救援券','COAL_BLOCK':'煤炭块','RAW_IRON':'粗铁','RAW_GOLD':'粗金','RAW_COPPER':'粗铜','QUARTZ':'下界石英','SLIME_BALL':'黏液球','OBSERVER':'侦测器','PRISMARINE_CRYSTALS':'海晶砂粒','NAUTILUS_SHELL':'鹦鹉螺壳','GHAST_TEAR':'恶魂之泪','GOLDEN_CARROT':'金胡萝卜','HONEY_BOTTLE':'蜂蜜瓶','SPIDER_EYE':'蜘蛛眼'})
def names():
    out=dict(MATERIALS);out.update(EXTRA)
    with (ROOT/'content/tech.tsv').open(encoding='utf-8',newline='') as f:
        for row in csv.reader(f,delimiter='\t'):
            if len(row)==4 and row[3]!='物品 ID':out[row[3]]=row[1]
    return out
NAMES=names()
def name(key):return NAMES.get(key,key)
def items(mapping,meta=None,context=None,chapter=None,era=None):
    parts=[]
    for k,v in mapping.items():
        if k=='EXPERIENCE_BOTTLE' and meta is not None and context:
            kind=_bottle_kind(meta,context,chapter,era)
            if kind:parts.append(_bottle_text(meta,kind,v));continue
        parts.append(f'{name(k)} ×{v}')
    return '、'.join(parts) or '无'
def load(path):
    raw=json.loads(Path(path).read_text(encoding='utf-8'))
    assert raw['schema']=='p3-public-plan-v1' and len(raw['chapters'])==16
    assert [c['id'] for c in raw['chapters']]==list(range(1,17))
    assert all(len({g['id'] for g in c['goals']})==len(c['goals']) for c in raw['chapters'])
    for c in raw['chapters']:
        for tier in ('tier10Attached','tier35Attached'):
            grants=c[tier]
            assert isinstance(grants,dict) and set(grants)<=set(['TPA_COOLDOWN_COUPON','PUBLIC_ROUTE_COUPON'])
            assert all(isinstance(v,int) and not isinstance(v,bool) and 1<=v<=9999 for v in grants.values())
    mount_rewards(raw)
    task_bottles(raw)
    honor_rewards(raw)
    for k,v in raw.get("rewardNames",{}).items():
        assert k.startswith("MEMENTO_") and isinstance(v,str)
        NAMES[k]=v
    return raw
MOUNT_TYPES={'HORSE':'马','DONKEY':'驴','MULE':'骡','SKELETON_HORSE':'骷髅马','ZOMBIE_HORSE':'僵尸马'}
MOUNT_VARIANTS={'BLACK':'黑色','WHITE':'白色','DARK_BROWN':'深棕色','BROWN':'棕色','CHESTNUT':'栗色','CREAMY':'奶油色','GRAY':'灰色'}
MOUNT_ROLES={'HORSE':'骑乘机动','DONKEY':'驮运补给','MULE':'重载运输','SKELETON_HORSE':'远征骑乘','ZOMBIE_HORSE':'亡灵骑乘'}
HONOR_COLORS={'GOLD':'金色','GREEN':'绿色','RED':'红色','AQUA':'水蓝色','YELLOW':'黄色','BLUE':'蓝色','DARK_AQUA':'深青色','DARK_GREEN':'深绿色','DARK_RED':'深红色','DARK_PURPLE':'深紫色','LIGHT_PURPLE':'粉紫色','WHITE':'白色','GRAY':'灰色','DARK_GRAY':'深灰色','BLACK':'黑色'}
HONOR_PARTICLES={'FLAME':'火焰','HAPPY_VILLAGER':'绿色星星','HEART':'爱心','ELECTRIC_SPARK':'电火花','CRIT':'暴击星','CLOUD':'云朵','SNOWFLAKE':'雪花','END_ROD':'末地烛光'}
def _is_int(v):return isinstance(v,int) and not isinstance(v,bool)
def _stat(v):
    return isinstance(v,(int,float)) and not isinstance(v,bool) and v==v and abs(v)!=float('inf')
def _num(v):return f'{v:g}' if isinstance(v,float) else str(v)
def _score(v):return f'{v:.1f}'.rstrip('0').rstrip('.')
def _validate_mount(m,label,native):
    assert isinstance(m,dict),label
    assert isinstance(m.get('name'),str) and m['name'].strip(),label+' name'
    assert isinstance(m.get('type'),str) and m['type'],label+' type'
    assert m.get('variant') is None or (isinstance(m['variant'],str) and m['variant']),label+' variant'
    for k in ('speed','jump'):assert _stat(m.get(k)) and 0<=m[k]<=100,label+' '+k
    if native:
        hp=m.get('targetHealth');score=m.get('nativeHealthScore')
        assert _stat(hp) and 15<=hp<=60,label+' targetHealth'
        assert _stat(score) and 0<=score<=100,label+' nativeHealthScore'
        assert abs(score-(hp-15)/45*100)<1e-6,label+' nativeHealthScore mapping'
        assert 'health' not in m,label+' health/targetHealth conflict'
    else:
        assert _stat(m.get('health')) and 0<=m['health']<=100,label+' health'
        assert 'targetHealth' not in m and 'nativeHealthScore' not in m,label+' shape'
    if 'role' in m:assert isinstance(m['role'],str) and m['role'],label+' role'
def _verified_revival(raw):
    rev=raw.get('revival')
    if isinstance(rev,dict):
        if rev.get('verified') is True:
            text=rev.get('text',rev.get('summary'))
            if isinstance(text,str) and text.strip():return text.strip()
        return None
    if raw.get('revivalVerified') is True:
        text=raw.get('revivalText')
        if isinstance(text,str) and text.strip():return text.strip()
    return None
def mount_rewards(plan):
    raw=plan.get('mountRewards')
    if raw is None:return None
    assert isinstance(raw,dict),'mountRewards must be an object'
    assert raw.get('schema')=='p3-mount-reward-v1','mountRewards.schema'
    rule=raw.get('rule')
    assert isinstance(rule,str),'mountRewards.rule'
    mounts=raw.get('mounts')
    assert isinstance(mounts,list),'mountRewards.mounts'
    seen=set();by={};native=None
    for m in mounts:
        assert isinstance(m,dict),'mount item'
        ch=m.get('chapter')
        assert _is_int(ch) and 1<=ch<=16 and ch not in seen,'mount chapter'
        seen.add(ch)
        assert isinstance(m.get('mementoId'),str) and m['mementoId'],'mount mementoId'
        is_native='targetHealth' in m or 'nativeHealthScore' in m
        if native is None:native=is_native
        assert native==is_native,'mount shape must not mix health and targetHealth'
        _validate_mount(m,'mount',native)
        by.setdefault(ch,[]).append(m)
    if native is None:native=False
    rank_rule=raw.get('rankRule')
    assert rank_rule is None or isinstance(rank_rule,str),'mountRewards.rankRule'
    rank=raw.get('rankMounts',[])
    assert isinstance(rank,list),'mountRewards.rankMounts'
    if rank:assert native,'rankMounts require native targetHealth mounts'
    seen_rank=set();rank_by={}
    for m in rank:
        assert isinstance(m,dict),'rank mount item'
        era,rk=m.get('era'),m.get('rank')
        assert _is_int(era) and 1<=era<=4 and _is_int(rk) and rk in (1,2),'rank mount era/rank'
        assert (era,rk) not in seen_rank,'duplicate rank mount'
        seen_rank.add((era,rk))
        _validate_mount(m,'rank mount',True)
        rank_by.setdefault(era,[]).append(m)
    if rank:
        assert len(rank)==8 and seen_rank=={(e,r) for e in range(1,5) for r in (1,2)},'rankMounts must be 8 (rank 1/2 per era)'
    return {'rule':rule,'mounts':mounts,'byChapter':by,'native':native,'rankMounts':rank,'rankByEra':{e:sorted(v,key=lambda x:x['rank']) for e,v in sorted(rank_by.items())},'rankRule':rank_rule,'revival':_verified_revival(raw),'activeSlots':raw.get('activeSlots',3),'storedSlots':raw.get('storedSlots',6)}
def _pct(v):return E(f'{v:g}%')
def _mount_labels(m):
    t=m['type'];v=m.get('variant')
    tlabel=MOUNT_TYPES.get(t,t);vlabel='无变种' if v is None else MOUNT_VARIANTS.get(v,v)
    return t,v,tlabel,vlabel,m.get('role') or MOUNT_ROLES.get(t,'原版坐骑')
def _native_stats(m):
    return f'速度评分 {_score(m["speed"])}/100、跳跃评分 {_score(m["jump"])}/100、生命评分 {_score(m["nativeHealthScore"])}/100；实际生命 {_num(m["targetHealth"])} HP'
def _native_note():
    return '<p class="small">速度/跳跃/生命评分为 0–100 配置分，不是格/秒，也不是实际生命值；实际生命以 HP 为准。</p>'
def mount_bonus(c,mr):
    if not mr:return ''
    mounts=mr['byChapter'].get(c['id'])
    if not mounts:return ''
    if not mr['native']:
        s='<h3>章节专属稀有坐骑（额外奖励，不占任选）</h3>'
        if mr['rule']:s+=f'<p class="small">发放条件：{E(mr["rule"])}</p>'
        s+='<ul class="mount-list">'
        for m in mounts:
            t,v,tlabel,vlabel,role=_mount_labels(m)
            s+=f'<li data-mount-type="{E(t)}" data-mount-variant="{E(v or "")}"><strong>{E(m["name"])}</strong>'
            s+=f'<br><span class="small">类型：{E(tlabel)} · 外观：{E(vlabel)} · 定位：{E(role)}</span>'
            s+=f'<br><span class="small">属性：速度 {_pct(m["speed"])}、跳跃 {_pct(m["jump"])}、生命 {_pct(m["health"])}（百分比，不是格/秒或实际生命值）</span></li>'
        s+='</ul><p class="small">坐骑不会自动攻击，玩家可自行装备并骑乘作战。使用方法见<a href="#mount-rules">坐骑奖励与使用</a>。</p>'
        return s
    s='<h3>章节专属稀有坐骑（额外奖励，不占任选）</h3>'
    if mr['rule']:s+=f'<p class="small">发放条件：{E(mr["rule"])}</p>'
    s+='<ul class="mount-list">'
    for m in mounts:
        t,v,tlabel,vlabel,role=_mount_labels(m)
        s+=f'<li data-mount-scope="chapter" data-mount-chapter="{c["id"]}" data-mount-type="{E(t)}" data-mount-variant="{E(v or "")}"><strong>{E(m["name"])}</strong>'
        s+=f'<br><span class="small">领取本章保底纪念物后额外获得 · 类型：{E(tlabel)} · 外观：{E(vlabel)} · 定位：{E(role)}</span>'
        s+=f'<br><span class="small">属性：{_native_stats(m)}</span><br><span class="small">专长：{E(m.get("ability",role))}</span></li>'
    s+='</ul>'+_native_note()+'<p class="small">坐骑不会自动攻击，玩家可自行装备并骑乘作战。使用方法见<a href="#mount-rules">坐骑奖励与使用</a>。</p>'
    return s
def rank_mount_bonus(mr):
    if not mr or not mr['native'] or not mr.get('rankMounts'):return ''
    from game_pages import ERAS
    s='<section id="rank-mounts" class="section"><h2>时代限定坐骑（第1/2名，额外发放、不占任选）</h2>'
    if mr.get('rankRule'):s+=f'<p><strong>发放条件：</strong>{E(mr["rankRule"])}</p>'
    s+='<p class="small">排名坐骑与时代排名原奖励独立发放，不占用原排名坐标券。</p>'
    for era,items in mr['rankByEra'].items():
        title=f'时代 {era}'+(f' · {ERAS[era-1]}' if 1<=era<=len(ERAS) else '')
        s+=f'<h3>{E(title)}</h3><ul class="mount-list">'
        for m in items:
            t,v,tlabel,vlabel,role=_mount_labels(m)
            s+=f'<li data-mount-scope="era" data-rank-mount="era{era}-rank{m["rank"]}" data-mount-type="{E(t)}" data-mount-variant="{E(v or "")}"><strong>{E(m["name"])}</strong>'
            s+=f'<br><span class="small">解锁：时代 {era} 排名第 {m["rank"]} 名（第1/2名额外发放） · 类型：{E(tlabel)} · 外观：{E(vlabel)} · 定位：{E(role)}</span>'
            s+=f'<br><span class="small">属性：{_native_stats(m)}</span><br><span class="small">专长：{E(m.get("ability",role))}</span></li>'
        s+='</ul>'
    s+=_native_note()+'<p class="small">使用方法见<a href="#mount-rules">坐骑奖励与使用</a>。</p></section>'
    return s
def mount_rules(mr):
    if not mr or not mr['mounts']:return ''
    if not mr['native']:
        return f'''<section id="mount-rules" class="section"><h2>坐骑奖励与使用</h2><p><strong>发放：</strong>{E(mr["rule"])}</p><ul>
<li>驯服：可正常驯服自然生成的野生马匹，部分任务另奖励普通马、驴或骡生成蛋；任务额外强化坐骑进入本人马厩。</li>
<li>指令：普通非 OP 玩家可用 <code>/ns manage</code> 管理本人坐骑，<code>/ns storage</code> 存取、收回与取回坐骑，<code>/ns call</code> 召回当前坐骑。</li>
<li>数量与冷却：默认最多认领 3 只在世活动坐骑、存储 6 只（并非每只都同时跟随玩家）；<code>/ns call</code> 冷却 15 秒。</li>
<li>死亡：坐骑死亡后不会复活，也不会自动补发或返还。</li>
<li>属性：速度、跳跃、生命是配置范围内的归一属性百分比，不是格/秒或实际生命值。</li>
<li>边界：坐骑不会自动装备、不会自动战斗或代替玩家参战；奖励不附带自动装备或战斗能力，仍按原版骑乘与战斗规则操作。</li>
</ul></section>'''
    hps=[m['targetHealth'] for m in mr['mounts']+mr['rankMounts']]
    hp_range=f'{_num(min(hps))}–{_num(max(hps))} HP'
    death='<li>普通坐骑死亡后不可恢复。</li>'
    if mr.get('revival'):death+='<li>奖励坐骑疗养：'+E(mr['revival'])+'</li>'
    return f'''<section id="mount-rules" class="section"><h2>坐骑奖励与使用</h2><p><strong>发放：</strong>{E(mr["rule"])}</p><ul>
<li>领取与使用：完成本章保底纪念物回执后领取；用 <code>/ns manage</code> 管理本人坐骑，<code>/ns storage</code> 存取、收回与取回，<code>/ns call</code> 召回当前坐骑。</li>
<li>驯服：可正常驯服自然生成的野生马匹，部分任务另奖励普通马、驴或骡生成蛋；任务额外强化坐骑进入本人马厩。</li>
<li>数量与冷却：默认最多认领 {E(mr["activeSlots"])} 只在世活动坐骑、存储 {E(mr["storedSlots"])} 只（并非每只都同时跟随玩家）；<code>/ns call</code> 冷却 15 秒。</li>
{death}
<li>实际生命：按原版实际 HP 结算（当前奖励坐骑 {hp_range}）；速度、跳跃、生命评分为 0–100 配置分，不是格/秒，也不是百分比生命；实际生命以 HP 为准。</li>
<li>边界：坐骑不会自动装备、不会自动战斗或代替玩家参战；奖励不附带自动装备或战斗能力，仍按原版骑乘与战斗规则操作。</li>
</ul></section>'''
def _bottle_rules(ctx):
    if isinstance(ctx,str):return [{'kind':ctx}]
    if isinstance(ctx,dict):
        if 'rules' in ctx:
            assert isinstance(ctx['rules'],list) and ctx['rules'],'bottle rules'
            return ctx['rules']
        return [ctx]
    if isinstance(ctx,list) and ctx:return ctx
    raise AssertionError('bottle context')
def task_bottles(plan):
    raw=plan.get('taskExperienceBottles') if isinstance(plan,dict) else None
    if raw is None:return None
    assert isinstance(raw,dict),'taskExperienceBottles must be an object'
    if raw.get('verified') is not True:return None
    kinds=raw.get('kinds')
    assert isinstance(kinds,dict) and kinds,'taskExperienceBottles.kinds'
    norm={}
    for kid,k in kinds.items():
        assert isinstance(kid,str) and kid and isinstance(k,dict),'bottle kind'
        label=k.get('label');xp=k.get('xpPerBottle',k.get('xp'))
        assert isinstance(label,str) and label.strip(),'bottle label'
        assert _stat(xp) and xp>0,'bottle xp'
        norm[kid]={'label':label.strip(),'xp':xp}
    contexts=raw.get('contexts')
    assert isinstance(contexts,dict),'taskExperienceBottles.contexts'
    for ctx in contexts.values():
        for rule in _bottle_rules(ctx):
            assert isinstance(rule,dict) and rule.get('kind') in norm,'bottle rule kind'
            for k in ('minChapter','maxChapter','minEra','maxEra'):
                if k in rule:assert _is_int(rule[k]),'bottle rule '+k
    return {'kinds':norm,'contexts':contexts}
def _bottle_kind(meta,context,chapter=None,era=None):
    ctx=meta['contexts'].get(context)
    if ctx is None:return None
    for rule in _bottle_rules(ctx):
        if 'minChapter' in rule and (chapter is None or chapter<rule['minChapter']):continue
        if 'maxChapter' in rule and (chapter is None or chapter>rule['maxChapter']):continue
        if 'minEra' in rule and (era is None or era<rule['minEra']):continue
        if 'maxEra' in rule and (era is None or era>rule['maxEra']):continue
        return rule['kind']
    return None
def _bottle_text(meta,kind,count):
    b=meta['kinds'][kind];xp=b['xp']
    return f'{b["label"]} ×{_num(count)}（每瓶 {_num(xp)} 经验，共 {_num(count*xp)} 经验）'
def _honor_look(r):
    out=[];color=r.get('color');particle=r.get('particle')
    if color is not None:
        assert isinstance(color,str) and color.strip(),'honor color'
        out.append('颜色 '+HONOR_COLORS.get(color,color))
    if particle is not None:
        assert isinstance(particle,str) and particle.strip(),'honor particle'
        out.append('粒子 '+HONOR_PARTICLES.get(particle,particle))
    return out
def honor_rewards(plan):
    raw=plan.get('chapterHonors')
    if raw is None:return None
    assert isinstance(raw,dict),'chapterHonors must be an object'
    assert raw.get('schema')=='p3-chapter-honors-v1','chapterHonors.schema'
    rows=raw.get('rewards',[])
    assert isinstance(rows,list),'chapterHonors.rewards'
    return rows
def chapter_honor_bonus(c,plan):
    rows=honor_rewards(plan)
    if rows is None:return ''
    rows=[r for r in rows if isinstance(r,dict) and r.get('chapter')==c['id']]
    if not rows:return ''
    parts=[];cosmetic=False
    for r in rows:
        assert isinstance(r.get('title'),str) and _is_int(r.get('titleId')) and 5<=r['titleId']<=99,'chapter honor title'
        look=_honor_look(r)
        text=f'称号：{E(r["title"])}（编号 {E(r["titleId"])}'
        if look:
            cosmetic=True
            text+='；'+' · '.join(E(x) for x in look)
        parts.append(text+'）')
        if r.get('petName'):
            assert isinstance(r['petName'],str) and r['petName'].strip(),'honor petName'
            parts.append('装饰宠物：'+E(r['petName']))
    tail=('。领取本章纪念物后解锁。称号颜色与粒子仅为外观，用 <code>/wq titles cosmetic</code> 开关粒子；装饰宠物沿用 <code>/pets</code> 展示。' if cosmetic else '。领取本章纪念物后解锁，可用 <code>/wq titles</code> 或 <code>/pets</code> 展示。')
    return '<p><strong>额外荣誉：</strong>'+ ' · '.join(parts) + tail + '</p>'
def chapter_decor_bonus(c,plan):
    raw=plan.get('chapterDecor',{})
    if not raw:return ''
    assert raw.get('schema')=='p3-chapter-decor-v1'
    for kit in raw.get('kits',[]):
        if kit.get('chapter')!=c['id']:continue
        return f'<p><strong>装饰套件：</strong>{E(kit["name"])} · {E(items(kit["items"]))}。{E(kit["layout"])}（原版材料，自行布置）</p>'
    return ''
def skin_gallery(plan,demo=False):
    raw=plan.get('skinGallery',{})
    if not raw:return ''
    assert raw.get('schemaVersion')==1 and raw.get('original') is True
    s='<section id="appearance" class="section"><h2>主题皮肤</h2><p>末世服原创可选外观，不限定使用资格。保持原有自定义皮肤功能。</p>'
    if demo:
        return s+'<p class="notice">演示不提供皮肤图片或下载，也不连接实际皮肤服务。</p><ul>'+''.join(
            f'<li><strong>{E(row["name"])}</strong> · {E(row["description"])}</li>' for row in raw['skins'])+'</ul></section>'
    preview=raw['preview']['filename']
    s+=f'<p><img src="/guide/assets/skins/{E(preview)}" alt="四款原创末世主题皮肤正面预览" style="max-width:100%;height:auto;image-rendering:pixelated"></p><ul>'
    for row in raw['skins']:
        filename=row['filename'];url='https://guide.example.invalid/guide/assets/skins/'+filename
        s+=f'<li><strong>{E(row["name"])}</strong> · {E(row["description"])} <a href="/guide/assets/skins/{E(filename)}">下载PNG</a><br><code>/skin url {E(url)}</code></li>'
    return s+'</ul><p class="small">皮肤文件为64×64经典模型；可在已有皮肤功能中使用文件URL。</p></section>'
def goal_detail(g):
    if g.get("midgame_hint"):return g["midgame_hint"]
    details=[]
    for k in ('itemMaterial','blockMaterial','slimefunMachineId'):
        if g.get(k):details.append(name(g[k]))
    if g.get('facility'):details.append(items(g['facility']))
    for t in g.get('tracks',[]):
        kind={'MEDICAL_EFFECTIVE_USE':'有效救治','VALID_COMBAT_KILL':'有效战斗击杀'}.get(t['operationKind'],t['operationKind'])
        details.append(f'{kind}：每次 {t["creditPerEvent"]} 进度，最多 {t["maxEvents"]} 次')
    if g['operation']=='TEAM_PRODUCTION_ORDER':details.append('先在合法设备旁登记代表，再完成原生产订单')
    if g['operation']=='VALID_COMBAT_KILL':details.append('必须实际参战；自动化死亡不计')
    if g['operation']=='BOAT_ROUTE_RUN' or g['operation']=='VOYAGE_WATER_CHUNKS':details.append('真实驾船通过水域，传送不计')
    if g.get("scene"):details.append(g["scene"])
    return '；'.join(details)
def compact_chapter_context(plan,mode):
    """Shared chapter projection, without repeating the homepage action hero."""
    s='<section class="overview-card" id="current-chapter-context" aria-label="当前章与下一步"><h2>'+('当前章节奖励' if mode=='reward' else '世界主线')+'</h2><p id="world-era" class="small">正在读取世界进度</p><p id="ctx-unavailable">当前状态待同步，游戏内 /menu 可查看。</p>'
    for c in plan['chapters']:
        n=c['id'];p=p4chapter(c,plan)
        s+=f'<article data-ctx-card="{n}" hidden><h3>第{n}章 · {E(c["title"])}</h3><p data-ctx-state class="small"></p>'
        if mode=='play':
            s+='<p data-ctx-next>等待当前目标</p>'
            for x in sorted((x for x in c['goals'] if x['mandatory']),key=lambda x:x['stage']):
                s+=f'<span data-ctx-goal="{E(x["id"])}" data-ctx-target="{x["target"]}" hidden>{E(x["title"])}</span>'
        else:
            s+='<p class="small">'+('动态10／20／30档，固定及附带奖励独立；排名及最高档分别任选。' if p else '旧章10／35档，个人按冻结规则只选一档。')+'</p>'
        s+='<p data-ctx-policy-warning class="small" hidden>奖励规则已变化，网页明细待同步，请以游戏内 /menu chapterrewards 为准。</p>'
        s+=f'<div class="compact-chapter-actions"><a class="action-link" href="/guide/world.html#chapter-c{n}">查看本章目标 →</a><div data-ctx-reward-links><a href="/guide/rewards.html#reward-c{n}-pool">共享与固定奖励</a> · <a href="/guide/rewards.html#reward-c{n}-choices">贡献与排名选奖</a></div></div></article>'
    s+='<p id="world-total" class="small"></p><details class="focus-progress"><summary>更新时间与相关入口</summary><p id="world-fresh" class="small">每分钟读取共享进度。</p><nav class="context-links" aria-label="更多行动入口"><a href="/guide/world.html">世界主线</a><a href="/guide/quests.html">个人任务与每日委托</a><a href="/guide/events.html">事件与活动</a><a href="/guide/start.html">入服与整合包</a></nav></details></section>'
    return s

def chapter_context(plan,mode="home"):
    """One actual chapter projection for home, task overview and reward navigation."""
    if mode in ("play","reward"):return compact_chapter_context(plan,mode)
    from game_pages import disclosure
    s='<section class="status-box mission-panel focus-hero" id="current-chapter-context" aria-label="当前章与下一步"><div class="focus-hero-top"><h2>'+('当前章节奖励' if mode=='reward' else '当前世界任务')+'</h2><div class="status-top"><strong id="world-era">正在读取世界进度</strong></div></div><p id="ctx-unavailable">可在游戏内 /menu 查看下一步，或打开世界进度。</p>'
    for c in plan['chapters']:
        n=c['id'];p=p4chapter(c,plan)
        s+=f'<article class="mission-card" data-ctx-card="{n}" hidden><div class="mission-heading"><h3>第{n}章 · {E(c["title"])}</h3><p data-ctx-state class="small badge"></p></div>'
        if mode!='reward':
            for g in sorted((x for x in c['goals'] if x['mandatory']),key=lambda x:x['stage']):
                s+=f'<span data-ctx-goal="{E(g["id"])}" data-ctx-target="{g["target"]}" hidden>{E(g["title"])}</span>'
            s+='<p data-ctx-policy-warning class="small" hidden>奖励规则已变化，网页明细待同步，请以游戏内 /menu chapterrewards 为准。</p>'
            s+=f'<div class="focus-action-grid"><div class="focus-goal"><p class="mission-next" data-ctx-next>等待当前目标</p><a class="action-link primary-action" href="/guide/world.html#chapter-c{n}">查看任务目标 →</a></div><aside class="focus-reward-links" data-ctx-reward-links><h3>本章奖励</h3><a href="/guide/rewards.html#reward-c{n}-pool">共享与固定奖励<span class="link-arrow" aria-hidden="true">→</span></a><a href="/guide/rewards.html#reward-c{n}-choices">贡献与排名选奖<span class="link-arrow" aria-hidden="true">→</span></a></aside></div>'
        else:
            if p:s+='<p>全队共享池按贡献分配；有效参与基础包、自动成长、展示与券独立；排名和最高达成档分别任选。</p>'
            else:s+='<p>全队共享池按贡献分配；10／35分档按旧章冻结规则领取，个人只选一档。</p>'
            s+='<p data-ctx-policy-warning class="small" hidden>奖励规则已变化，网页明细待同步，请以游戏内 /menu chapterrewards 为准。</p>'
            s+=f'<div class="action-row" data-ctx-reward-links><a class="action-link" href="/guide/world.html#chapter-c{n}">看本章目标</a><a class="action-link" href="/guide/rewards.html#reward-c{n}-pool">看共享与固定奖励</a><a class="action-link primary-action" href="/guide/rewards.html#reward-c{n}-choices">比较贡献与排名选奖</a></div>'
        s+='</article>'
    s+='<details class="focus-progress"><summary>世界进度与更新时间</summary><p id="world-total"></p><p id="world-fresh" class="small">每分钟读取共享进度。</p><nav class="context-links" aria-label="更多行动入口"><a href="/guide/world.html">世界主线</a><a href="/guide/quests.html">个人任务与每日委托</a><a href="/guide/events.html">事件与活动</a><a href="/guide/start.html">入服与整合包</a></nav></details></section>'
    return disclosure('当前进度与游戏内奖励入口',s) if mode=='reward' else s

def contribution_rules(plan):
    first=plan.get("p4_first",17)
    s='<section id="contribution-rules" class="section"><h2>贡献与奖励 · 按章节规则</h2><p>每章必做目标权重合计100；按实际有效完成量分配贡献。可选目标不计主线贡献，额外悬赏按有效贡献领取独立奖励。共享奖池按贡献份额分配，不是每人复制一份。实际资格以游戏内回执为准。</p>'
    if first>1:
        s+=f'<details id="contribution-legacy"><summary><strong>第1–{first-1}章 · 旧章冻结规则（10／35档）</strong></summary><ul><li>达到10分：个人保底、附赠权益及10分档任选一项。</li><li>达到35分：高档附赠权益及35分档任选一项；不与10分档叠领。</li><li>领地扩建按已冻结规则与贡献顺位发放，额度以游戏内为准。</li></ul></details>'
    if first<=16:
        s+=f'<details id="contribution-p4"><summary><strong>第{first}章起 · 动态10／20／30档</strong></summary><ul><li>有效参与≥5分；档位随有效人数调整，最终结算冻结。</li><li>全队共享、个人基础及自动成长、独立展示和附带权益不占任选名额。</li><li>每位有效参与者按排名任选一项；最高达到的贡献档另任选一项，不叠领低档。</li><li>未有效参与但符合入门与实际游玩条件者按章规则获得普通推进包。</li></ul></details>'
    s+='<p>已完成章节、历史待领奖励与补偿保留原规则；游戏内 <code>/menu contribution</code> 查本章贡献，<code>/menu chapterrewards</code> 查奖励，<code>/menu rewards</code> 查待领。</p><h3>时代荣誉</h3><div id="era-rank-list"></div><p>每时代4章按有效贡献结算，时代称号、坐标券和坐骑奖励按照时代排名规则独立发放。<a href="/guide/rewards.html#rank-mounts">查看时代排名奖励</a>。</p></section>'
    return s

def world(plan):
    from game_pages import subnav,ERAS
    mr=mount_rewards(plan)
    tm=task_bottles(plan)
    for k,v in plan.get("rewardNames",{}).items():
        if k.startswith("MEMENTO_") and isinstance(v,str):NAMES[k]=v
    s=subnav('world')+f'''<section class="status-box"><div class="status-top"><strong id="world-era">正在读取新赛季</strong></div><p id="world-fresh" class="small">共享进度每分钟更新</p><p id="world-total"></p></section>
<nav class="subnav"><a href="#contribution-rules">贡献与奖励</a><a href="#campaign">章节任务</a><a href="/guide/rewards.html">奖励图鉴</a><a href="/guide/regions.html">区域复兴</a></nav>
<section class="section" id="campaign"><h2>四时代 · 16章任务</h2><p>点开当前章查目标、权重和奖池；完整选奖另见奖励图鉴。游戏内手持幸存者手册右键打开（丢失用 <code>/menu book</code> 补领）。使用 <code>/menu contribution</code> 查当前章节贡献榜及本人明细，<code>/menu chapterrewards</code> 查当前奖励；未发现地点的具体坐标保留在游戏线索中。</p>'''
    prev_era=None
    for c in plan['chapters']:
        if c["era"]!=prev_era:
            if prev_era is not None:s+='</details>'
            prev_era=c["era"]
            s+=f'<details class="focus-era"><summary>时代 {prev_era} · {E(ERAS[prev_era-1])}</summary>'
        s+=f'<details id="chapter-c{c["id"]}" class="world-chapter" data-chapter="{c["id"]}"><summary><strong>第{c["id"]}章 · {E(c["title"])}</strong> <span class="category">时代 {c["era"]}</span> <span data-chapter-state>等待更新</span></summary>'
        s+='<details class="rank-disclosure"><summary>章节贡献榜 <span data-rank-status class="small">等待同步</span></summary><ol data-chapter-ranks></ol></details>'
        if p4chapter(c,plan):s+='<p class="small" data-p4-thresholds>10/20/30档门槛在结算时按有效人数冻结。</p>'
        for stage in sorted({g['stage'] for g in c['goals']}):
            s+=f'<h4 class="stage-heading">阶段 {stage}</h4><ul class="goal-list world-goals">'
            for g in [x for x in c['goals'] if x['stage']==stage]:
                desc=goal_detail(g); req='必做' if g['mandatory'] else '可选'
                s+=f'<li><div class="goal-copy"><strong>{E(g["title"])}</strong><span class="small">{req} · {g["weight"]}分</span>'
                if desc:s+=f'<span class="small">{E(desc)}</span>'
                s+=f'<span class="small" data-goal-places="{E(g["id"])}" hidden></span>'
                if not g["mandatory"]:s+=f'<span class="small bounty" data-optional-bounty="{E(g["id"])}"></span>'
                s+=f'</div><div class="goal-progress"><span data-goal="{E(g["id"])}" data-target="{g["target"]}">— / {g["target"]}</span><progress max="{g["target"]}" value="0" hidden></progress></div></li>'
            s+='</ul>'
        if p4chapter(c,plan):
            p=p4chapter(c,plan)
            s+=f'<h3>本章奖励摘要</h3><div data-policy-summary><p><strong>全队共享：</strong>{E(p4goods(p["shared"]))}</p><p>有效参与获得基础成长、排名任选；最高贡献档另有任选及附带券。<a href="/guide/rewards.html#reward-c{c["id"]}">查看完整奖励 →</a> · <a href="#contribution-p4">本章规则</a></p></div><p data-policy-warning hidden>奖励政策待同步，请以游戏内为准。</p></details>'
        else:
            s+=f'<h3>本章奖励摘要</h3><p><strong>共享池：</strong>{E(items(c["shared"],tm,"shared",c["id"],c["era"]))}</p><p>10分／35分档可选奖励，完成后结算。<a href="/guide/rewards.html#reward-c{c["id"]}">查看本章全部奖励 →</a> · <a href="#contribution-legacy">本章规则</a></p></details>'
    if prev_era is not None:s+='</details>'
    s+='</section>'
    s+=contribution_rules(plan)
    s+='<nav class="subnav" aria-label="相关指南"><a href="/guide/rewards.html">章节奖励与收藏</a><a id="travel" href="/guide/travel.html#travel">权益券与出行</a><a id="regions" href="/guide/regions.html#regions">区域复兴</a><a id="mount-rules" href="/guide/rewards.html#mount-rules">坐骑规则</a><a id="rank-mounts" href="/guide/rewards.html#rank-mounts">时代坐骑</a><a id="appearance" href="/guide/rewards.html#appearance">主题外观</a></nav>'
    return s

def p4chapter(c,plan):
    if plan.get("p4_policy") and c["id"]>=plan.get("p4_first",17):
        return plan["p4_policy"]["chapters"][c["id"]-1]
    return None

def p4goods(g,xp=21):
    x=dict(g);b=x.pop('EXPERIENCE_BOTTLE',0);s=items(x) if x else ''
    if b:s+=('；' if s else '')+('研究' if xp==21 else '精炼')+'经验瓶 ×'+str(b)+'（'+str(b*xp)+' XP）'
    return s or '无'


# Presentation-only grouping. Unknown items are kept in the "other" group, never discarded.
_SHARED_MATERIALS=frozenset('AMETHYST_SHARD BLAZE_POWDER BLAZE_ROD BONE BONE_MEAL COAL COAL_BLOCK COPPER_INGOT DIAMOND DRAGON_BREATH ENDER_PEARL FERMENTED_SPIDER_EYE GHAST_TEAR GLASS GLASS_BOTTLE GLISTERING_MELON_SLICE GLOWSTONE_DUST GOLD_INGOT GUNPOWDER IRON_INGOT LAPIS_LAZULI NAUTILUS_SHELL NETHERITE_SCRAP NETHER_WART PAPER PRISMARINE_CRYSTALS QUARTZ RAW_COPPER RAW_GOLD RAW_IRON REDSTONE REDSTONE_BLOCK SHULKER_SHELL SLIME_BALL SMOOTH_STONE SPIDER_EYE STRING SUGAR'.split())
_SHARED_SUPPLIES=frozenset('ARROW BREAD COOKED_BEEF COOKED_CHICKEN COOKED_PORKCHOP COOKED_MUTTON GOLDEN_APPLE GOLDEN_CARROT HONEY_BOTTLE BAKED_POTATO TORCH LANTERN'.split())
_SHARED_GROUPS=(('materials','资源与材料'),('experience','研究经验'),('supplies','食物与消耗品'),('equipment','装备、设施与其他'))

def split_shared_pool(mapping):
    groups={key:{} for key,_ in _SHARED_GROUPS}
    for key,value in mapping.items():
        group='experience' if key=='EXPERIENCE_BOTTLE' else 'materials' if key in _SHARED_MATERIALS else 'supplies' if key in _SHARED_SUPPLIES else 'equipment'
        groups[group][key]=value
    return groups

def shared_pool_groups(mapping,render):
    groups=split_shared_pool(mapping)
    blocks=''.join(f'<div class="pool-{key}"><dt>{E(label)}</dt><dd>{E(render(groups[key]))}</dd></div>' for key,label in _SHARED_GROUPS if groups[key])
    return '<dl class="shared-pool-grid">'+blocks+'</dl>' if blocks else '<p>无</p>'

def _sample_priority(item):
    # Prefer distinctive technology / gear over common consumables; the selected
    # examples are still literal entries in the existing choice packages.
    if item.startswith('P4_GEAR_'):return 0
    if item.endswith(('_SWORD','_PICKAXE','_AXE','_HELMET','_CHESTPLATE','_LEGGINGS','_BOOTS','_SPAWN_EGG')) or item in ('SHIELD','TRIDENT','TOTEM_OF_UNDYING','ELYTRA'):return 1
    if item not in _SHARED_MATERIALS and item not in _SHARED_SUPPLIES and item!='EXPERIENCE_BOTTLE' and not item.endswith('_COUPON'):return 2
    if item in _SHARED_MATERIALS:return 3
    return 4

def tier_representatives(options):
    candidates=[]
    for index,option in enumerate(options):
        mapping=option['items']
        if not mapping:continue
        item=min(mapping,key=lambda key:(_sample_priority(key),key))
        candidates.append((_sample_priority(item),index,item,mapping[item]))
    selected=[];seen=set()
    for _,index,item,qty in sorted(candidates):
        if item in seen:continue
        seen.add(item);selected.append((index,item,qty))
        if len(selected)==2:break
    return selected

def tier_preview(options):
    samples=[]
    for index,item,qty in tier_representatives(options):
        # Use the same item translation map and exact quantity as the full option.
        note='（需研究）' if options[index].get('nativeSF') else ''
        samples.append(f'{name(item)} ×{qty}{note}')
    return '不同任选项举例：'+'、'.join(samples) if samples else '展开查看实际任选内容'

def _shared_brief(mapping,render):
    """Show two actual material examples and exact research XP; retain every item in the disclosure."""
    groups=split_shared_pool(mapping)
    materials=groups['materials']
    picked=[]
    for key in ('COPPER_INGOT','IRON_INGOT','STRING','REDSTONE'):
        if key in materials and len(picked)<2:picked.append(key)
    for key in materials:
        if len(picked)>=2:break
        if key not in picked:picked.append(key)
    samples=[render({key:materials[key]}) for key in picked]
    if groups['experience']:samples.append(render(groups['experience']))
    if not samples:samples.extend(render({k:v}) for k,v in list(mapping.items())[:2])
    brief=' · '.join(samples) or '无'
    return '<div class="reward-fact"><strong>全队共享池</strong><p class="brief-examples">'+E(brief)+'</p><p class="brief-hint">共享总量举例，按贡献份额分配</p><details><summary>查看完整共享池</summary>'+shared_pool_groups(mapping,render)+'</details></div>'

def _package_brief(label,mapping,render,condition=''):
    xp={k:v for k,v in mapping.items() if k=='EXPERIENCE_BOTTLE'}
    brief=render(xp or dict(list(mapping.items())[:2]))
    hint=('<p class="brief-hint">'+E(condition)+'</p>') if condition else ''
    full=E(render(mapping)+('；'+condition if condition else ''))
    return '<div class="reward-fact"><strong>'+E(label)+'</strong><p class="brief-examples">'+E(brief)+'</p>'+hint+'<details><summary>查看完整礼包</summary><p>'+full+'</p></details></div>'

def p4_reward_detail(c,plan,mr,tm,p):
    from game_pages import disclosure
    s='<p class="small" data-reward-preview'+(' hidden' if plan.get("p4_frozen",{}).get(str(c["id"]),True) else '')+'>尚未开放 · 当前批准方案预览；正式开放时冻结，未产生领取资格。</p>'
    s+=f'<h4 id="reward-c{c["id"]}-pool">全队共享池与基础奖励</h4><div class="focus-sum-grid">'+_shared_brief(p['shared'],p4goods)+_package_brief('有效参与基础包',p['existingFloor'],p4goods,'贡献≥5分。')+_package_brief('普通推进包',p['ordinaryIfAbsent'],p4goods,'符合入门和实际游玩资格的未有效参与者。')+'</div>'
    s+='<p class="focus-choice-note">固定、展示和附券不占任选；排名任选一项，最高贡献档另任选一项。</p>'
    rules='<p>自动成长、独立展示、排名任选一项、最高贡献档再任选一项；不会为了选装备而失去经验或展示。原纪念及权益按唯一回执保留。</p>'
    if 4<=c['id']<=6:rules+='<p><strong>前置工业补给：</strong>先从游戏 <code>/menu tech</code> 查看工程师委托及工业里程碑，世界本章完成前即可参与，需保留原生科技研究。</p>'
    s+=disclosure('领取规则与前置条件',rules)
    s+=f'<h4 id="reward-c{c["id"]}-choices">比较任选奖励</h4><p class="focus-choice-note">下列为不同任选项的奖品举例；展开查看完整奖励。</p><details class="reward-rank-set"><summary>排名奖励 · 每位有效参与者</summary>'
    for rank in map(str,range(1,11)):
        d=p['rankCombined'][rank];s+=f'<details class="reward-tier rank-row"><summary>第{rank}名</summary><p><b>自动成长：</b>{E(p4goods(d["guaranteedGrowth"],d["experiencePerBottle"]))}</p><p><b>展示：</b>{E(p4goods(d["independentDisplay"]))}</p><ul class="reward-options">'
        for a in d['chooseOne']:s+='<li><strong>'+E(a['name'])+'</strong><span>'+E(p4goods(a['items']))+'</span></li>'
        s+='</ul></details>'
    s+='</details>'
    for tier,d in p['tierCombined'].items():
        sample=tier_preview(d["chooseOnePractical"]).removeprefix('不同任选项举例：')
        s+=f'<details class="reward-tier"><summary><strong class="tier-title">{E(tier)}档</strong><span class="tier-representative">{E(sample)}</span></summary>'
        s+='<p><b>自动成长：</b>'+E(p4goods(d['guaranteedGrowth'],d['experiencePerBottle']))+'</p><p><b>展示：</b>'+E(p4goods(d['independentDisplay']))+'；'+E(p4goods(d['existingMementoGuard']))+'</p><p><b>附带：</b>'+E(p4goods(d['attachedVouchers']))+'</p><ul class="reward-options">'
        for o in d['chooseOnePractical']:
            note='；科技品需真实研究' if o.get('nativeSF') else '；原研究感知盲盒及保底保留，另含本包' if o.get('techBoxPreserved') else ''
            s+='<li><strong>'+E(o['name'])+'</strong><span>'+E(p4goods(o['items'])+note)+'</span></li>'
        s+='</ul></details>'
    s+=disclosure('纪念、收藏与章节成果',f'<p><strong>章节纪念：</strong>{E(c["memento"])}</p>'+chapter_honor_bonus(c,plan)+chapter_decor_bonus(c,plan)+mount_bonus(c,mr))
    return s

def chapter_reward_detail(c,plan,mr,tm):
    from game_pages import disclosure
    p=p4chapter(c,plan)
    if p:return p4_reward_detail(c,plan,mr,tm,p)
    s=''
    shared_render=lambda pool:items(pool,tm,"shared",c["id"],c["era"])
    floor_render=lambda pool:items(pool,tm,"floor",c["id"],c["era"])
    s+=f'<h3 id="reward-c{c["id"]}-pool">完成后的共享与基础奖励</h3><div class="focus-sum-grid legacy-sum-grid">'+_shared_brief(c['shared'],shared_render)+_package_brief('10分个人保底',c['floor'],floor_render)+'</div>'
    s+=f'<h4 id="reward-c{c['id']}-choices">比较任选奖励（旧章）</h4>'
    for tier,label in [('tier10','10分档 · 任选1项'),('tier35','35分档 · 任选1项')]:
        attached=c[tier+'Attached']
        extra='；附赠 '+items(attached) if attached else ''
        s+=f'<details class="focus-legacy-tier"><summary>{E(label+extra)}</summary><ul class="reward-options">'
        for o in c[tier]:
            if o.get('box'):
                box=o['box']; labels={'component':'科技组件','toolOrEquipment':'工具与装备','machineOrRare':'机器与稀有物'}
                s+=f'<li><strong>{E(o["title"])}</strong>：本人已研究且适合本时代的实际候选；空类按剩余权重分配。<ul>'
                for kind in ('component','toolOrEquipment','machineOrRare'):
                    pool=box['categories'].get(kind,[])
                    if pool:s+=f'<li>{labels[kind]}（基础权重 {box["weights"][kind]}%）：{E(items({x["id"]:x["qty"] for x in pool},tm,tier,c["id"],c["era"]))}</li>'
                s+=f'</ul>连续{box["pity"]["afterConsecutiveNonAdvanced"]}次只出组件，下次有进阶候选则必出进阶。无合格候选或保底无进阶项时固定领取：{E(items(box["fallbackVanilla"],tm,"techBoxFallback",c["id"],c["era"]))}；结果锁定后不可重抽。</li>'
            else:
                note='（科技物品需要本人已研究）' if o.get('researchRequired') else ''
                if any(k in o['items'] for k in ('HORSE_SPAWN_EGG','DONKEY_SPAWN_EGG','MULE_SPAWN_EGG')):note+='（普通刷怪蛋：原版驯服，非专属奖励坐骑、无专属恢复；属于本项任选物资）'
                s+=f'<li><strong>{E(o["title"])}</strong><span>{E(items(o["items"],tm,tier,c["id"],c["era"]))}{note}</span></li>'
        s+='</ul></details>'
    collections=(f'<p><strong>章节成果：</strong>{E(c["outcome"])}</p>' if c.get('outcome') else '')
    collections+=f'<p><strong>纪念物：</strong>{E(c["memento"])}</p>'+chapter_honor_bonus(c,plan)+chapter_decor_bonus(c,plan)+mount_bonus(c,mr)
    s+=disclosure('纪念、收藏与章节成果',collections)
    return s

def collectible_gallery(manifest,demo=False,availability=None):
    if not manifest:return ''
    rows=manifest['samples']
    # All names/IDs come from the asset manifest, not a second reward table.
    availability=availability or {}
    body='<p>收藏外观是可选的，不改变奖励资格或游戏数值。普通钟和指南针保留原版指示；运输线调查罗盘也保留真实动态指针。其他纪念纹理为固定图案，适合背包或展示框陈列。</p><ul>'
    for r in rows:
        source=' · 来源：'+E(r['source_label']) if r.get('source_label') else ''
        status=' · '+('已启用（按活动条件领取）' if availability.get(r['scene']) else '暂未开放') if r.get('scene') else ''
        body+=f'<li><strong>{E(r["name"])}</strong> · {E(r["description"])}{source}{status}</li>'
    body+='</ul>'
    if demo:body+='<p class="small">源码演示不附资源包。正式服另行提供已校验的版本。</p>'
    else:
        body+=f'<p><a class="action-link primary-action" href="/guide/assets/collectibles/{E(manifest["filename"])}">下载收藏品资源包（可选）</a> · {manifest["zip_bytes"]/1024:.1f} KiB</p><p>把 ZIP 原样放入客户端 resourcepacks 目录，游戏设置 → 资源包 → 启用即可。不安装也能正常游玩。</p><details><summary>查看实际纹理预览</summary><img loading="lazy" width="{int(manifest["preview"].get("width",1260))}" height="{int(manifest["preview"].get("height",1190))}" src="/guide/assets/collectibles/{E(manifest["preview"]["filename"])}" alt="{len(rows)}件废土主题原创收藏品" style="max-width:100%;height:auto"></details>'
    return '<section class="section" id="collectible-art"><h2>收藏品外观资源包</h2>'+body+'</section>'

def rewards_page(plan,demo=False,collectibles=None,collection_availability=None):
    from game_pages import ERAS,disclosure
    mr=mount_rewards(plan)
    tm=task_bottles(plan)
    for k,v in plan.get("rewardNames",{}).items():
        if k.startswith("MEMENTO_") and isinstance(v,str):NAMES[k]=v
    s='<nav class="page-jumps" aria-label="奖励常用入口"><a href="#current-chapter-context">本章奖励</a><a href="#chapter-rewards">章节图鉴</a><a href="#rank-mounts">时代排名</a><a href="#mount-rules">坐骑</a><a href="#appearance">外观收藏</a><a href="#reward-claim">领取规则</a><a href="/guide/travel.html#travel">权益券使用</a></nav>'
    s+=chapter_context(plan,"reward")
    s+='<details id="reward-claim" class="focus-fold"><summary>如何领取和查询奖励</summary><div class="focus-fold-body"><p>游戏内 <code>/menu rewards</code> 查看待领与待核对，<code>/wq rewards</code> 查询个人历史；<code>/menu collection</code> 查看收藏。不同章节按各自冻结规则结算。<a href="/guide/world.html#contribution-rules">贡献计算规则</a>。</p><p class="small">本页展示公开规则，并不代表玩家本人领取资格。</p></div></details>'
    s+='<section id="chapter-rewards" class="section"><h2>章节奖励图鉴</h2><p>展开任意章查看共享总量、个人基础和任选；未开放标签代表预览，个人实际资格以游戏内回执为准。</p>'
    prev_era=None
    for c in plan['chapters']:
        n=c["id"];p=p4chapter(c,plan)
        if c["era"]!=prev_era:
            if prev_era is not None:s+='</details>'
            prev_era=c["era"]
            s+=f'<details class="focus-era"><summary>时代 {prev_era} · {E(ERAS[prev_era-1])}</summary>'
        rule="动态10／20／30档" if p else "旧章10／35档"
        initial="尚未同步"
        s+=f'<details class="quest reward-chapter" data-reward-chapter="{n}" id="reward-c{n}"><summary><strong>第{n}章 · {E(c["title"])}</strong> <span class="category">时代 {c["era"]} · {rule}</span> <span data-reward-state>{initial}</span></summary>'
        s+=f'<p><a href="/guide/world.html#contribution-{"p4" if p else "legacy"}">本章贡献规则</a></p><p data-policy-warning hidden>奖励政策待同步，请以游戏内 /menu chapterrewards 为准。</p><div data-policy-summary>'+chapter_reward_detail(c,plan,mr,tm)+'</div></details>'
    if prev_era is not None:s+='</details>'
    s+='</section>'
    for label,content in [('时代排名与限定坐骑',rank_mount_bonus(mr)),('坐骑奖励与使用',mount_rules(mr)),('主题外观',skin_gallery(plan,demo=demo))]:
        if content:s+=disclosure(label,content)
    if collectibles:s+=disclosure('主题藏品与可选材质',collectible_gallery(collectibles,demo=demo,availability=collection_availability))
    if not mr or not mr.get('rankMounts'):s+='<p id="rank-mounts">时代坐骑尚未启用。</p>'
    if not mr or not mr.get('mounts'):s+='<p id="mount-rules">章节坐骑尚未启用。</p>'
    if not plan.get('skinGallery'):s+='<p id="appearance">主题皮肤尚未启用。</p>'
    return s

def travel_page(d=None):
    # Ordinary transport uses the existing public native configuration and command index.
    from game_pages import disclosure
    t=(d or {}).get('travel_rules',{})
    commands={x['command']:x['description'] for x in json.loads((ROOT/'content/p3-commands.json').read_text(encoding='utf-8')) if x['role']=='玩家'}
    def cmd(key):
        return f'<p><code>{E(key)}</code>：{E(commands.get(key,"实际条件请查看游戏内提示。"))}</p>'
    normal='<section id="travel-normal" class="section"><h2>普通传送 · 无需权益券</h2><div class="practical-actions">'
    if t:
        safety=(('可转动视角，离开原方块取消；' if t.get('movement_strict')=='BLOCK' else '移动取消；') if t.get('cancel_on_move') else '')+('受伤取消；' if t.get('cancel_on_damage') else '')
        normal+=f'<article><h3>队友互传</h3><p><code>/tpa 玩家</code> 请求，<code>/tpaccept</code> 同意；{t["tpa_timeout"]}秒请求期限、{t["tpa_warmup"]}秒前摇、成功后{t["tpa_cooldown"]}秒冷却。{safety}同维度并遵守领地保护。</p></article>'
    else:normal+='<article><h3>队友互传</h3>'+cmd('/tpa <玩家名>')+cmd('/tpaccept')+'</article>'
    normal+='<article><h3>设置营地与回家</h3>'+cmd('/sethome')+cmd('/home')+'</article><article><h3>原生领地传送点</h3>'+cmd('/claim warps')+cmd('/claim publicwarps')+'</article><article><h3>安全脱困</h3>'+cmd('/claim unstuck')+'</article></div><p class="small">普通传送不等于免等待；权限与实际结果由原生机制核验。<a href="/guide/mechanics.html#territory-tpa">领地及队友传送细则</a> · <a href="/guide/tools.html#player-locator">在地图上找队友</a></p></section>'
    intro='<nav class="page-jumps" aria-label="交通常用入口"><a href="#travel-normal">普通传送</a><a href="#travel">权益券</a><a href="#voucher-tpa">TPA券</a><a href="#voucher-home">营地券</a><a href="#voucher-coord">坐标券</a><a href="#voucher-route">公共航线券</a></nav>'
    vouchers='''<section id="travel" class="section"><h2>权益券怎么用</h2><p>游戏内 <code>/menu travel</code> 汇总余额、已亲访站点状态和用法；未亲访或未探明站点不显示名称与位置。<code>/cmd common</code>、<code>/cmd full</code> 可查指令索引。</p>
<div class="voucher-grid">
<article id="voucher-tpa"><h3>TPA免冷却券</h3><p><b>用途：</b>普通 <code>/tpa 玩家</code> 在冷却期间申请跳过冷却。</p><ol><li>发起普通传送请求。</li><li>冷却期间按游戏提示使用。</li><li>对方同意后等待原有前摇。</li></ol><p><b>消耗与失败：</b>不会取消对方同意、前摇或领地保护；取消或失败后先核对游戏回执及余额，不要重复确认。</p></article>
<article id="voucher-home"><h3>营地重设券</h3><p><b>用途：</b>在本人主世界领地内重设唯一营地。</p><ol><li>站在本人主世界领地。</li><li><code>/sethome</code>，按实际提示选择用券或55点经验；也可 <code>/sethome coupon</code>。</li></ol><p><b>消耗与失败：</b>前5次有效设置免费，不扣券；有效设置次数用完后选择支付方式。位置不合规时按游戏提示处理。</p></article>
<article id="voucher-coord"><h3>坐标券</h3><p><b>用途：</b>主世界安全坐标传送。</p><ol><li><code>/wq travel coord X Y Z</code> 先预览安全落点。</li><li>按提示确认，或 <code>/wq travel coord X Y Z confirm</code> 直接确认。</li><li>保持原地10秒，可转动视角。</li></ol><p><b>消耗与失败：</b>成功抵达后才扣券；离开原位置、受伤、战斗或跨维度取消。</p>'''+disclosure('落点与区块核实规则','<p>目标区块尚未加载但已经生成时，会限并发异步加载并重新校验世界边界、领地、公共区域与安全方块；不生成新区块、不同步加载、不长期强制加载。</p>')+'''</article>
<article id="voucher-route"><h3>公共航线券</h3><p><b>用途：</b>仅可选本人已经亲访登记的公开站点。</p><ol><li>NPC站与其交谈登记；已恢复公共据点须亲自到达中心8格内，打开交通菜单登记。</li><li><code>/wq travel route</code> 查看中文站点、就绪/待加载/锁定原因与两券余额。</li><li><code>/wq travel route 站点ID</code> 先预览，或 <code>/wq travel route 站点ID confirm</code> 直接确认。</li></ol><p><b>消耗与失败：</b>预览不是确认；站点锁定、安全检查失败或传送中断时，按游戏提示处理并核对回执及余额。</p>'''+disclosure('公共区域与加载限制','<p>仅按需异步加载已生成的目标/区域核实区块，加载后必须重新通过公共区域核实与安全落点校验，不进入别人领地、不生成新区块、不持久强制加载。</p>')+'''</article></div></section>'''
    if (d or {}).get('instant_tpa'):
        vouchers=vouchers.replace('普通 <code>/tpa 玩家</code> 在冷却期间申请跳过冷却。','冷却期间按提示使用；也可主动用 <code>/tpa 玩家 fast</code>，跳过冷却及前摇。',1)
        vouchers=vouchers.replace('<li>发起普通传送请求。</li><li>冷却期间按游戏提示使用。</li><li>对方同意后等待原有前摇。</li>','<li>输入 <code>/tpa 玩家 fast</code>，或冷却期间按游戏提示使用券。</li><li>等待对方同意与安全检查。</li><li>检查通过后即时传送，无额外前摇。</li>',1)
        vouchers=vouchers.replace('不会取消对方同意、前摇或领地保护；取消或失败后先核对游戏回执及余额，不要重复确认。','双方交战后10秒内不可用券；成功抵达才扣1张，取消或失败不扣。仍须对方同意、同维度并遵守领地保护。',1)
    if (d or {}).get('instant_route'):
        vouchers=vouchers.replace('直接确认。</li></ol><p><b>消耗与失败：</b>预览不是确认；','直接确认。</li><li>通过安全检查后即时传送，无额外10秒前摇。</li></ol><p><b>消耗与失败：</b>交战后10秒内不可用券；成功抵达才扣1张，失败不扣。预览不是确认；',1)
    resource=(d or {}).get("resource_world")
    extra=""
    if resource:
        intro=intro.replace('<a href="#travel">权益券</a>','<a href="#resource-world">资源世界</a><a href="#travel">权益券</a>',1)
        extra=f'''<section id="resource-world" class="section"><h2>资源世界</h2><p>第{E(resource["min_chapter"])}章起开放 · 半径{E(resource["radius"])}格 · 每{E(resource["reset_days"])}天重置。</p><div class="practical-actions"><article><h3>进入资源世界</h3><p><code>/wq resource</code> 查看实际开放状态和下次重置时间；在联络员附近32格内，或本人已登记营地32格内且仍处于自己领地时，输入 <code>/wq resource enter</code> 免费进入；距离较远可用 <code>/wq resource navigate</code> 设置指南针方向。传送等待5秒，可转动视角；离开原位置或战斗会取消。</p></article><article><h3>返回主世界</h3><p>手册中可选择返回出发地点（<code>/wq resource return</code>）或联络员附近（<code>/wq resource return-contact</code>）。出发点不再安全则返回联络员附近。同一周期内正常下线可继续探索；重置或关闭后返回联络员附近。战斗中断线保留战斗冷却。</p></article></div><p>资源世界供临时采矿、探索和采集，仍会出现僵尸；入口有小范围保护。背包、经验与主世界共享。手册直接提供返程、重置时间、个人委托和科技查询。已接取的日常委托可在这里累计普通采集、合成、烧炼、钓鱼和击杀目标，交接及领奖仍需回主世界。普通僵尸新增战利品与主世界共用每日40次有效击杀额度及保底。可向同一资源世界内的队友发起TPA（遵守原冷却和战斗规则），不可跨世界传送。不要在这里建立永久领地、传送点、仓库或长期科技设施，重置前带走物资。实际可用状态以游戏内消息为准。</p></section>'''
    return intro+normal+extra+vouchers

def regions_page():
    return '''<section id="regions" class="section"><h2>区域复兴</h2><p id="regions-fresh" class="small">等待区域状态更新。</p><p>在游戏中完成公开场地调查、设施验收和防守；未发现的地标不显示详细坐标。复兴后可在现场领取每日补给，指定区域的专属委托加入后续周常轮换；已登记站点可在交通菜单查看航线开放情况。</p><p><a href="/guide/events.html#activity-rules">委托与奖励</a> · <a href="/guide/travel.html#voucher-route">公共航线</a></p><div id="world-regions" class="quest-list"></div></section>'''

def combat_salvage_rules():
    path=ROOT/'content/combat-salvage.json'
    if not path.is_file():return ''
    data=json.loads(path.read_text(encoding='utf-8'))
    assert data['schema']=='p3-combat-salvage-v1'
    labels={'SWARMER':'群尸','FROST':'冻尸','RUNNER':'疾行尸','TANK':'重装尸','NURSE':'护士尸','SPITTER':'喷吐尸','WEBBER':'织网尸','BURSTER':'爆裂尸','MINER':'矿工尸','SCORCHED':'焦灼尸','PSYCHOPATH':'狂暴尸'}
    rows=[]
    for row in data['ordinary']:
        opts='、'.join(f"{name(x['material'])} {x['min']}–{x['max']} 个（权重 {x['weight']}%）" for x in row['options'])
        rows.append(f"<tr><td>{E(labels.get(row['variant'],row['variant']))} <small>{E(row['variant'])}</small></td><td>{E(row['chancePercent'])}%</td><td>每 {E(row['pityEvery'])} 次有效同类击杀</td><td>{E(opts)}</td></tr>")
    return '<section class="section"><h2>僵尸资源战利品</h2><p>在原有掉落以外，每次符合条件的直接战斗可获得一组材料；保底按已有有效同类击杀序号计算。各变种只在实际开放的时代出现，主世界与资源世界内的普通僵尸共用每日40次有效击杀额度及保底；刷怪塔和环境击杀不会触发新增奖励。精英的材料组必出，首领保留原奖励优先和领取容量规则；材料组有 '+E(data['eventDoubleChance'])+'% 的翻倍机会。</p><div class="table-wrap"><table><thead><tr><th>变种</th><th>额外概率</th><th>保底</th><th>随机材料（单组，非全部）</th></tr></thead><tbody>'+''.join(rows)+'</tbody></table></div></section>'
def mechanics_extra():
    return '''<section class="section"><h2>新增玩法</h2><p>每章逐步推进普通尸群警戒；原版黑暗刷怪塔、领地传送点及现有私人营地规则保留。正常刷怪塔仍需玩家与出生平台保持至少24格距离。</p><p>普通怪物、精英、首领与区域事件的新增战利品遵守实际战斗门槛。精英和首领按实际有效伤害登记个人战利品，在奖励中心领取。精英保证3瓶研究经验瓶（各21点）、战斗补给；首领保证4瓶精炼经验瓶（各42点）、3钻石与金苹果，并有额外稀有掉落机会。原版普通怪物掉落不变。周常和远征完成后可领取活动科技箱，连续两次普通结果后有合格进阶候选则第三次必出；同时可补领遗漏的普通章节纪念品、章节宠物或普通坐骑资格，不重发排名奖励。节日与巡回旅人属于可选活动，不阻挡世界主线。</p><p>领地原生传送点保留，公用/私用点共用原生配额。公共航线和坐标券是单次消耗的不同奖励，使用方式见<a href="/guide/travel.html#travel">权益券指南</a>。</p></section>'''+combat_salvage_rules()
def start(content):
    return (content.replace('选「个人任务与委托」，接取失联第一夜。','打开手册中的「世界主线」查看全服目标；在「我的任务」接取失联第一夜（/menu tasks）。个人剧情与全服主线各自推进。')
        .replace('在 <code>/menu</code> 的「个人任务与委托」和「世界复兴」中查看今日委托与全服篇章（也可用 <code>/wq daily</code>、<code>/wq world</code>）。','打开 <code>/menu today</code> 查看今日委托，<code>/menu events</code> 查看活动；首页「个人下一步」与「世界主线」分开显示。已接任务的当前目标可以直接在首页查看；也可固定自己想做的任务。')
        .replace('用 <code>/menu</code>「科技工坊」或 <code>/sf guide</code>','用 <code>/menu tech</code> 或 <code>/sf guide</code>')
        .replace('补给站、信号站探索','联络员附近、已公开的信号站探索')
        .replace('补给站 <code>13,72,12</code>','联络员附近 <code>13,72,12</code>')
        .replace('打开 <code>/menu</code> 查看公告与网页指南。','用 <code>/cmd</code> 查询中文指令；网页公告在首页。')
        .replace('<br/>冰封矿井 <code>544,-5,-1168</code>（地下）','<br/>后续远征地点按主线线索逐步开放'))

def play(game=None):
    from game_pages import disclosure,quest_daily_overview
    basics='''<section class="section"><h2>在游戏里找到下一步</h2><ol>
<li><code>/menu</code> 打开行动面板，查看当前世界目标、个人下一步、待领与开放活动。</li>
<li><code>/menu tasks</code> 查看已接、可接及前置；<code>/menu today</code> 查看今日委托。</li>
<li><code>/menu events</code> 查看活动机会、截止和领取条件；<code>/menu contribution</code> 查看本章个人贡献预估。</li>
</ol><p>实际进度、是否可接和已亲访站点在游戏内按本人状态显示。</p></section>'''
    if not game or not game.get('p3_plan'):return basics
    s='<div class="task-overview-grid">'+chapter_context(game['p3_plan'],'play')+quest_daily_overview(game)
    s+='<article class="overview-card"><h2>区域复兴</h2><p id="regions-fresh" class="small">等待区域状态更新。</p><div id="world-regions" data-summary="true"></div><p><a class="action-link" href="/guide/regions.html">查看区域目标与坐标 →</a></p></article>'
    s+='<article class="overview-card" id="home-activity"><h2>进行中活动</h2><p class="small" id="event-fresh">等待活动同步</p><div id="active-events" data-summary="true"></div><p><a class="action-link" id="home-event-link" href="/guide/events.html">查看事件与活动 →</a></p></article></div>'
    return s+disclosure('游戏内任务与贡献查询用法',basics)
