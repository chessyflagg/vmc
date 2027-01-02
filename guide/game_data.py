"""公开游戏百科：从正式配置提取白名单字段；不读取玩家任务数据或输出身份。"""
from pathlib import Path
import re,json,hashlib,uuid,time,datetime,gzip,csv,io,zipfile
from zoneinfo import ZoneInfo
ZONE=ZoneInfo("Asia/Shanghai")
MATERIALS=dict(x.split("=") for x in """BAKED_POTATO=烤马铃薯 BREAD=面包 COAL=煤炭 COPPER_INGOT=铜锭 FERMENTED_SPIDER_EYE=发酵蛛眼 GOLDEN_CARROT=金胡萝卜 GOLD_INGOT=金锭 ICE_BALL=冰球 IRON_INGOT=铁锭 LEATHER=皮革 PAPER=纸 REDSTONE=红石 ROTTEN_FLESH=腐肉 SHIELD=盾牌 STRING=线 TORCH=火把 COBBLESTONE=圆石 GLASS_BOTTLE=玻璃瓶 OAK_PLANKS=橡木木板 LANTERN=灯笼 STONE_BRICKS=石砖 OAK_BOAT=橡木船 COOKED_BEEF=熟牛肉 CARVED_PUMPKIN=雕刻南瓜 WHITE_BANNER=白色旗帜 YELLOW_BANNER=黄色旗帜 RED_BANNER=红色旗帜 GRAY_BANNER=灰色旗帜 GREEN_BANNER=绿色旗帜 ORANGE_BANNER=橙色旗帜 PURPLE_BANNER=紫色旗帜 GOLDEN_APPLE=金苹果 BLAZE_POWDER=烈焰粉 HONEY_BOTTLE=蜂蜜瓶 DIAMOND=钻石 BASIC_CIRCUIT_BOARD=基础电路板""".split())
KINDS={'donate':'交付物资','sf':'交付科技物品','medicine':'交付药品','place':'放置方块','sfplace':'安装科技机器','harvest':'收获成熟作物','kill':'击败指定敌人','visit':'实地调查','airdrop':'回收空投','voyage':'驾驶船只航行'}
CATEGORIES={'weekly':'世界周常','festival':'节日活动','expedition':'区域远征','incident':'突发事件','boss':'首领挑战'}
MATERIALS.update(dict(EXPERIENCE_BOTTLE='经验瓶',FIREWORK_ROCKET='烟花火箭',ITEM_FRAME='物品展示框',LEATHER_CHESTPLATE='皮革外套',CAMPFIRE='营火',BONE='骨头',GUNPOWDER='火药',ARROW='箭',IRON_PICKAXE='铁镐',IRON_AXE='铁斧'))
# Player-visible vanilla material names in the live chapter reward tables.
MATERIALS.update(dict(LAPIS_LAZULI='青金石',WHEAT_SEEDS='小麦种子',COOKED_CHICKEN='熟鸡肉',BARREL='木桶',BLACK_BANNER='黑色旗帜',BLAST_FURNACE='高炉',BLUE_BANNER='蓝色旗帜',BONE_MEAL='骨粉',BOW='弓',CHEST='箱子',COMPASS='指南针',CYAN_BANNER='青色旗帜',DIAMOND_AXE='钻石斧',DIAMOND_CHESTPLATE='钻石胸甲',DIAMOND_HELMET='钻石头盔',DIAMOND_LEGGINGS='钻石护腿',DIAMOND_PICKAXE='钻石镐',DIAMOND_SWORD='钻石剑',HOPPER='漏斗',IRON_BOOTS='铁靴子',IRON_CHESTPLATE='铁胸甲',IRON_HELMET='铁头盔',IRON_HOE='铁锄',IRON_SHOVEL='铁锹',LEATHER_BOOTS='皮革靴子',LIGHT_BLUE_BANNER='淡蓝色旗帜',OBSERVER='侦测器',PISTON='活塞',REDSTONE_LAMP='红石灯',REPEATER='红石中继器',SHEARS='剪刀',SMITHING_TABLE='锻造台'))
MATERIALS.update(dict(AMETHYST_SHARD='紫水晶碎片',BUCKET='桶',CROSSBOW='弩',DIAMOND_BOOTS='钻石靴子',DIAMOND_HORSE_ARMOR='钻石马铠',DIAMOND_SHOVEL='钻石锹',DONKEY_SPAWN_EGG='驴刷怪蛋',FLINT_AND_STEEL='打火石',GLOW_ITEM_FRAME='发光物品展示框',GOLDEN_HORSE_ARMOR='金马铠',HORSE_SPAWN_EGG='马刷怪蛋',IRON_HORSE_ARMOR='铁马铠',IRON_LEGGINGS='铁护腿',MULE_SPAWN_EGG='骡刷怪蛋',SADDLE='马鞍',SMOKER='烟熏炉',SPYGLASS='望远镜',WATER_BUCKET='水桶',BELL='钟',CAKE='蛋糕',GOAT_HORN='山羊角',PUMPKIN_PIE='南瓜派',FISHING_ROD='钓鱼竿',BOOK='书',COPPER_BULB='铜灯',END_ROD='末地烛',DRAGON_BREATH='龙息',HAY_BLOCK='干草块',WHITE_SHULKER_BOX='白色潜影盒',ANVIL='铁砧'))
MATERIALS.update(dict(IRON_SWORD='铁剑',SPIDER_EYE='蜘蛛眼',FURNACE='熔炉',CRAFTING_TABLE='工作台',COAL_ORE='普通煤矿石',IRON_ORE='普通铁矿石',REDSTONE_BLOCK='红石块',OAK_FENCE='橡木栅栏'))
MATERIALS.update(dict(ENDER_PEARL='末影珍珠',EMERALD='绿宝石',NETHERITE_SCRAP='下界合金碎片',TOTEM_OF_UNDYING='不死图腾',NETHERITE_INGOT='下界合金锭',ENCHANTED_GOLDEN_APPLE='附魔金苹果',DIAMOND_BLOCK='钻石块',NETHERITE_UPGRADE_SMITHING_TEMPLATE='下界合金升级锻造模板',BEACON='信标',SHULKER_BOX='潜影盒',NETHERITE_SWORD='下界合金剑',NETHERITE_CHESTPLATE='下界合金胸甲',ELYTRA='鞘翅',HEAVY_CORE='沉重核心',MACE='重锤',NETHERITE_HELMET='下界合金头盔'))
MATERIALS.update(dict(RAW_COPPER='粗铜',RAW_GOLD='粗金',RAW_IRON='粗铁',DISPENSER='发射器',IRON_NUGGET='铁粒'))
MATERIALS.update(dict(FEATHER="羽毛",INK_SAC="墨囊",HONEY_BOTTLE="蜂蜜瓶",FERMENTED_SPIDER_EYE="发酵蛛眼",PRISMARINE_SHARD="海晶碎片"))
def material(k):return MATERIALS.get(k.replace('sf:',''),k)
def airdrop_item(i):
    if not isinstance(i,dict):return None
    key=str(i.get('id','')).removeprefix('minecraft:').upper()
    if not re.fullmatch('[A-Z0-9_]+',key):return None
    count=int(i.get('count',1))
    if not 1<=count<=64:return None
    label=material(key)
    custom=str((i.get('components') or {}).get('minecraft:custom_data',''))
    if key=='EXPERIENCE_BOTTLE':
        if re.search(r'wasteland:task_xp_bottle.{1,5}research',custom):label='研究经验瓶（21点）'
        elif re.search(r'wasteland:task_xp_bottle.{1,5}refined',custom):label='精炼经验瓶（42点）'
    return dict(name=label,amount=count)
def text(s):return re.sub(r'§[0-9a-fk-or]|&[0-9a-fk-or]','',str(s),flags=re.I)
def props(path):
    # Java Properties.store writes one escaped field per line.
    def unescape(s):
        def conv(m):
            t=m.group(1)
            if t.startswith('u') and len(t)==5:return chr(int(t[1:],16))
            return {'t':'\t','r':'\r','n':'\n','f':'\f'}.get(t,t)
        return re.sub(r'\\(u[0-9a-fA-F]{4}|.)',conv,s)
    data={}
    for line in path.read_text(encoding='iso-8859-1').splitlines():
        if not line or line.startswith(('#','!')):continue
        if '=' not in line:raise ValueError('unsupported properties record')
        k,v=line.split('=',1);data[unescape(k)]=unescape(v)
    return data
def plan(path):
    chapters=[];ids=set()
    raw=path.read_text()
    for row in raw.splitlines():
        if not row or row.startswith('#'):continue
        a=row.split('|')
        if a[0]=='C' and len(a)==5:
            i,e=int(a[1]),int(a[2]);pre=[int(x) for x in a[4].split(',') if x]
            assert i==len(chapters)+1 and 1<=e<=4 and all(0<p<i and chapters[p-1]['era']==e for p in pre)
            chapters.append(dict(id=i,era=e,title=a[3],pre=pre,goals=[]))
        elif a[0]=='G' and len(a)==7:
            ch,key,title,kind,arg,target=int(a[1]),a[2],a[3],a[4],a[5],int(a[6])
            assert key not in ids and re.fullmatch('[a-z0-9_]{1,48}',key) and kind in KINDS and 0<target<=100000 and 1<=ch<=len(chapters)
            ids.add(key);chapters[ch-1]['goals'].append(dict(id=key,title=title,kind=kind,arg=arg,target=target))
        else:raise ValueError('invalid plan')
    assert len(chapters)==16 and all(c['goals'] for c in chapters)
    # Match Java record/list toString used by CampaignPlan.fingerprint exactly.
    def jr(g,i):return f'Goal[chapter={i}, key={g["id"]}, title={g["title"]}, kind={g["kind"]}, arg={g["arg"]}, target={g["target"]}]'
    def cr(c):
        return f'Chapter[id={c["id"]}, era={c["era"]-1}, title={c["title"]}, prerequisites={c["pre"]}, goals=['+', '.join(jr(g,c['id']) for g in c['goals'])+']]'
    canonical='['+', '.join(cr(c) for c in chapters)+']'
    fingerprint=str(uuid.UUID(bytes=hashlib.md5(canonical.encode()).digest(),version=3))
    return chapters,fingerprint,hashlib.sha256(raw.encode()).hexdigest()
def chapter_rewards(game,chapters):
    """Read only the three public rule tables from the *deployed* JAR; not receipt or player data."""
    jars=list((game/'plugins').glob('WastelandProgression*.jar'))
    if len(jars)!=1:raise ValueError('expected one deployed WastelandProgression JAR')
    with zipfile.ZipFile(jars[0]) as z:
        def rows(n):
            return list(csv.DictReader(io.StringIO(z.read(n).decode('utf-8')),delimiter='\t'))
        weights=rows('p2a-weights.tsv');pools=rows('p2a-pools.tsv');choices=rows('p2a-choices.tsv')
    goals={g['id']:(c,g) for c in chapters for g in c['goals']}
    seen=set()
    for c in chapters:c['reward']={'pool':{},'choices':{'STANDARD':{},'MAJOR':{}}}
    def positive(v):
        v=int(v)
        if v<1:raise ValueError('non-positive reward value')
        return v
    def name(k):
        if k not in MATERIALS:raise ValueError('untranslated reward material: '+k)
        return material(k)
    for r in weights:
        gid=r['goal_id'];c,g=goals[gid]
        assert gid not in seen and int(r['chapter'])==c['id'] and int(r['target'])==g['target'] and r['kind']==g['kind']
        seen.add(gid);g['reward_weight']=positive(r['weight_pct'])
    assert seen==set(goals)
    for c in chapters:assert sum(g['reward_weight'] for g in c['goals'])==100
    for r in pools:
        c=chapters[int(r['chapter'])-1];assert c['id']==int(r['chapter'])
        m=name(r['material']);assert m not in c['reward']['pool']
        c['reward']['pool'][m]=positive(r['quantity'])
    for r in choices:
        c=chapters[int(r['chapter'])-1];assert c['id']==int(r['chapter'])
        tier,choice=r['tier'],r['choice'];opts=c['reward']['choices'][tier]
        assert choice in ('engineering','equipment','memorial') and choice not in opts
        it={}
        for pair in r['items'].split():
            k,v=pair.split(':');m=name(k);assert m not in it
            it[m]=positive(v)
        assert it
        opts[choice]={'name':r['name'],'items':it}
    for c in chapters:
        assert c['reward']['pool'] and all(set(opts)=={'engineering','equipment','memorial'} for opts in c['reward']['choices'].values())
    return True
NEWYEAR_KEY='festival-newyear2027-2026-12-31'
NEWYEAR_GOALS=(('ny27_v1_liaison','visit','11,72,13,4',1),('ny27_v1_lantern','donate','LANTERN',6),('ny27_v1_patrol','kill','managed',8),('ny27_v1_dawn','visit','10,73,12,4',1))
NEWYEAR_LABELS={'ny27_v1_liaison':'接收迎新广播（联络员 11,72,13）','ny27_v1_lantern':'点亮营地 · 提交灯笼（联络员附近 13,72,12）','ny27_v1_patrol':'巡夜守护 · 主世界击败感染者','ny27_v1_dawn':'复兴纪念碑 · 曙光宣告（10,73,12；完成其余目标后现场登记）'}
def newyear_policy(game,progression_jar=None):
    files=[Path(progression_jar)] if progression_jar is not None else list((game/'plugins').glob('WastelandProgression*.jar'))
    if len(files)!=1:return None
    with zipfile.ZipFile(files[0]) as z:
        if 'newyear-2027-v1.properties' not in z.namelist():return None
        values=dict(line.split('=',1) for line in z.read('newyear-2027-v1.properties').decode('ascii').splitlines() if line)
    weights={k.removeprefix('weight.'):int(v) for k,v in values.items() if k.startswith('weight.')}
    pack={k.removeprefix('pack.'):int(v) for k,v in values.items() if k.startswith('pack.')}
    if set(weights)!={g[0] for g in NEWYEAR_GOALS} or sum(weights.values())!=100 or min(weights.values())<1 or set(pack)!={'CLOCK','FIREWORK_ROCKET'} or pack['CLOCK']!=1 or not 1<=pack['FIREWORK_ROCKET']<=64 or len(values)!=6:raise ValueError('invalid newyear policy')
    return dict(weights=weights,pack=pack)
def spring_policy(game,progression_jar=None):
    files=[Path(progression_jar)] if progression_jar is not None else list((game/'plugins').glob('WastelandProgression*.jar'))
    if len(files)!=1:return {}
    with zipfile.ZipFile(files[0]) as z:
        name='spring-2027-v1.properties'
        if name not in z.namelist():return {}
        values=dict(line.split('=',1) for line in z.read(name).decode('ascii').splitlines() if line and not line.startswith('#'))
    if set(values)!={'pack.LANTERN','pack.FIREWORK_ROCKET'}:raise ValueError('invalid spring policy')
    out={k[5:]:int(v) for k,v in values.items()}
    if out['LANTERN']!=1 or not 1<=out['FIREWORK_ROCKET']<=64:raise ValueError('invalid spring pack')
    return out

def activity_weights(game,progression_jar=None,policy="activity-v1"):
    files=[Path(progression_jar)] if progression_jar is not None else list((game/'plugins').glob('WastelandProgression*.jar'))
    if len(files)!=1:return {}
    with zipfile.ZipFile(files[0]) as z:
        name=policy.replace('activity-','activity-policy-',1)+'.properties'
        if name not in z.namelist():return {}
        values=dict(line.split('=',1) for line in z.read(name).decode('ascii').splitlines() if line and not line.startswith('#'))
    if values.pop('policy')!=policy:raise ValueError('activity policy')
    out={k:dict((a,int(b)) for a,b in (x.split(':',1) for x in v.split(','))) for k,v in values.items()}
    if any(sum(w.values())!=100 or min(w.values())<1 for w in out.values()):raise ValueError('activity weights')
    return out
# Special scenes use dedicated frozen goals and their original reward template.
# B3 coordinates are private until an open frozen cycle and a fresh public region export both permit disclosure.
B23_SCENES={
    'blackout_stabilization':dict(title='电网故障 · 紧急稳压',flag='special-blackout-stabilization-enabled',alias='blackout',state='grid-state',goals=(
        ('i2_grid_inspect','action','-53,76,34,8',1,'西部复兴工坊 · 检查稳压设施'),
        ('i2_grid_wire','donate','REDSTONE',6,'交付 红石'),
        ('i2_grid_copper','donate','COPPER_INGOT',4,'交付 铜锭'),
        ('i2_grid_defend','combat','-53,76,34,12',1000,'报名并守住校准点'),
        ('i2_grid_calibrate','action','-53,76,34,8',1,'现场校准并确认恢复'))),
    'frost_sample':dict(title='北境告警 · 冻尸样本',flag='special-frost-sample-enabled',alias='frost_alert',state='frost-state',site_gate='special-frost-site-verified',goals=(
        ('i2_frost_inspect','action','-168,107,-172,4',1,'北境前哨 · 调查异常踪迹'),
        ('i2_frost_fuel','donate','COAL',12,'交付 煤炭'),
        ('i2_frost_battle','combat','-168,107,-172,12',1000,'报名并击退冻尸巡群'),
        ('i2_frost_sample','action','-174,107,-176,3',1,'前往第二采样点 · 密封样本'))),
}
DEEP_RELAY=dict(title='重返失联运输线',flag='special-deep-relay-enabled',alias='relay',state='relay-state',site_gate='special-relay-site-verified',goals=(
    ('i2_relay_records','action','-53,76,34,8',1,'西部复兴工坊 · 检查运输记录'),
    ('i2_relay_route','action','190,64,158,8',1,'抵达开放的应急哨站 · 核对路标'),
    ('i2_relay_wire','donate','REDSTONE',12,'交付 红石'),
    ('i2_relay_copper','donate','COPPER_INGOT',8,'交付 铜锭'),
    ('i2_relay_intercept','combat','190,64,158,12',1000,'报名并击退运输线拦截者'),
    ('i2_relay_recover','action','190,64,158,8',1,'应急哨站 · 交接补给')))
FOREMAN_TITLE='失控的工坊监工'
FOREMAN_GOALS=(('i2_boss_defeat','kill','boss-event',1000),)
SCENE_TEMPLATES={**B23_SCENES,'deep_relay':DEEP_RELAY}
B23_BY_TITLE={m['title']:m for m in B23_SCENES.values()}
B23_GOALS={g[0]:(g[1],g[2],g[4]) for m in SCENE_TEMPLATES.values() for g in m['goals']}
def scene_template_enabled(flags,m):
    return flags.get(m['flag']) is True and (not m.get('site_gate') or flags.get(m['site_gate']) is True)
def event_label(kind,arg,goal_id='',frost_location_public=False,relay_location_public=False,regional_location_public=False):
    if kind=='visit' and goal_id=='regional_survey':
        if regional_location_public:
            x,y,z,r=arg.split(',');return f'已复兴区域调查（{x},{y},{z}；{r}格内登记）'
        return '前往已复兴区域登记（具体地点见当期活动）'
    if goal_id in NEWYEAR_LABELS:return NEWYEAR_LABELS[goal_id]
    phase=goal_id.removeprefix('i2_')
    g=B23_GOALS.get('i2_'+phase)
    if g and (kind,arg)==g[:2]:
        # B2 uses an already public workshop; B3 opens under the current-cycle gate below.
        if kind in ('action','combat') and (phase.startswith('grid_') or phase=='relay_records' or (phase.startswith('frost_') and frost_location_public) or (phase.startswith('relay_') and relay_location_public)):
            x,y,z,radius=arg.split(',')
            return g[2]+f'（{x},{y},{z}；{radius}格内）'
        return g[2]
    if kind=='action' and arg=='36,72,36,8':
        if phase=='clue':return '在旧信号站（36,72,36）调查线索'
        if phase=='recover':return '在现场回收补给'
        if phase=='rescue_signal':return '在旧信号站（36,72,36）接通求救广播'
        if phase=='rescue_evac':return '在现场确认撤离'
    if kind=='combat' and arg=='36,72,36,12' and phase in ('intercept','rescue_battle'):return '报名并击退'+('救援' if phase=='rescue_battle' else '拦截')+'感染者'
    final={'rescue_return_v3':'返回营地 · 撤离登记','repair_confirm_v3':'旧信号站 · 复核应急修复','patrol_recover_v3':'巡逻点 · 回收物资登记'}.get(goal_id.removeprefix('i2_'))
    if kind=='visit' and final:return final+'（完成其余目标后现场登记）' 
    if kind=='donate':return '交付 '+material(arg)
    if kind=='visit':
        p=arg.split(',')
        if p[:3]==['11','72','13']:return '联络员附近（11,72,13）'
        if p[:3]==['10','73','12']:return '调查营地纪念碑（10,73,12）'
        if p[:3]==['36','72','36']:return '调查信号站（36,72,36）'
        if p[:3]==['544','-5','-1168']:return '调查冰封矿井（544,-5,-1168）'
        return '抵达任务指定地点'
    if kind=='kill' and goal_id=='i2_boss_defeat' and arg=='boss-event':return '击退工坊监工及其护卫'
    if kind=='kill':return ('击败冻尸' if arg.startswith('frost') else '击退防守事件感染者' if arg=='defense-event' else '击败感染者')+('（调查地点附近64格内）' if arg.endswith('_local') else '')
    if kind=='research':return '登记基础能源研究'
    if kind=='harvest':return '收割成熟作物 '+material(arg)
    if kind=='boat':return '驾船通过不同水域区块'
    raise ValueError('unknown event kind')
def public_event_progress(kind,count,target):
    # The 1000 internal combat units are contribution accounting, not a kill target.
    if kind=='combat' and target==1000:return int(count==target),1
    return count,target
def event_material(key,rich=False):
    return '研究经验瓶（21点）' if rich and key=='EXPERIENCE_BOTTLE' else material(key)
def material_items(items):
    return [f'{material(i["type"])} ×{int(i.get("amount",1))}' for i in items]
def public_location_text(s):
    return re.sub(r'[（(]?\s*-?\d+\s*[,，]\s*-?\d+\s*[,，]\s*-?\d+\s*[）)]?', '', text(s)).strip()
def quest_stage(st):
    # The public guide never exports password phrases or undiscovered point coordinates.
    out=[]
    for key,label in [('items-to-craft','合成'),('items-to-smelt','冶炼后手取')]:
        if st.get(key):out.append(label+'：'+'、'.join(material_items(st[key])))
    for prefix,label in [('break-block','挖掘'),('place-block','放置')]:
        if st.get(prefix+'-names'):
            names=st[prefix+'-names'];amounts=st.get(prefix+'-amounts',[])
            assert len(names)==len(amounts)
            out.append(label+'：'+'、'.join(f'{material(k)} ×{int(n)}' for k,n in zip(names,amounts)))
    if st.get('mobs-to-kill'):
        mobs={'ZOMBIE':'僵尸','FROSTBITE':'冻尸（原生）'}
        assert len(st['mobs-to-kill'])==len(st.get('mob-amounts',[]))
        out.append('击败：'+'、'.join(f'{mobs.get(k,k)} ×{int(n)}' for k,n in zip(st['mobs-to-kill'],st['mob-amounts'])))
    if st.get('fish-to-catch'):out.append(f'钓鱼 ×{int(st["fish-to-catch"])}')
    if st.get('locations-to-reach'):
        known=[]
        for i,loc in enumerate(st['locations-to-reach']):
            names=st.get('reach-location-names',[])
            parts=str(loc).split()
            if parts==['wasteland','13','72','12']:known.append('联络员附近（'+','.join(parts[1:])+ '）')
            elif parts==['wasteland','36','72','36'] and not (st.get('password-phrases') or st.get('password-displays')):known.append('旧信号站（'+','.join(parts[1:])+ '）')
            else:known.append(public_location_text(names[i]) if i<len(names) else '任务日志指定地点')
        out.append('到达：'+'、'.join(known).strip('、')+'；其他地点坐标以游戏内线索为准')
    if st.get('password-phrases') or st.get('password-displays'):out.append('按游戏内提示查找并输入暗号。')
    return '；'.join(out) if out else '按游戏内任务日志完成本阶段。'
def death_rules(game):
    rules={}
    for dim in ('overworld','the_nether','the_end'):
        path=game/'wasteland/dimensions/minecraft'/dim/'data/minecraft/game_rules.dat'
        try:
            raw=gzip.decompress(path.read_bytes())
            key=b'\x01\x00\x18minecraft:keep_inventory'
            if raw.count(key)!=1:raise ValueError('unexpected gamerule')
            value=raw[raw.index(key)+len(key)]
            rules[dim]=bool(value) if value in (0,1) else None
        except (OSError,ValueError,IndexError):rules[dim]=None
    return rules
def death_text(rules):
    names={'overworld':'主世界','the_nether':'下界','the_end':'末地'}
    return '；'.join(names[k]+'死亡'+('保留背包和装备' if v is True else '按原版掉落' if v is False else '保留规则待核实') for k,v in rules.items())+'。'
def daily_coupon_policy(game, progression_jar=None):
    files=[Path(progression_jar)] if progression_jar is not None else list((game/'plugins').glob('WastelandProgression*.jar'))
    if len(files)!=1:return {}
    with zipfile.ZipFile(files[0]) as z:
        try:raw=z.read('daily-coupon-policy.properties').decode('ascii')
        except KeyError:return {} # Legacy installed version has no single-source published policy yet.
    data=dict(line.split('=',1) for line in raw.splitlines() if line.strip() and not line.startswith('#'))
    assert set(data)=={'policy-version','TPA_COOLDOWN_COUPON','PUBLIC_ROUTE_COUPON'} and data['policy-version']=='1'
    result={k:int(v) for k,v in data.items() if k!='policy-version'}
    assert all(1<=v<=64 for v in result.values())
    return result
def resource_public(flags):
    """Public policy only; no world seed, live player state or private coordinates."""
    cfg=flags.get("resource-world")
    if not isinstance(cfg,dict) or cfg.get("enabled") is not True:return None
    fields={"min_chapter":("min-chapter",1,16),"radius":("radius",256,3000),"reset_days":("reset-days",7,90)}
    result={}
    for key,(label,low,high) in fields.items():
        value=cfg.get(label)
        if type(value) is not int or not low<=value<=high:return None
        result[key]=value
    return result

def resource_commands():
    return [
      dict(role="玩家",group="交通",command="/wq resource",title="资源世界",description="查看开放状态、规则、下次重置及出入入口。",keywords="采矿 资源世界 重置 策略"),
      dict(role="玩家",group="交通",command="/wq resource navigate",title="导航至联络员",description="在主世界设置指南针方向，前往联络员附近的资源世界入口。",keywords="采矿 资源世界 导航 联络员"),
      dict(role="玩家",group="交通",command="/wq resource enter",title="进入资源世界",description="联络员或本人已登记营地附近的自有领地内，开放后通过安全检查即可免费进入。",keywords="采矿 资源世界 进入"),
      dict(role="玩家",group="交通",command="/wq resource return",title="返回出发地点",description="免费返回原出发地点；不安全时回联络员附近，战斗中不得逃离。",keywords="采矿 资源世界 返回"),
      dict(role="玩家",group="交通",command="/wq resource return-contact",title="返回联络员附近",description="主动选择返回主世界联络员附近，仍需通过战斗及传送安全检查。",keywords="采矿 资源世界 返回 联络员"),
    ]

def collect(game,progression_jar=None):
    import yaml
    w=game/'plugins/WastelandProgression'
    src=w/'development-source/src/io/wasteland/progression'
    def y(p):return yaml.safe_load(p.read_text())
    def source_array(name,field):
        s=(src/name).read_text()
        m=re.search(r'\b'+field+r'\s*=\s*\{([^}]+)\}',s)
        if not m:raise ValueError('missing source array')
        return [int(a.strip()) for a in m.group(1).split(',')]
    chapters,fp,sha=plan(w/'campaign.tsv')
    ledger=props(w/'campaign-v3.properties')
    assert ledger.get('schema')=='3' and ledger.get('fingerprint')==fp,'campaign config fingerprint mismatch'
    for c in chapters:
        for g in c['goals']:
            # Publish goal title, type, target and command ID; only known public investigation coordinates.
            if g['kind']=='visit':g['where']=event_label('visit',g['arg'])
            if g['kind']=='kill' and g['arg']=='defense':g['where']='普通受管感染者，不是据点防守事件怪'
            del g['arg']
    raw=y(game/'plugins/Quests/storage/quests.yml')['quests']
    quests=[]
    for k,v in raw.items():
        assert re.fullmatch('[a-z0-9_]+',k)
        require=v.get('requirements',{})
        steps=[]
        for st in v['stages']['ordered'].values():
            steps.append(quest_stage(st))
        is_daily=k.startswith('daily_')
        q=dict(id=k,name=text(v['name']),category='daily' if is_daily else 'personal',weekday=int(k.split('_')[1]) if is_daily else None,
            intro='按游戏内任务提示寻找线索。' if any('password-phrases' in st for st in v['stages']['ordered'].values()) else public_location_text(v['ask-message']),
            steps=steps,pre=[text(raw[p]['name']) for p in require.get('quests',[])],
            requires=material_items(require.get('items',[])),consume=any(require.get('remove-items',[])),
            rewards=material_items(v.get('rewards',{}).get('items',[])),exp=int(v['rewards'].get('exp',0)),points=int(v['rewards'].get('quest-points',0)),
            repeat=int(v.get('redo-delay',0)))
        if is_daily:q['daily_family']=k.split('_alt_',1)[0]
        if k.startswith('convoy_'):
            q['intro']='区域复兴线索，请按游戏内任务提示调查。'
            # Stage projections above retain actual components, counts and safe location labels.
        quests.append(q)
    # Player-facing travel/claim fields only; never export storage or authentication.
    travel=y(game/'plugins/TPHandler/config.yml')
    land=y(game/'plugins/LandClaimPlugin/config.yml')
    travel_rules=dict(tpa_timeout=int(travel['tpa']['request-timeout-seconds']),tpa_cooldown=int(travel['tpa']['cooldown-seconds']),tpa_warmup=int(travel['tpa']['warmup-seconds']),cancel_on_move=bool(travel['teleport']['cancel-on-move']),movement_strict=str(travel['teleport'].get('movement-strict','BLOCK')).upper(),cancel_on_damage=bool(travel['teleport']['cancel-on-damage']),claim_base=int(land['limits']['chunkClaimLimit']),claim_total=int(land['limits']['maxTotalClaimLimit']),claim_members=int(land['limits']['maxClaimMembers']),claim_connected=bool(land['claiming']['requireConnectedClaims']))
    profiles=y(w/'difficulty-profiles.yml')
    flags=y(w/'config.yml') or {}
    # Mirrors the reviewed native daily completion award; never read individual receipts here.
    daily_coupons=(flags.get('season-production-daily-coupons-enabled') is True and
                   int(flags.get('season-production-daily-coupons-start-ms',0) or 0)>0)
    policy=daily_coupon_policy(game,progression_jar) if daily_coupons else {}
    entitlement_names={'TPA_COOLDOWN_COUPON':'TPA免冷却券','PUBLIC_ROUTE_COUPON':'公共航线券'}
    for q in quests:
        if q['category']=='daily' and daily_coupons:
            q['attached_rewards']=[f'{entitlement_names[k]} ×{v}' for k,v in policy.items()] if policy else ['附赠每日权益券（以游戏内实际数量为准）']
    chapter_reward_enabled=flags.get('p2a-rewards-enabled') is True
    if chapter_reward_enabled:
        chapter_rewards(game,chapters)
        # These public explanations are reviewed against the release source. Refuse stale values.
        choice=(src/'ChoiceTier.java').read_text()
        for k,v in [('STANDARD_MIN_POINTS',10),('MAJOR_MIN_POINTS',35)]:
            if not re.search(r'\b'+k+r'\s*=\s*'+str(v)+r'\s*;',choice):raise ValueError('chapter choice threshold changed; review guide/game_pages.py')

    farm_balance=flags.get('spawn-farm-balance-enabled') is True
    activity_bonus=flags.get('activity-bonus-enabled') is True
    defense_events=flags.get('defense-events-enabled') is True
    production_season=flags.get('season-production-active') is True
    workshop_defense=flags.get('special-workshop-defense-enabled') is True
    if defense_events:
        defense=re.sub(r'\s+','',(src/'DefensePlan.java').read_text())
        expected=('JOIN_MS=20_000L,TTL_MS=240_000L,RETRY_MS=15*60_000L', 'waves=newint[]{2,3,3,4}[era],perWave=Math.min(6,2+era+Math.min(2,players-1))', 'Map.of("IRON_INGOT",8+era*6+players*2,"TORCH",16+era*8,"COOKED_BEEF",8+era*4,"EXPERIENCE_BOTTLE",4+era*3)')
        if not re.search(r'JOIN_LIMIT=4(?:;|,)',defense) or not all(x in defense for x in expected):raise ValueError('defense rules changed; review guide/game_pages.py')
        if any(g.get('arg') in ('managed_local','frost_local') for v in y(w/'event-rules.yml')['incidents'].values() for g in v['goals'].values()):
            ledger=re.sub(r'\s+','',(src/'ExpansionLedger.java').read_text())
            event=re.sub(r'\s+','',(src/'DefenseEvent.java').read_text())
            if not all(x in defense for x in ('SCORE_TOTAL=1000;', '700L*damageUnits.getOrDefault(p,0)*kills.size()+300L*killCounts.getOrDefault(p,0)*totalDamage', 'intleft=SCORE_TOTAL;')) or 'defenseScoreGoal(g)?100:' not in ledger or 'EventUpgradePolicy.createV2()&&!trackCore&&round.wave+1==round.plan.waves()&&ids.isEmpty()' not in event:
                raise ValueError('upgraded defense rules changed; review guide/game_pages.py')


    chapter_pressure=None
    if flags.get('chapter-pressure-enabled') is True:
        cp=(src/'ChapterPressure.java').read_text()
        def grid(field):
            m=re.search(r'\b'+field+r'\s*=\s*\{(.*?)\};',cp,re.S)
            assert m,field
            a=[[int(n.strip()) for n in row.split(',')] for row in re.findall(r'\{([^{}]+)\}',m.group(1))]
            assert len(a)==4 and all(len(r)==4 and all(n>0 for n in r) for r in a)
            return a
        chapter_pressure=dict(horde_caps=grid('HORDE_CAP'),wave_caps=grid('WAVE_CAP'))
    limits=source_array('SpawnBalance.java','LIMIT');periods=source_array('SpawnBalance.java','FARM_PERIOD' if farm_balance else 'PERIOD')
    supply=(src/'SupplyEvents.java').read_text();intervals=[int(x) for x in re.search(r'new int\[\]\{([^}]+)\}',supply).group(1).split(',')]
    inf=y(game/'plugins/xApocalypse/infection.yml')
    ad=y(game/'plugins/AirdropPro/config.yml')
    ad_loot=y(game/'plugins/AirdropPro/loot.yml').get('tiers',{})
    difficulty=[]
    for i in range(4):
        p=profiles[f'era-{i+1}'];a=p['apocalypse'];z=a['zombie-settings'];h=a['apocalypse-settings'];b=a['bloodmoon']
        difficulty.append(dict(era=i+1,natural=limits[i],period=periods[i],cap=a['performance']['max-total-zombies'],horde_ticks=h['spawn-rate'],base=h['base-horde-size'],maximum=h['max-single-horde-size'],health=z['health'],damage=z['damage'],speed=z['speed'],bite=p['infection']['bite-chances']['ZOMBIE'],bloodmoon=b['enabled'],bloodmoon_days=b['interval-days'],bloodmoon_multipliers=b['multipliers'],supply_minutes=intervals[i],weights=a['zombie-classes']['weights']))
    medicines=[]
    for k,v in inf['items'].items():
        r=v['recipe'];ingredients=[]
        for symbol,mat in r['ingredients'].items():
            count=sum(row.count(symbol) for row in r['shape'])
            if count:ingredients.append(f'{material(mat)} ×{count}')
        medicines.append(dict(id=k,name=text(v['display-name']),ingredients=ingredients,shapeless=bool(r['shapeless']),shape=r['shape'] if not r['shapeless'] else [],symbols={k:material(v) for k,v in r['ingredients'].items()},effect=v['effect']))
    events=[]
    loop=y(w/"loop-rewards.yml") if flags.get("loop-rewards-enabled") is True else {}
    route_coupon_start=int(flags.get('season-production-daily-coupons-start-ms',0) or 0) if flags.get('season-production-travel-coupons') is True else 0
    incident_rules=y(w/'event-rules.yml')['incidents']
    upgraded_events=any(g.get('arg') in ('managed_local','frost_local') for v in incident_rules.values() for g in v['goals'].values())
    defense_reward=loop.get('defense',{})
    defense_personal='、'.join(f'{event_material(k,True)} ×{int(n)}' for k,n in defense_reward.get('pack',{}).items())
    if defense_reward.get('display'):defense_personal+='；专属纪念物：'+material(defense_reward['display'])
    defense_coupons=int(defense_reward.get('coupons',0))
    if defense_coupons and flags.get('loop-reward-coupons-enabled') is True:defense_personal+=f'；TPA免冷却券 ×{defense_coupons}'
    if defense_coupons and route_coupon_start>0:defense_personal+=f'；公共航线券 ×{defense_coupons}'
    defense_shared={event_material(k,True):int(n) for k,n in defense_reward.get('bonus-pool',{}).items()}
    ny_policy=newyear_policy(game,progression_jar)
    activity_policy=activity_weights(game,progression_jar) if flags.get("activity-policy-v1-enabled") is True else {}
    special_investigation=flags.get('special-supply-investigation-enabled') is True
    special_wireless_rescue=flags.get('special-wireless-rescue-enabled') is True
    scene_templates={'supply_investigation':(special_investigation,'roadwatch'),'wireless_rescue':(special_wireless_rescue,'sos')}
    scene_templates.update({k:(scene_template_enabled(flags,m),m['alias']) for k,m in SCENE_TEMPLATES.items()})
    # The game only enables the upgraded relay when the original frozen pack contains one compass.
    if loop.get('expeditions',{}).get('relay',{}).get('pack',{}).get('COMPASS')!=1:scene_templates['deep_relay']=(False,'relay')
    special_scene_availability={k:enabled for k,(enabled,_) in scene_templates.items()}
    foreman_enabled=flags.get('special-foreman-boss-enabled') is True
    special_scene_availability['foreman_boss']=foreman_enabled
    special_weights=activity_weights(game,progression_jar,'activity-v2') if foreman_enabled or any(v[0] for v in scene_templates.values()) else {}
    if any(enabled and ('expedition.' if name=='deep_relay' else 'incident.')+name not in special_weights for name,(enabled,_) in scene_templates.items()):raise ValueError('scene policy unavailable')
    # Boss is a separately started scene, not an extra periodic incident. The same authority as the game provides its pool.
    foreman_reward=loop.get('boss',{})
    foreman_personal='、'.join(f'{("铁甲监工铭牌" if k=="IRON_NUGGET" and foreman_reward.get("display")=="IRON_NUGGET" else event_material(k,True))} ×{int(n)}' for k,n in foreman_reward.get('pack',{}).items())
    foreman_shared={event_material(k,True):int(n) for k,n in foreman_reward.get('bonus-pool',{}).items()}
    foreman_coupons=int(foreman_reward.get('coupons',0))
    if foreman_coupons and flags.get('loop-reward-coupons-enabled') is True:foreman_personal+=f'；TPA免冷却券 ×{foreman_coupons}'
    if foreman_coupons and route_coupon_start>0:foreman_personal+=f'；公共航线券 ×{foreman_coupons}'
    if foreman_enabled and (not foreman_personal or not foreman_shared or foreman_reward.get('display')!='IRON_NUGGET' or foreman_reward.get('pack',{}).get('IRON_NUGGET')!=1):raise ValueError('foreman reward unavailable')
    for cat,file,key in [('weekly','rotation.yml','weekly'),('festival','calendar.yml','festivals'),('expedition','expeditions.yml','expeditions'),('incident','event-rules.yml','incidents')]:
        templates=y(w/file)[key]
        for eid,v in templates.items():
            special=(cat=='incident' and eid in scene_templates and eid!='deep_relay') or (cat=='expedition' and eid=='deep_relay')
            if special and not scene_templates[eid][0]:continue
            reward_template=scene_templates[eid][1] if special else eid
            v2=loop.get(key,{}).get(reward_template)
            ny=cat=='festival' and eid=='newyear2027' and str(v.get('start'))=='2026-12-31' and str(v.get('end'))=='2027-01-04' and tuple((gid,g['type'],str(g['arg']),int(g['target'])) for gid,g in v['goals'].items())==NEWYEAR_GOALS
            if ny and not ny_policy:raise ValueError('newyear template without frozen policy')
            policy_weights=(special_weights if special else activity_policy).get(cat+"."+eid,{})
            if special and set(policy_weights)!=set(v['goals']):raise ValueError('special investigation goal weights')
            if eid in SCENE_TEMPLATES and special:
                schema=tuple(('i2_'+gid,g['type'],str(g['arg']),int(g['target'])) for gid,g in v['goals'].items())
                if schema!=tuple(g[:4] for g in SCENE_TEMPLATES[eid]['goals']):raise ValueError('special scene template mismatch')
            if v2:
                reward='、'.join(f'{"2027曙光旗" if ny and k=="YELLOW_BANNER" else "运输线调查罗盘" if eid=="deep_relay" and k=="COMPASS" else event_material(k,True)} ×{int(n)}' for k,n in v2.get('pack',{}).items())
                if flags.get('loop-reward-coupons-enabled') is True and int(v2.get('coupons',0))>0:reward+=f'；TPA免冷却券 ×{int(v2["coupons"])}'
                if route_coupon_start>0 and int(v2.get('coupons',0))>0:reward+=f'；公共航线券 ×{int(v2["coupons"])}（新版周期）'
                if v2.get('display') and eid!='deep_relay':reward+='；含本期纪念物'
                if flags.get('season-production-mount-recovery') is True and cat in ('weekly','expedition','festival') and not ny:reward+='；坐骑救援券 ×1'
                bonus={event_material(k,True):int(n) for k,n in v2.get('bonus-pool',{}).items()}
            else:
                reward=f'{material(v["reward"])} ×{v["amount"]}'
                base=v if not special else templates[reward_template]
                bonus={material(k):int(n) for k,n in base.get('bonus-pool',{}).items()} if activity_bonus else {}
            events.append(dict(id=eid,category=cat,title=v['title'],era=int(v['era'])+1,start=v.get('start'),end=v.get('end'),reward=reward,bonus_pool=bonus,newyear=ny,regional_weekly=cat=='weekly' and bool(v.get('requires-region')),goals=[dict(label=event_label(g['type'],str(g['arg']),gid)+('（仅在创建时有符合条件的在线玩家已解锁基础能源研究才计入该期目标）' if cat=='incident' and upgraded_events and g['type']=='research' else '')+(f'（共享权重{ny_policy["weights"][gid]}%）' if ny else (f'（未来周期基础权重{policy_weights[gid]}%）' if gid in policy_weights else '')),target=public_event_progress(g['type'],0,int(g['target']))[1]) for gid,g in v['goals'].items()]))
    midgame={}
    jars=[Path(progression_jar)] if progression_jar is not None else list((game/'plugins').glob('WastelandProgression*.jar'))
    if len(jars)==1:
        with zipfile.ZipFile(jars[0]) as z:
            if 'midgame-guide.properties' in z.namelist():
                for line in z.read('midgame-guide.properties').decode('utf-8').splitlines():
                    if line and not line.startswith('#'):
                        k,v=line.split('=',1);midgame[k]=v
    if not (flags.get('season-production-c4-vanilla-route') is True and flags.get('season-production-c4-vanilla-furnaces')):
        midgame={k:v for k,v in midgame.items() if not k.startswith('c4_team_furnace_order.')}
    return dict(midgame_guide=midgame,resource_world=resource_public(flags),travel_rules=travel_rules,chapter_reward_enabled=chapter_reward_enabled,farm_balance=farm_balance,chapter_pressure=chapter_pressure,activity_bonus=activity_bonus,defense_events=defense_events,production_season=production_season,workshop_defense=workshop_defense,upgraded_events=upgraded_events,defense_personal=defense_personal,defense_shared=defense_shared,death_rules=death_rules(game),chapters=chapters,fingerprint=fp,campaign_sha256=sha,quests=quests,difficulty=difficulty,
        infection={k:inf[k] for k in ['total-duration-seconds','silent-seconds','shield-blocks-infection','armor-reduction-per-piece','milk-pause-seconds','golden-apple-pause-seconds']},
        infection_stages=[dict(name=k,remaining=v['start-at-seconds-remaining'],effects=v.get('potion-effects',[])) for k,v in inf['stages'].items()],
        medicines=medicines,events=events,newyear_policy=ny_policy,spring_policy=spring_policy(game,progression_jar),activity_policy=bool(activity_policy),special_investigation=special_investigation,special_wireless_rescue=special_wireless_rescue,special_scene_availability=special_scene_availability,foreman_boss=foreman_enabled,foreman_personal=foreman_personal,foreman_shared=foreman_shared,instant_tpa=flags.get("instant-tpa-coupon-enabled") is True,instant_route=flags.get("instant-route-coupon-enabled") is True,newyear_rescue=flags.get("season-production-mount-recovery") is True,route_coupon_start=route_coupon_start,airdrop=dict(despawn=ad['drops']['despawn-seconds'],tiers=[dict(tier=k,lock=v['lock-seconds'],minimum=v['min-items'],maximum=v['max-items'],loot=[x for i in ad_loot.get(k,{}).get('items',[]) if (x:=airdrop_item(i)) is not None]) for k,v in ad['tiers'].items()]))
def validate_rank_rows(rows,era=False):
    if not isinstance(rows,list) or len(rows)>100:raise ValueError('invalid rankings')
    result=[]
    for i,r in enumerate(rows):
        name=r.get('name')
        score=r.get('score')
        rank=r.get('rank')
        if not isinstance(name,str) or not name or len(name)>64 or any(ord(x)<32 for x in name):raise ValueError('rank name')
        if not isinstance(score,str) or not re.fullmatch(r'[0-9]{1,3}(?:\.[0-9]{1,2})?',score) or float(score)>(400 if era else 100):raise ValueError('rank score')
        if type(rank) is not int or rank not in ((0,i+1) if era else (i+1,)):raise ValueError('rank order')
        row=dict(name=name,score=score,rank=rank)
        if era:
            active=r.get('active');qualified=r.get('qualified')
            if type(active) is not int or type(qualified) is not int or not 0<=qualified<=active<=4:raise ValueError('rank qualification')
            row.update(active=active,qualified=qualified)
        result.append(row)
    return result

def scene_public_location(wp_dir,now,rids):
    # Existing public region exporter hides anonymous/undiscovered IDs and validates freshness.
    # A frozen incident alone is not proof that the site remains verified.
    try:
        from region_public_reader import load_runtime_export
        status,verification,transitions=load_runtime_export(wp_dir,now_epoch_sec=now)
    except (ImportError,OSError,ValueError,TypeError):
        return False
    def ready(rid):
        r=transitions.get(rid,{})
        return (verification.get(rid)=='VERIFIED' and r.get('valid') is True
                and r.get('state') in ('INVESTIGATING','REPAIRING','RESTORED')
                and r.get('operational')=='ACTIVE' and r.get('transition')=='NONE'
                and r.get('paused') is False and r.get('global_paused') is False)
    return status=='ok' and all(ready(rid) for rid in rids)
def frost_public_location(wp_dir,now):return scene_public_location(wp_dir,now,('p3_north_mine_entry',))
def relay_public_location(wp_dir,now):return scene_public_location(wp_dir,now,('candidate_w1_west_hub','candidate_s1_se_relay'))

def snapshot(game,static,now):
    w=game/'plugins/WastelandProgression'
    p3=static.get('p3_plan')
    era_ranks=[]
    if p3:
        # Native production exporter contains only aggregate counts. Fail closed instead of displaying frozen legacy progress.
        path=w/'p3-public-world.json'
        if path.is_symlink() or not path.is_file() or path.stat().st_size>1_000_000:raise ValueError('P3 projection unavailable')
        d=json.loads(path.read_text(encoding='utf-8'))
        if d.get('schema')!='p3-public-world-v1' or d.get('seasonId')!=p3['seasonId'] or d.get('catalogSha256')!=p3['catalogSha256'] or d.get('state')!='ok':raise ValueError('P3 public plan mismatch')
        check=d.get('checked_at')
        if not isinstance(check,int) or now-check>150 or now-check< -60:raise ValueError('P3 projection stale')
        e=int(d['era'])-1
        if e not in range(4):raise ValueError('P3 era')
        transition=d['transition']
        if transition not in ('NONE','REQUESTED','APPLYING'):raise ValueError('P3 transition')
        out=[];got={int(c['id']):c for c in d['chapters']}
        if set(got)!=set(range(1,17)) or len(d['chapters'])!=16:raise ValueError('P3 chapter count')
        for chapter in p3['chapters']:
            c=got[chapter['id']]; counts={}
            if c['state'] not in ('done','open','locked','paused'):raise ValueError('P3 chapter state')
            for g in chapter['goals']:
                n=c['goals'][g['id']]
                if not isinstance(n,int) or not 0<=n<=g['target']:raise ValueError('P3 count')
                counts[g['id']]=n
            if set(counts)!=set(c['goals']):raise ValueError('P3 goal drift')
            row=dict(id=chapter['id'],state=c['state'],goals=counts)
            # Only the native plugin's current actionable, public locations; never publish raw bindings.
            if c['state']=='open' and isinstance(c.get('goalPlaces'),dict):
                places={}
                by_goal={g['id']:g for g in chapter['goals']}
                for gid,rows in c['goalPlaces'].items():
                    if gid not in by_goal or counts[gid]>=by_goal[gid]['target'] or not isinstance(rows,list) or not 0<len(rows)<=16:continue
                    good=[]
                    for v in rows:
                        if not isinstance(v,dict) or set(v)!={'label','world','x','y','z'} or v['world']!='主世界':continue
                        if not isinstance(v['label'],str) or not 0<len(v['label'])<=180 or not all(type(v[k]) is int for k in ('x','y','z')):continue
                        if not (-30000000<v['x']<30000000 and -64<=v['y']<=320 and -30000000<v['z']<30000000):continue
                        good.append(v)
                    if good:places[gid]=good
                if places:row['goalPlaces']=places

            expected=p3.get('p4_versions',{}).get(str(chapter['id']))
            if expected is not None:
                actual=c.get('p4ChapterPolicySha')
                row['rewardPolicyMatches']=actual==expected if actual is not None else d.get('p4PolicySha')==expected
            if 'p4Thresholds' in c:
                ts=c['p4Thresholds']
                if not isinstance(ts,list) or len(ts)!=3 or not all(type(x) is int and 5<=x<=100 for x in ts) or ts!=sorted(ts): raise ValueError('P4 thresholds')
                row['p4Thresholds']=ts

            if 'contributionRanks' in c:
                row['contributionRanks']=validate_rank_rows(c['contributionRanks']);row['contributorCount']=int(c['contributorCount'])
                if not len(row['contributionRanks'])<=row['contributorCount']:raise ValueError('contributor count')
            if 'optionalBounty' in c:
                b=c['optionalBounty']
                if b.get('goal') not in {g['id'] for g in chapter['goals'] if not g['mandatory']} or type(b.get('team')) is not bool or type(b.get('route')) is not int or not 1<=b['route']<=16:raise ValueError('optional bounty identity')
                goods=b.get('items')
                if not isinstance(goods,dict) or not 1<=len(goods)<=16 or not all(re.fullmatch('[A-Z0-9_]{2,64}',k) and type(v) is int and 1<=v<=128 for k,v in goods.items()):raise ValueError('optional bounty goods')
                from p3_pages import name
                label='、'.join(('研究经验瓶（21经验/瓶）' if k=='RESEARCH_XP_BOTTLE' else name(k))+' ×'+str(v) for k,v in goods.items())
                row['optionalBounty']=dict(goal=b['goal'],team=b['team'],label=label+'、航线券 ×'+str(b['route']))
            out.append(row)
        history=[dict(era=int(h['era'])) for h in d.get('history',[]) if int(h['era']) in range(1,5)]
        for er in d.get('eraRanks',[]):
            if type(er.get('era')) is not int or er['era'] not in range(1,5) or type(er.get('settled')) is not bool:raise ValueError('era rank')
            rows=validate_rank_rows(er['ranks'],True);total=er.get('contributorCount')
            if type(total) is not int or total<len(rows):raise ValueError('era rank count')
            era_ranks.append(dict(era=er['era'],settled=er['settled'],ranks=rows,contributorCount=total))
        p={'paused':'true' if d.get('paused') else 'false'}
        finished=bool(d.get('finished'))
    else:
        # The ledger is atomically replaced by Java; take a single read and fail closed.
        if hashlib.sha256((w/'campaign.tsv').read_text().encode()).hexdigest()!=static['campaign_sha256']:raise ValueError('campaign source changed; rebuild')
        p=props(w/'campaign-v3.properties')
        if p.get('schema')!='3' or p.get('fingerprint')!=static['fingerprint']:raise ValueError('campaign schema mismatch')
        e=int(p['era'])
        assert 0<=e<=4
        transition=p.get('transition')
        assert transition in ('NONE','REQUESTED','APPLYING') and p.get('paused') in ('true','false')
        out=[];done=set()
        for c in static['chapters']:
            counts={}
            for g in c['goals']:
                n=int(p.get('count.'+g['id'],'0'))
                assert 0<=n<=g['target']
                assert not (c['era']<e+1 and n!=g['target']) and not (c['era']>e+1 and n!=0)
                assert n==0 or all(x in done for x in c['pre'])
                counts[g['id']]=n
            complete=all(counts[g['id']]==g['target'] for g in c['goals'])
            if complete:done.add(c['id'])
            state='done' if complete else 'open' if c['era']==e+1 and all(x in done for x in c['pre']) else 'locked'
            if state=='open' and (transition!='NONE' or p.get('paused')=='true' or 'donation.tx' in p):state='paused'
            out.append(dict(id=c['id'],state=state,goals=counts))
        active=[];history=[]
        for i in range(e):
            at=p.get('history.'+str(i)+'.at')
            if not at:raise ValueError('missing completion history')
            if at:
                # Honor records remain anonymous on the public website; identities are visible in game.
                dt=datetime.datetime.fromisoformat(at.replace('Z','+00:00'))
                history.append(dict(era=i+1,at=int(dt.timestamp())))
    finished=e==4 if not p3 else finished
    active=[]
    exp=props(w/'expansion.properties')
    assert exp.get('schema')=='1'
    allowed={(t['category'],t['title']) for t in static['events']}
    # SOS title changed; both frozen public titles remain eligible for export.
    allowed.update({('incident','无线电求救 · 失联补给'),('incident','无线电求救 · 失联救援'),('festival','元旦 · 重启广播站'),('festival','元旦 · 废土第一束光'),('incident','失联补给调查'),('incident','无线电求救 · 紧急救援行动'),('defense','工坊守备 · 紧急稳压')})
    allowed.update(('incident',title) for title in B23_BY_TITLE)
    allowed.update({('boss',FOREMAN_TITLE),('expedition',DEEP_RELAY['title'])})
    for field,title in exp.items():
        if not (field.startswith('cycle.') and field.endswith('.title')):continue
        b=field[:-5];key=b[6:-1]
        assert re.fullmatch('[A-Za-z0-9_-]{1,128}',key)
        cat=exp[b+'category'];start=int(exp[b+'start'])//1000;end=int(exp[b+'end'])//1000
        if cat in ('festival_personal','activity_compensation'):continue # no personal receipt in public projection
        workshop_result=cat=='defense' and title=='工坊守备 · 紧急稳压' and re.fullmatch(r'defense-candidate_w1_west_hub-\d{4}-\d{2}-\d{2}',key) is not None
        b23=B23_BY_TITLE.get(title) if cat=='incident' else None
        relay=cat=='expedition' and title==DEEP_RELAY['title'] and re.fullmatch(r'exp-relay-\d{4}-\d{2}-\d{2}',key) is not None
        foreman=cat=='boss' and title==FOREMAN_TITLE and re.fullmatch(r'boss-foreman-\d{4}-\d{2}-\d{2}',key) is not None
        scene=b23 or (DEEP_RELAY if relay else None)
        # Retain completed new-scene public claim windows without representing expired failures as active.
        b23_claim=scene is not None and end<=now<end+7*86400 and exp.get(b+'activity-policy')=='activity-v2' and exp.get(b+scene['state'])=='RECOVERED'
        if not ((start<=now<end or ((workshop_result or foreman) and end<=now<end+7*86400) or b23_claim) and e>=int(exp[b+'era'])):continue
        if (cat,title) not in allowed and not (p3 and cat=="roam" and re.fullmatch(r"roam-[0-9]+",key) and title.split("·",1)[0] in ("巡回军医","流动工程师","废土探险家","远行商人")):continue
        goals=[]
        gids=exp[b+'goals'].split(',')
        ny_snapshot=cat=='festival' and key==NEWYEAR_KEY and start==int(datetime.datetime(2026,12,31,tzinfo=ZONE).timestamp()) and end==int(datetime.datetime(2027,1,4,tzinfo=ZONE).timestamp()) and int(exp[b+'era'])==0 and tuple((gid,exp[b+'goal.'+gid+'.type'],exp[b+'goal.'+gid+'.arg'],int(exp[b+'goal.'+gid+'.target'])) for gid in gids)==NEWYEAR_GOALS
        ny_policy=static.get('newyear_policy')
        version=exp.get(b+'activity-policy')
        action_snapshot=version=='activity-v2'
        rescue_snapshot=action_snapshot and title=='无线电求救 · 紧急救援行动'
        if action_snapshot:
            expected={
                '失联补给调查':(('i2_clue','action','36,72,36,8',1),('i2_intercept','combat','36,72,36,12',1000),('i2_recover','action','36,72,36,8',1)),
                '无线电求救 · 紧急救援行动':(('i2_rescue_signal','action','36,72,36,8',1),('i2_rescue_battle','combat','36,72,36,12',1000),('i2_rescue_food','donate','BAKED_POTATO',8),('i2_rescue_medicine','donate','GLASS_BOTTLE',4),('i2_rescue_evac','action','36,72,36,8',1)),
            }
            expected.update({m['title']:tuple(g[:4] for g in m['goals']) for m in B23_SCENES.values()})
            schema=tuple((gid,exp[b+'goal.'+gid+'.type'],exp[b+'goal.'+gid+'.arg'],int(exp[b+'goal.'+gid+'.target'])) for gid in gids)
            if relay:valid=schema==tuple(g[:4] for g in DEEP_RELAY['goals'])
            elif foreman:valid=schema==FOREMAN_GOALS
            else:valid=cat=='incident' and schema==expected.get(title)
            if not valid:raise ValueError('invalid scene activity snapshot')
        weighted=version in ('activity-v1','activity-v2')
        frozen_weights=dict((k,int(v)) for k,v in (x.split(':',1) for x in exp.get(b+'activity-weights','').split(',') if x)) if weighted else {}
        if weighted and (set(frozen_weights)!=set(gids) or sum(frozen_weights.values())!=100 or min(frozen_weights.values())<1):raise ValueError('invalid frozen activity weights')
        if foreman and (not action_snapshot or frozen_weights!={'i2_boss_defeat':100}):raise ValueError('invalid foreman policy')
        if relay and not action_snapshot:raise ValueError('invalid deep relay policy')
        if ny_snapshot and not ny_policy:raise ValueError('frozen newyear policy unavailable')
        frost_open=(action_snapshot and title==B23_SCENES['frost_sample']['title']
                    and start<=now<end and e>=2 and any(c['id']==10 and c['state']=='done' for c in out))
        frost_visible=bool(frost_open and frost_public_location(w,now))
        relay_open=relay and start<=now<end and e>=1 and any(c['id']==5 and c['state']=='done' for c in out)
        relay_visible=bool(relay_open and relay_public_location(w,now))
        for gid in gids:
            assert re.fullmatch('[A-Za-z0-9_-]{1,128}',gid)
            g=b+'goal.'+gid+'.';target=int(exp[g+'target']);n=int(exp.get(b+'count.'+gid,'0'))
            assert 0<=n<=target and target>0
            if workshop_result:
                if gids!=['i2_defend'] or exp[g+'type']!='kill' or exp[g+'arg']!='defense-event' or target!=1000:raise ValueError('invalid workshop defense receipt')
                n,target=int(n==target),1
            elif foreman:n,target=int(n==target),1
            elif action_snapshot:n,target=public_event_progress(exp[g+'type'],n,target)
            goals.append(dict(label=('完成工坊守备' if workshop_result else '寻找流动旅人并交谈' if exp[g+'type']=='npc' else event_label(exp[g+'type'],exp[g+'arg'],gid,frost_location_public=frost_visible,relay_location_public=relay_visible,regional_location_public=True))+(f'（共享权重{ny_policy["weights"][gid]}%）' if ny_snapshot else (f'（共享权重{frozen_weights[gid]}%）' if weighted else '')),target=target,count=n))
        new_snapshot=ny_snapshot or weighted or (cat in ('incident','roam') and gids[0].startswith('i2_'))
        reward=f'{material(exp[b+"reward"])} ×{int(exp[b+"amount"])}'
        rich=bool(p3 and exp.get(b+'reward-version')=='2')
        if rich:
            pack={}
            for pair in exp.get(b+'pack','').split(','):
                if not pair:continue
                k,n=pair.split(':');assert re.fullmatch('[A-Z0-9_]{1,80}',k) and k not in pack and 1<=int(n)<=512;pack[k]=int(n)
            reward='、'.join(f'{"2027曙光旗" if ny_snapshot and k=="YELLOW_BANNER" else "铁甲监工铭牌" if foreman and k=="IRON_NUGGET" else "运输线调查罗盘" if relay and k=="COMPASS" else event_material(k,True)} ×{n}' for k,n in pack.items())
            coupons=int(exp.get(b+'coupons','0'));assert 0<=coupons<=64
            if coupons:reward+=f'；TPA免冷却券 ×{coupons}'
            cutoff=int(static.get('route_coupon_start',0) or 0)
            if coupons and cutoff>0 and int(exp[b+'start'])>=cutoff:reward+=f'；公共航线券 ×{coupons}'
            if exp.get(b+'display') and not (foreman or relay):reward+='；含本期纪念物'
        bonus_ver=exp.get(b+'bonus-version');bonus_raw=exp.get(b+'bonus-pool')
        if bonus_ver is not None or bonus_raw is not None:
            assert bonus_ver=='1' and bonus_raw
            bonus={}
            for v in bonus_raw.split(','):
                k,n=v.split(':');assert re.fullmatch('[A-Z0-9_]{1,80}',k) and k not in bonus and 1<=int(n)<=512
                bonus[k]=int(n)
            assert 1<=len(bonus)<=16
            reward+='；全体共享贡献池：'+'、'.join(f'{event_material(k,rich)} ×{n}' for k,n in bonus.items())
        if ny_snapshot:
            reward='个人礼包（交付4份、击杀2只或完成两项不同现场登记）：'+reward
            if static.get('newyear_rescue'):reward+='；实际领取共享或个人物资后附赠坐骑救援券 ×1'
        elif workshop_result:reward='个人礼包（有效贡献达到10%，紧急维修贡献最多占5%）：'+reward+'；实际领取资格以游戏内为准，到联络员附近领奖。'
        elif foreman:reward='个人礼包（有效战斗贡献达到10%，含收藏铭牌）：'+reward+'；成功后在联络员附近领取，失败无额外补偿。'
        elif relay:reward='个人礼包（有效战斗贡献达到10%，或真实提交至少4份物资，含运输线调查罗盘）：'+reward+'；真实调查者也可分享贡献池；7天内到联络员附近领奖。'
        elif action_snapshot and b23:reward='个人礼包（有效战斗贡献达到10%，或真实提交至少4份物资）：'+reward+'；自然超时仅按有效投入有限补偿，无完整礼包及额外权益券；在联络员附近领奖。'
        elif rescue_snapshot:reward='个人礼包（有效战斗贡献达到10%、真实提交至少4份物资，或完成广播和撤离且有实际战斗或物资贡献）：'+reward+'；自然超时仅按有效投入有限补偿，无完整礼包及额外权益券；在联络员附近领奖。'
        elif action_snapshot:reward='个人礼包（有效战斗贡献达到10%，或完成调查和回收两个现场操作，回收须有战斗贡献）：'+reward+'；自然超时仅按有效投入有限补偿，无完整礼包及额外权益券；在联络员附近领奖。'
        elif weighted:reward='个人礼包（交付4份、击杀/采收/航行2次，或完成科研、两项调查等有效参与；冰矿远途到访另计）：'+reward+'；自然超时可按有效投入获得有限补偿，无完整礼包及额外权益券'
        elif new_snapshot:reward='个人礼包（交付4份、击杀2只或完成2项不同调查/科研/旅人互动，单项不足时完成全量）：'+reward
        elif cat in ('incident','roam'):reward='原周期规则（单次调查亦可达基础资格）：'+reward
        aborted=action_snapshot and not foreman and exp.get(b+(scene['state'] if scene else ('rescue-state' if rescue_snapshot else 'supply-state')))=='ABORTED'
        if aborted:reward=('本周运输线挑战已终止。' if relay else '本次现场行动已中止，不会重复生成敌人。')+reward
        if relay and not aborted and exp.get(b+'relay-state')=='NONE':
            attempts=max(0,min(3,int(exp.get(b+'relay-attempts','0'))))
            retry=int(exp.get(b+'relay-retry','0'))//1000
            if attempts and retry>now:reward=f'拦截失败后冷却中，剩余{max(0,retry-now)//60+1}分钟；已提交的材料及调查记录保留。'+reward
            if attempts:reward=f'本周已尝试战斗 {attempts}/3 次。'+reward
        complete=all(g['count']==g['target'] for g in goals)
        if (b23_claim or foreman) and not complete:continue
        if frost_open and not frost_visible and not complete and not aborted:
            reward='当前未能核验北境前哨，游戏内追踪可查看状态。'+reward
        if relay_open and not relay_visible and not complete and not aborted:
            reward='路线暂未通过公开区域核验，游戏内追踪可查看状态。'+reward
        active.append(dict(title=title,category=cat,end=end,claim_deadline=end+7*86400,state='done' if complete else 'paused' if aborted or exp.get('paused')=='true' or p.get('paused')=='true' or transition!='NONE' else 'open',reward=reward,goals=goals))
    # Public workshop attempt marker: no roster, event UUID, personal scores or inferred core HP.
    attempt=exp.get('workshop-attempt.key','')
    if static.get('workshop_defense') and exp.get('workshop-attempt.phase')=='STARTED' and e==0 and re.fullmatch(r'defense-candidate_w1_west_hub-\d{4}-\d{2}-\d{2}',attempt):
        opened=int(exp.get('workshop-attempt.opened','0'))
        elapsed=now*1000-opened
        if opened>0 and 0<=elapsed<240000:
            step='20秒内现场报名' if elapsed<20000 else '守护核心并击退两波感染者'
            active.append(dict(title='工坊守备 · 紧急稳压',category='defense',end=(opened+240000)//1000,state='paused' if exp.get('paused')=='true' or p.get('paused')=='true' or transition!='NONE' else 'open',reward='现场波次与核心耐久以游戏内 /menu events 为准。完成后按实际贡献分享原防守奖池；个人礼包：'+static.get('defense_personal','')+'；整场共享物资见本页玩法规则。',goals=[dict(label=step,target=1,count=0)]))
    # Boss attempt is advertised only from its authoritative public marker. Never expose member UUIDs.
    boss_key=exp.get('boss-attempt.key','')
    if static.get('foreman_boss') and exp.get('boss-attempt.phase')=='STARTED' and re.fullmatch(r'boss-foreman-\d{4}-\d{2}-\d{2}',boss_key):
        opened=int(exp.get('boss-attempt.opened','0'));elapsed=now*1000-opened
        try:
            date=datetime.date.fromisoformat(boss_key.removeprefix('boss-foreman-'))
            period_days={0:4,4:3}.get(date.weekday(),0)
            window_end=int(datetime.datetime.combine(date+datetime.timedelta(days=period_days),datetime.time(),tzinfo=ZONE).timestamp()) if period_days else 0
        except ValueError:window_end=0
        deadline=min((opened+440000)//1000,window_end)
        if opened>0 and 0<=elapsed<440000 and now<deadline and any(c['id']==3 and c['state']=='done' for c in out):
            step='20秒内现场报名' if elapsed<20000 else '击退监工与护卫并回收战利品 · 现场阶段以游戏内为准'
            active.append(dict(title=FOREMAN_TITLE,category='boss',end=deadline,state='paused' if exp.get('paused')=='true' or p.get('paused')=='true' or transition!='NONE' else 'open',reward='真实战斗贡献达10%可获个人礼包：'+static.get('foreman_personal','')+'；共享总池见活动规则。余时为窗口上限，清场后60秒内现场确认。',goals=[dict(label=step,target=1,count=0)]))
    active.sort(key=lambda x:(x['end'],x['category'],x['title']))
    return dict(checked_at=int(now),state='ok',era=e+1 if e<4 else 4,finished=finished,paused=p.get('paused')=='true',transition=transition,chapters=out,history=history,eraRanks=era_ranks,events=active,weekday=datetime.datetime.fromtimestamp(now,ZONE).isoweekday())

