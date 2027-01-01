"""从已经脱敏的规则数据生成百科页面。"""
from html import escape
from game_data import CATEGORIES,KINDS,death_text
ERAS=['失联·火种','重建·工坊','工业·远征','反攻·黎明']
HONORS=['废土先行者','火种守护者','钢铁奠基者','黎明开拓者']
DAYS=['周一','周二','周三','周四','周五','周六','周日']
def E(s):return escape(str(s),quote=True)
def disclosure(label,content,cls='focus-fold'):
    """Native, keyboard-accessible disclosure; label escaped, body already rendered."""
    return f'<details class="{E(cls)}"><summary>{E(label)}</summary><div class="focus-fold-body">{content}</div></details>'

def subnav(active='overview'):
    a=[('任务与活动','/guide/play.html','overview'),('世界主线','/guide/world.html','world'),('个人任务与每日委托','/guide/quests.html','quests'),('区域复兴任务','/guide/regions.html','regions'),('事件与活动','/guide/events.html','events')]
    return '<nav class="subnav" aria-label="玩法栏目">'+''.join(f'<a href="{url}"'+(' aria-current="page"' if active==key else '')+f'>{label}</a>' for label,url,key in a)+'</nav>'
def overview():
    return subnav()
def table(headers,rows):
    return '<div class="table-wrap"><table class="rules-table"><thead><tr>'+''.join(f'<th scope="col">{E(h)}</th>' for h in headers)+'</tr></thead><tbody>'+''.join('<tr>'+''.join(f'<td data-label="{E(h)}">{E(v)}</td>' for h,v in zip(headers,r))+'</tr>' for r in rows)+'</tbody></table></div>'
def scene_monsters(d):
    # Keep controlled event enemies separate from naturally generated profession weights.
    available=d.get('special_scene_availability') or {}
    rows=[
        ('装甲巡卫','失联补给调查／进阶运输线远征','重装、生命较高；善用盾牌、保持距离，优先清除普通感染者。',(available.get('supply_investigation',d.get('special_investigation',False)) or available.get('deep_relay',False))),
        ('医护感染者','无线电救援 / 第一时代','白旗辨识；每6秒最多给6格内2只同场普通感染者各恢复1点生命，最多3次。优先击败医护。',available.get('wireless_rescue',d.get('special_wireless_rescue',False))),
        ('工坊破坏者','工坊守备 / 第一时代','黄旗辨识；每波1只，蓄力攻击虚拟核心。优先击退破坏者、受损后可紧急维修。不会破坏实际建筑。',d.get('workshop_defense',False)),
        ('电网畸变感染者','电网故障 / 第二时代起','3秒预警，预警标记半径4格内报名玩家会受到2秒缓慢 I；走出标记范围即可避开。间隔至少8秒，每场最多3次。',available.get('blackout_stabilization',False)),
        ('寒霜守卫','北境告警 / 第三时代、完成第10章且现场核验后','霜雾预警3秒，标记半径4格内报名玩家会受到2秒缓慢 I；及时离开范围。间隔至少8秒，每场最多3次。',available.get('frost_sample',False)),
        ('失控的工坊监工','独立首领挑战 / 完成第3章且现场核验后','3秒预警后离开4格圈；低于65%生命时召唤2名护卫并暂时减伤，先打护卫可提前解除；约25%生命时出现短暂破绽。',available.get('foreman_boss',False)),
        ('工坊护卫','独立首领挑战 / 监工进入防守阶段','两名护卫仅在本场第二阶段出现；优先击退两名护卫，解除监工防守。',available.get('foreman_boss',False)),
    ]
    return '<section class="section" id="scene-monsters"><h2>怪物图鉴：特殊事件感染者</h2><p>以下敌人仅随指定受控场景出现，不属于自然感染者变种，也不参与自然刷怪权重。实际开放须满足时代、地点核验和活动安全条件。</p>'+table(['怪物','出现场合','特点与应对','规则状态'],[[name,where,how,'已启用（按活动条件出现）' if enabled else '暂未开放'] for name,where,how,enabled in rows])+'<p>这些场景敌人没有普通战利品或掉落经验，也不会重复计入其他任务；有效参与可在该事件结束后领取对应的贡献奖励。<a href="/guide/events.html">查看活动规则与奖池</a>。</p></section>'
def mechanics(d):
    rows=[]
    quiet=['60秒内3只 → 暂缓60秒','60秒内4只 → 暂缓30秒','无','无']
    for i,p in enumerate(d['difficulty']):
        rows.append([f'时代 {i+1}',p['natural'],f'{p["period"]/20:g}秒',p['cap'],f'{p["horde_ticks"]/20:g}秒',f'{p["base"]} / {p["maximum"]}',f'{p["health"]:g} / {p["damage"]:g}',f'{p["speed"]:g}',f'{p["bite"]*100:g}%',quiet[i]])
    doc='''<section class="section" id="difficulty"><h2>难度由世界推进</h2><p>个人解锁 Slimefun 研究不会改变全服难度。四个时代的世界篇章完成后，合格贡献者申请推进；在安全黎明切换。最终时代完成后保持第四档。</p>'''
    doc+='<p><b>生存建议：</b>第一、二时代优先盾牌、食物、安全屋和感染急救；工业与反攻阶段更重视装备、药品与团队协作。详细刷怪和属性参数可展开查看。</p><details><summary>各时代精确难度参数</summary>'
    doc+=table(['时代','自然上限','自然尝试间隔','普通感染者放行上限','主动尸潮间隔','基础/单波上限','基础生命/伤害','基础移动速度参数','普通僵尸咬伤感染率','矿区喘息'],rows)+'</details>'
    doc+='''<p class="small">生命、伤害单位为游戏点数（2 点 = 一颗心），实际伤害受装备、变种和血月影响。自然上限是生成参数，不是全世界的硬性实体数量；主动尸潮也需满足生成条件，不保证按间隔生成。在已生成实体、刷怪笼及其他特殊来源的情况下，数量可能临时更高。</p><h3>矿区喘息</h3><p>时代 I、II：靠近生存玩家的感染者死亡（含岩浆），水平32格、垂直±16格范围内累计达表中阈值，暂缓普通新刷怪。喘息不持续延长。血月期间不生效；刷怪笼和感染转化等特殊来源不受此限制。</p></section>'''
    if d.get('farm_balance'):
        doc=doc.replace('靠近生存玩家的感染者死亡（含岩浆）','靠近生存玩家的感染者战斗死亡（含岩浆，坠落、窒息等自动化死亡不计）')
        doc+='<section class="section"><h2>刷怪塔与普通感染者</h2><p>提高自然生成尝试频率，保持自然感染者上限，并为主动尸群和区域活动保留名额。实际生成仍受环境、亮度和实体数量制约。</p><p>末世自然生成以感染者为主，骷髅、蜘蛛、苦力怕自然生成受到限制。刷怪塔建议在落点附近的安全隔间挂机：让出生平台离玩家约24至32格，怪物坠落方向朝向玩家。超过32格时感染者可能关闭AI并悬在半空，单纯加高塔反而会堵住。</p></section>'
    c=d.get('chapter_pressure')
    if c:
        doc+='<section class="section"><h2>章内警戒</h2><p>每完成一个世界篇章，下一档普通尸群警戒在安全黎明或空服生效。只影响新普通尸群，不改变现存怪物、刷怪笼、自然生成或原有血月。实际阶段用 <code>/wq status</code> 查看。</p>'+table(['时代','阶段1–4普通尸群放行阈值','阶段1–4同刻小队上限'],[[f'时代 {i+1}',' / '.join(map(str,c['horde_caps'][i])),' / '.join(map(str,c['wave_caps'][i]))] for i in range(4)])+'</section>'
    names={'SWARMER':'普通群行者','FROST':'冻尸','RUNNER':'疾跑者','TANK':'重装','PSYCHOPATH':'狂暴者','MINER':'矿工','SCORCHED':'灼烧者','NURSE':'护士','SPITTER':'喷吐者','BURSTER':'爆裂者','WEBBER':'蛛网者'}
    kinds=list(d['difficulty'][0]['weights'])
    doc+='<section class="section"><h2>感染者变种</h2><p>以下为各时代变种选择权重；实际生成还取决于环境与插件条件，非每一种怪物的实测占比。</p>'+table(['变种','时代 I','时代 II','时代 III','时代 IV'],[[names.get(k,k)]+[f'{p["weights"].get(k,0)*100:g}%' for p in d['difficulty']] for k in kinds])+'</section>'
    difficulty=disclosure('难度、刷怪塔及尸群详细规则',doc,'focus-fold')
    doc=''
    i=d['infection'];sn={'incubation':'潜伏','fever':'发热','delirium':'谵妄','terminal':'危重感染'}
    doc+=f'''<section class="section" id="infection"><h2>感染与治疗</h2><p>感染总时长为 {i["total-duration-seconds"]//60} 分钟，初期 {i["silent-seconds"]} 秒无明显提示。盾牌有效格挡可阻止感染；每件护甲提供 {i["armor-reduction-per-piece"]*100:g}% 的感染概率减免。牛奶暂缓 {i["milk-pause-seconds"]} 秒，金苹果暂缓 {i["golden-apple-pause-seconds"]} 秒，不能彻底治愈。</p>'''
    symptoms=table(['阶段','剩余时间','主要症状'],[[sn.get(s['name'],s['name']),f'{s["remaining"]}秒时进入',{'incubation':'饥饿加快、恶心','fever':'缓慢、虚弱，冲刺跳跃受限','delirium':'缓慢、挖掘疲劳、间歇伤害','terminal':'黑暗、恶心、最大生命受限'}.get(s['name'],'按游戏内提示')] for s in d['infection_stages']])
    effects={'bandage':'减缓感染进展','antibiotics':'早期治愈，较晚阶段按游戏内提示处理','z_antidote':'完全治愈并提供短期免疫'}
    for m in d['medicines']:
        detail=''
        ef=m['effect']
        if 'duration-seconds' in ef:detail=f'（{ef["duration-seconds"]}秒）'
        if 'immunity-seconds' in ef:detail=f'（免疫 {ef["immunity-seconds"]}秒）'
        doc+=f'<h3>{E(m["name"])}</h3><p>{E("、".join(m["ingredients"]))} · {E("无序合成" if m["shapeless"] else "有序合成")}。{E(effects.get(m["id"],"按游戏内物品说明使用")+detail)}。</p>'
        if m['shape']:
            # The configured ordered recipe's symbol labels are visible to players.
            doc+=disclosure("查看合成排列",table(["左","中","右"],[[m["symbols"].get(k,"空") for k in row] for row in m["shape"]]))
    doc+=disclosure('感染各阶段症状与时间',symptoms)
    doc+='''</section><section class="section" id="death"><h2>死亡、领地与交通</h2><ul><li>'''+E(death_text(d["death_rules"]))+'''感染造成的死亡亦以所在维度规则为准。</li><li>使用 <code>/claim menu</code> 管理领地与成员，避免冒用或未经授权访问。</li><li>通过 Slimefun 研究、飞船及领地传送点提升通行效率。具体可用指令见 <a href="/guide/commands.html">命令速查</a>。</li></ul></section>'''
    t=d['travel_rules']
    doc+=f'''<section class="section" id="territory-tpa"><h2>圈地、管理与脱困</h2><div class="practical-actions"><article><strong>认领、扩大领地</strong><code>/claim</code><p>站在脚下或相邻未认领区块，按原插件核验。</p></article><article><strong>管理成员与传送点</strong><code>/claim menu</code><p>管理角色、成员、访客与领地设置。</p></article><article><strong>安全脱困</strong><code>/claim unstuck</code><p>由原插件寻找安全的附近野外位置。</p></article><article><strong>查看公共传送点</strong><code>/claim publicwarps</code><p>权限及实际传送条件由原插件判断。</p></article></div><p>领地基础额度 {t["claim_base"]} 个区块，每区块16×16格；综合上限 {t["claim_total"]} 个区块，单领地成员默认上限 {t["claim_members"]} 人。{"新增区块需要连接已有领地。" if t["claim_connected"] else ""}实际权限和剩余额度以 <code>/claim menu</code> 为准。</p>
    <p>安全屋并非无敌：阻止部分刷怪不代表已经出现的感染者不能从入口追击。公共据点防守不破坏建筑，也不伤害未参与玩家。</p><p>普通玩家之间使用 <code>/tpa &lt;玩家&gt;</code> 请求、<code>/tpaccept</code> 同意。请求 {t["tpa_timeout"]} 秒过期，成功后冷却 {t["tpa_cooldown"]} 秒，传送前等待 {t["tpa_warmup"]} 秒；{"可转动视角，离开原方块会取消，" if t["cancel_on_move"] and t.get("movement_strict")=="BLOCK" else ("移动会取消，" if t["cancel_on_move"] else "")}{"受伤会取消，" if t["cancel_on_damage"] else ""}需同维度且不得进入禁止访问的领地。<a href="/guide/travel.html">个人营地设置与回家规则</a>。</p></section>'''
    return doc+scene_monsters(d)+difficulty
def _quest_group(q):
    if q['category']!='personal':return DAYS[q['weekday']-1]
    prefix=q['name'].split('-',1)[0]
    if prefix.isdigit():return '个人剧情 · 01–10' if int(prefix)<=10 else '个人剧情 · 11–22'
    return '个人支线'

def quest_daily_overview(d):
    """Compact per-day presentation generated from the same existing quest records."""
    out='<article class="overview-card"><h2>今日委托</h2><p id="today-overview-label" class="small">等待北京时间轮值</p>'
    for day in range(1,8):
        items=[q for q in d['quests'] if q.get('weekday')==day and '_alt_' not in q['id']]
        out+=f'<ul data-overview-day="{day}" hidden>'+''.join('<li>'+E(q['name'])+'</li>' for q in items)+'</ul>'
    return out+'<p><a class="action-link" href="/guide/quests.html#today-list">查看今日目标和奖励 →</a></p><p class="small">游戏内 /menu today 查看本人可接情况。</p></article>'

def scarce_daily_sources(d):
    """Use the same live quest reward list, not a second hand-maintained reward table."""
    rows=[]
    for material in ('线','火药','蜘蛛眼','骨头'):
        entries=[]
        for q in d['quests']:
            day=q.get('weekday')
            if not day or '_alt_' in q['id']:continue
            for reward in q['rewards']:
                if reward.startswith(material+' ×'):
                    entries.append(f'<li>{E(DAYS[day-1])} · <a href="#quest-{E(q["id"])}">{E(q["name"])}</a> · {E(reward)}</li>')
        if entries:rows.append('<h3>'+E(material)+'</h3><ul>'+''.join(entries)+'</ul>')
    return disclosure('按稀缺材料找每日委托','<p>按当前任务奖励生成；仅列有该材料奖励的每日委托，并非一次领取全部。实际领取条件见游戏内 /menu today。也可查看 <a href="/guide/mechanics.html">僵尸资源战利品</a>。</p>'+''.join(rows)) if rows else ''

def quests(d):
    groups=['个人剧情']+DAYS
    doc=subnav('quests')+'''<section class="section" id="today-list"><h2>今日委托（北京时间）</h2><p id="today-quests">等待读取今天的轮值；也可按下方星期分类浏览。</p><p class="small">每天三组，每组二选一，两条路线奖励相同；是否可接及本人领取状态以游戏内 <code>/menu today</code> 为准。</p><div id="today-quest-cards" class="today-quest-grid"></div></section>
'''+scarce_daily_sources(d)+'''<section class="section"><h2>任务索引</h2><p><code>/menu tasks</code> 查看个人任务，<code>/menu today</code> 查看当日委托。</p><details class="focus-fold"><summary>接取方式与轮值规则</summary><div class="focus-fold-body"><p>个人剧情和每日委托独立于世界主线。<code>/quests list</code> 仍可使用；<code>/wq next</code> 专用于世界目标。接取任务后按游戏内日志完成；已接任务可跨日完成。</p></div></details>
<div class="tools"><label>搜索任务<input id="filter-q" type="search" placeholder="任务名、目标、材料" autocomplete="off"></label><label>分类<select id="filter-group"><option value="">全部分类</option>'''+''.join(f'<option>{g}</option>' for g in groups)+'''</select></label><button type="button" id="clear-filter">清除</button></div><p id="result-count" class="small" role="status">''' + str(len(d['quests'])) + ''' 项任务</p><p id="empty" hidden class="empty">没有匹配的任务。</p><div id="filter-list" class="quest-list">'''
    partitions={}
    for q in sorted(d['quests'],key=lambda q:(q.get('weekday') or 0,q.get('daily_family',q['id']),q['id'])):
        group='个人剧情' if q['category']=='personal' else DAYS[q['weekday']-1]
        r=[*q['rewards']]
        if q['exp']:r.append(f'经验 {q["exp"]} 点')
        if q['points']:r.append(f'任务点 ×{q["points"]}')
        r.extend(q.get('attached_rewards',[]))
        search=' '.join([q['name'],q['intro'],group,*q['steps'],*q['pre'],*r])
        weekday=f' data-weekday="{q["weekday"]}" data-family="{E(q.get("daily_family",q["id"]))}"' if q['weekday'] else ''
        part=f'<details id="quest-{E(q["id"])}" class="quest" data-group="{E(group)}" data-search="{E(search)}"{weekday}><summary><span class="category">{E(group)}</span> <strong>{E(q["name"])}</strong></summary><p class="quest-intro">{E(q["intro"])}</p>'
        if q['pre']:part+='<p class="quest-pre"><b>前置：</b>'+E('、'.join(q['pre']))+'</p>'
        if q['requires']:part+='<p class="quest-requires"><b>物品要求：</b>'+E('、'.join(q['requires']))+('（接取扣除）' if q['consume'] else '（仅需持有）')+'</p>'
        part+='<ol class="quest-steps">'+''.join(f'<li>{E(s)}</li>' for s in q['steps'])+'</ol><p class="quest-rewards"><b>奖励：</b>'+E('、'.join(r) or '无')+'</p>'
        if q['repeat']:part+=f'<p class="small quest-repeat">可重复任务，间隔 {q["repeat"]/3600:g} 小时。</p>'
        cmd='/quests take '+q['name']
        part+=f'<div class="cmdline"><code>{E(cmd)}</code><button data-copy="{E(cmd)}" type="button">复制接取命令</button></div></details>'
        partitions.setdefault(_quest_group(q),[]).append(part)
    order=['个人剧情 · 01–10','个人剧情 · 11–22','个人支线']+DAYS
    for label in order:
        if label in partitions:doc+=f'<details class="list-group" data-list-group><summary>{E(label)} <span class="small">· {len(partitions[label])} 项</span></summary><div class="group-items">'+''.join(partitions[label])+'</div></details>'
    return doc+'</div><p id="toast" role="status" class="small"></p></section>'

def reward_items(items):
    return '、'.join(f'{k} ×{v}' for k,v in items.items())
def world(d):
    enabled=d.get('chapter_reward_enabled',False)
    doc=subnav('world')+'''<section class="status-box" aria-label="世界共享进度"><div class="status-top"><strong id="world-era">正在读取世界进度</strong></div><p id="world-fresh" class="small">每分钟读取全服共享账本。</p><p id="world-total"></p></section>
    <nav class="subnav" aria-label="世界进度页目录"><a href="#contribution-rules">贡献怎么计算</a><a href="#campaign">章节目标与奖励</a><a href="#honor">时代荣誉</a><a href="#regions">区域复兴</a></nav>
    <section class="section" id="contribution-rules"><h2>贡献与奖励</h2><p>完成章节后才结算，可在游戏内查看本人贡献与奖励。两种分数均以每章满分100计，但用途不同，不是货币，也不能转账。</p>'''
    doc+=table(['积分','如何计算','有什么用'],[['荣誉分（原贡献）','各目标等权：个人完成量 ÷ 目标量 ×（100 ÷ 目标数）','原章节补给、时代基础奖励、时代推动与杰出贡献者'],['奖励分（章节物资）','各目标有独立奖励权重：个人有效完成量 ÷ 目标量 × 该目标权重','按比例分章节物资池，决定额外可选奖励档位'] if enabled else ['章节物资奖励','当前未启用','—']])
    doc+='<p>例如第一章5个目标，若贡献木板64/256，旧荣誉分为5分。'
    if enabled:
        g=d['chapters'][0]['goals'][0]
        doc+=f'该目标奖励权重为 {g["reward_weight"]}%，奖励分为 {64/g["target"]*g["reward_weight"]:g} 分。'
    doc+='目标已完成后，多交不增加贡献；个人有效完成量由游戏记录。</p>'
    if enabled:
        doc+='''<h3>章节物资奖励（奖励分）</h3><ul><li>每章固定共享物资池，按奖励分占100分的比例分配；数量取整后的余量按小数余量从大到小分配，每种物品总量不超池子。</li><li>达到1分但没有分到物资，保底面包 ×1。</li><li>达到10分可选标准档，达到35分可选高贡献档。工程、装备、纪念三选一，只领一次，领取后不可改选，不是两档叠加。</li><li>历史已完成章节也只结算一次。背包空位不足时不会发放；在主世界生存模式领取。</li></ul><p><code>/wq rewards</code> 查看本人奖励，<code>/wq rewards view &lt;篇章&gt;</code> 预览，<code>/wq rewards claim &lt;篇章&gt; [engineering|equipment|memorial]</code> 领取。以下明细是全章共享总量，而非每人都领整池。</p>'''
    doc+='''<p><code>/wq contributions &lt;篇章&gt;</code> 查看原贡献排行，<code>/wq claim</code> 领原补给与时代奖励，二者和 <code>/wq rewards</code> 独立。</p></section><section class="section" id="campaign"><h2>四时代战役</h2><p>展开章节可查目标、所需数量及'''
    doc+=('奖励明细' if enabled else '进度')+'''。实际开放章节取决于世界进度。提交、调查、安装、战斗和航行按游戏内 <code>/wq chapter &lt;1–16&gt;</code> 提示操作。</p><nav class="subnav" aria-label="时代目录">'''+''.join(f'<a href="#era-{i}">时代 {i}</a>' for i in range(1,5))+'</nav>'
    for i,era in enumerate(ERAS,1):
        doc+=f'<h3 class="era-heading" id="era-{i}">时代 {i} · {era}</h3>'
        for c in [x for x in d['chapters'] if x['era']==i]:
            doc+=f'<details class="quest world-chapter" data-chapter="{c["id"]}"><summary><strong>{c["id"]}. {E(c["title"])}</strong><span data-chapter-state class="category">等待更新</span></summary>'
            if c['pre']:doc+='<p class="small">前置：'+E('、'.join(str(j)+'. '+d["chapters"][j-1]['title'] for j in c['pre']))+'</p>'
            doc+='<h4>目标与共享进度</h4><ul class="goal-list">'
            for g in c['goals']:
                suffix=f' · {g["where"]}' if g.get('where') else ''
                if g['kind']=='airdrop':suffix=' · 也可交付32铁锭抵一次'
                weight=f' · 奖励权重 {g["reward_weight"]}%' if enabled else ''
                doc+=f'<li><div><strong>{E(g["title"])}</strong><span class="small">{E(KINDS[g["kind"]]+suffix+weight)}</span></div><div class="goal-progress"><span data-goal="{E(g["id"])}" data-target="{g["target"]}">— / {g["target"]}</span><progress max="{g["target"]}" value="0" hidden></progress></div></li>'
            doc+='</ul>'
            if enabled:
                r=c['reward']
                doc+='<h4>章节共享物资池（全章总量）</h4><p>'+E(reward_items(r['pool']))+'</p><h4>个人可选奖励（只选一项）</h4>'
                labels={'engineering':'工程物资','equipment':'行动装备','memorial':'纪念奖励'}
                doc+=table(['奖励主题','10–不足35分','35分及以上'],[[labels[k],reward_items(r['choices']['STANDARD'][k]['items']),reward_items(r['choices']['MAJOR'][k]['items'])] for k in labels])
                doc+=f'<p class="small">实际个人分配用 <code>/wq rewards view {c["id"]}</code> 查询；另有原章节补给。</p>'
            doc+='</details>'
    doc+='''</section><section class="section" id="honor"><h2>原补给与时代荣誉（荣誉分）</h2><ul><li>单章达到5分且章节完成，可领取原章节补给。</li><li>同一时代参加至少两章且每章≥5分，或单章≥30分，可领时代基础奖励。</li><li>时代全部章节完成后才能申请推进；通常需两个有效章节，无人满足时允许符合基础资格者或最高贡献者申请。安全黎明切换。</li><li>杰出贡献者需总计至少60分且至少两个有效章，取前三名（同分并列）。推进者另有专属时代称号。</li></ul>'''
    rows=[]
    for n in range(1,5):
        rows.append([f'时代 {n}',f'经验瓶 ×{2+(n-1)*2}、烤马铃薯 ×{4+(n-1)*2}',[ '铁锭 ×8、经验瓶 ×4、面包 ×4','钻石 ×2、经验瓶 ×8、金胡萝卜 ×6','钻石 ×4、经验瓶 ×16、金胡萝卜 ×8','钻石 ×6、经验瓶 ×24、金胡萝卜 ×16'][n-1],f'{HONORS[n-1]}纪念旗帜、经验瓶 ×{4*n}',f'卓越贡献旗帜、金胡萝卜 ×{4*n}'])
    doc+=table(['时代','每章补给','时代奖励','推动者奖励','杰出贡献者'],rows)
    doc+='<h3>复兴纪念碑</h3><p><code>/wq history</code> 查时代推动者与贡献者详情，<code>/wq titles</code> 查看称号。网页版仅显示时代履历，不公布玩家昵称。</p><ol id="world-history">'
    for i,h in enumerate(HONORS,1):doc+=f'<li data-honor="{i}">时代 {i} · {h}：<span>等待同步</span></li>'
    return doc+'</ol></section><section class="section" id="regions"><h2>区域复兴</h2><p id="regions-fresh" class="small">等待区域进度同步。</p><p>探索区域、完成阶段目标、领取公共奖励。未发现区域的节点和目标不公开。详细任务在游戏内 <code>/menu regions</code> 查看；已恢复且经过设施校验的据点，有对应设施功能。<a href="/guide/events.html">了解据点防守</a>。</p><div id="world-regions" class="quest-list"></div></section>'
def events(d):
    doc=subnav('events')+'''<nav class="page-jumps" aria-label="活动常用入口"><a href="#active-periods">进行中</a><a href="#completed-periods">完成与领奖</a><a href="#airdrop">空投</a><a href="#bloodmoon">血月</a><a href="#activity-rules">委托与节日</a><a href="/guide/mechanics.html#scene-monsters">怪物图鉴</a></nav><section class="section" id="active-periods"><h2>当前进行中</h2><p>没有开放的突发事件时，可在联络员附近打开 /menu events 的「自主出勤」；每90分钟与自动事件共用一次机会。</p><p id="event-fresh" class="small">等待世界活动同步。</p><div id="active-events" class="quest-list"></div><p class="small">在 <code>/menu events</code> 选择突发事件并追踪，普通调查点真实到场后自动登记；也可在目标卡点击登记。最终交接、提交、科研及其他活动仍按实际目标操作。共享进度以游戏内为准。</p></section><section class="section" id="completed-periods"><h2>已完成活动与领奖查询</h2><p class="small">这里只展示公开完成状态及期限，不代表本人有领取资格；请在游戏内 <code>/menu events</code> 查询。</p><div id="completed-events" class="quest-list"><p class="small">等待更新</p></div></section><details class="focus-fold" id="event-rule-library"><summary>玩法规则与奖池目录</summary><div class="focus-fold-body"><section class="section" id="bloodmoon"><h2>血月</h2><p>时代 I 不主动启用血月；后续档位逐渐增强。开启后无法睡过血月；有提前三游戏日预警，出现时准备盾牌、医疗物资和撤退路线。</p>'''
    if d.get('foreman_boss'):
        boss='<section class="section" id="foreman-boss"><h2>独立首领挑战 · 失控的工坊监工</h2><p>完成第3章且西部复兴工坊核验开放后，在游戏内 <code>/menu events</code> 查看并报名。地点：西部复兴工坊（-53,76,34）。每周一00:00至周五00:00、周五00:00至下周一00:00（北京时间）各可成功一次；失败后15分钟可再尝试。1–4人，报名20秒、战斗最多6分钟。</p><p>监工会发出3秒预警，走出4格预警圈即可躲避。约65%生命召出两名护卫并短暂减伤50%（最多15秒），优先击退护卫可提前解除；约25%生命时预警后出现5秒破绽。击退监工及存活护卫后，真实战斗贡献者须在60秒内于现场确认回收战利品。只会攻击参与玩家，不破坏建筑。</p><p>有效伤害与击杀合计结算贡献，监工占70%、两护卫各15%；达到整场10%可领个人礼包及专属<a href="/guide/rewards.html#collectible-art">铁甲监工铭牌</a>。真实贡献者可分配共享池，7天内到联络员附近领奖。失败不发额外补偿；不重复计入主线击杀。</p><details><summary>个人礼包与整场共享物资</summary><p><b>个人礼包：</b>'+E(d.get('foreman_personal',''))+'</p><p><b>整场共享池：</b>'+E('、'.join(f'{k} ×{v}' for k,v in d.get('foreman_shared',{}).items()))+'</p></details><p class="small"><a href="/guide/mechanics.html#scene-monsters">查看监工与护卫图鉴</a> · 实时可用状态以游戏内手册为准。</p></section>'
        doc=doc.replace('<details class="focus-fold" id="event-rule-library">',boss+'<details class="focus-fold" id="event-rule-library">',1)
    rows=[]
    for p in d['difficulty']:
        b=p['bloodmoon_multipliers'];rows.append([f'时代 {p["era"]}','开启' if p['bloodmoon'] else '关闭',f'{p["bloodmoon_days"]} 游戏日',*(f'{b[k]:g}×' for k in ['health','damage','speed','horde-size'])])
    doc+=disclosure('各时代血月精确参数',table(['时代','自动血月','间隔','生命','伤害','速度','尸潮规模'],rows))+'</section>'
    doc+='''<section class="section" id="airdrop"><h2>空投</h2><p>由世界复兴调度器产生，至少一名主世界生存玩家在线、无血月、TPS不低于18.5且无正在进行的空投时，才有新的补给机会。以游戏广播及追踪提示为准。</p>'''
    doc+=disclosure('各时代空投间隔与品质',table(['时代','最短补给机会间隔','可出现品质'],[[f'时代 {i+1}',f'{p["supply_minutes"]}分钟',['普通','普通 / 稀有','普通 / 稀有 / 史诗','普通 / 稀有 / 史诗 / 传奇'][i]] for i,p in enumerate(d['difficulty'])]))
    doc+='<p>品质决定解锁等待和补给内容。补给箱 '+str(d['airdrop']['despawn'])+' 秒后消失。每箱从对应原生奖池等概率随机抽取若干组物资，可重复抽到同一项；不是每项都发放。游戏内使用 <code>/menu airdrop</code> 查看实时状态、追踪与完整奖池。</p>'+disclosure('查看各品质完整奖池',table(['品质','解锁等待','每箱物资组数','奖池（单次抽中数量）'],[[{'COMMON':'普通','RARE':'稀有','MYTHIC':'史诗','LEGENDARY':'传奇'}.get(t['tier'],t['tier']),str(t['lock'])+'秒',f"{t['minimum']}–{t['maximum']}",'、'.join(f"{x['name']} ×{x['amount']}" for x in t['loot'])] for t in d['airdrop']['tiers']]))+'</section>'
    upgraded=d.get('upgraded_events',False)
    if d.get('workshop_defense'):
        doc+='<section class="section" id="defense"><h2>工坊守备 · 紧急稳压</h2><p>时代 I，在已核验开放的西部复兴工坊（-53,76,34）通过 <code>/menu events</code> 选择「工坊守备」，或用 <code>/wq activities defense status</code> 查看实时状态。点击开始，20秒内最多4人加入。原主线防守仍使用 <code>/wq defense</code>，两者独立。</p><p>共两波：单人每波2只，2人3只，3–4人4只；每波一只<a href="/guide/mechanics.html#scene-monsters">工坊破坏者</a>会蓄力攻击虚拟核心。核心初始3点耐久，归零失败；受损后允许一次3秒紧急维修，受击或离开会中断。限时4分钟（含报名），守住核心并击退两波即完成。不会破坏实际建筑、机器或伤及旁观者。</p><p>同一据点每天最多成功1次，失败后15分钟再尝试，不发失败礼包。有效伤害与击杀结算贡献，实际维修最多占整场5%；正贡献可分共享物资，达到10%可领个人礼包。7天内在联络员附近领奖。</p>'
        doc+='<p><b>个人礼包：</b>'+E(d.get('defense_personal') or '灰色纪念旗 ×1')+'</p>'
        if d.get('defense_shared'):
            doc+='<p><b>整场共享物资池：</b>'+E('、'.join(f'{k} ×{v}' for k,v in d['defense_shared'].items()))+'</p>'
        else:
            doc+='<p><b>整场共享物资池：</b>铁锭 ×10–16（按人数）、火把 ×16、熟牛肉 ×8、研究经验瓶（21点） ×4。</p>'
        doc+='<p class="small">事件怪不掉落普通战利品或经验，也不重复计入主线或其他活动。安全条件不足将无法开启。</p></section>'
    elif d.get('production_season'):
        doc+='<section class="section" id="defense"><h2>主线防守</h2><p>部分世界任务需要保护据点。防守随当前世界章节开放，游戏内通过 <code>/wq defense</code> 查看条件。独立活动防守尚未开放。</p></section>'
    elif d.get('defense_events'):
        doc+='<section class="section" id="defense"><h2>据点防守</h2><p>到已发现且完成设施校验的公共据点，通过 <code>/wq defense status</code> 查看位置和实时状态；<code>/wq defense start &lt;据点ID&gt;</code> 发起，20秒内 <code>/wq defense join</code> 加入，最多4人。现有据点为旧信号站。</p>'
        doc+=table(['时代','波次','每波怪物（按人数）'],[['I','2','2–4'],['II','3','3–5'],['III','3','4–6'],['IV','4','5–6']])
        doc+='<p>限时4分钟。同一时刻全服仅一场，每个据点北京时间每天可完成一次。防守只发生在登记的公共核心区域，不破坏建筑；血月、空投、怪物预算不足、低性能或无人参与时取消。未完成不发放奖励，退出、离开核心区或全员掉线可能中止（失败冷却15分钟），不会扣除原世界任务进度。旁观者不参与伤害或被攻击。</p>'
        if upgraded:
            doc+='<p>新防守最后一波以1只精英替换1只普通感染者（总数量不增加）。完成后按有效伤害70%、有效击杀30%分配1000贡献单位。个人达到100单位（10%）可领个人礼包及附赠券，较低正贡献仍可分享物资，挂机无贡献不得奖励。</p>'
        else:
            doc+='<p>完整击退各波后按个人击杀贡献分配固定物资池；至少击杀2只（不足时完成全量）才获基础礼包。未达基础门槛仍可分到额外物资。</p>'
        doc+='<p><b>个人礼包：</b>'+E(d.get('defense_personal') or '灰色纪念旗 ×1')+'</p>'
        if d.get('defense_shared'):
            doc+='<p><b>整场共享物资池：</b>'+E('、'.join(f'{k} ×{v}' for k,v in d['defense_shared'].items()))+'</p>'
        else:
            doc+=table(['时代','铁锭（1–4人）','火把','熟牛肉','研究经验瓶（21点）' if d.get('defense_personal') else '经验瓶'],[[f'时代 {i+1}',f'{10+i*6}–{16+i*6}',16+i*8,8+i*4,4+i*3] for i in range(4)])+'<p class="small">上表是整场共享物资池，不是每人奖励；参与人数影响铁锭总量及每波怪物数。</p>'
        doc+='<p>独立据点防守末波有一只装甲巡卫替代普通精英，数量不变。防守怪物不产生普通掉落或经验，也不重复计入世界、区域或其他活动击杀目标。请使用 <code>/menu events</code> 或 <code>/wq activities</code> 查看领奖。已结算防守沿用原快照规则。</p></section>'
    doc+='<section class="section" id="activity-rules"><h2>委托、节日与远征</h2><p>日常按北京时间每天轮换；世界周常与远征每周一开始新周期。周常物资和击杀任务可能根据上周参与人数调整为基础需求的1–3倍。每个突发事件机会间隔90分钟，满足安全和在线条件才开启，限时'+('45' if upgraded else '30')+'分钟。</p>'
    if upgraded:
        doc+='<p>普通突发事件和巡回旅人个人礼包门槛：累计交付4份物资或击杀2只目标（单项不足时完成全量），或完成两个不同调查、科研、旅人互动目标。只完成一次调查的有效贡献仍可分共享物资，但不发个人礼包和附赠券。已有活动按开启时的快照结算。</p>'
    doc+='<p>'+('其他一般共享活动（新版元旦规则见下）' if upgraded else '共享活动')+'基础领奖资格：单目标交付4份物资、击杀2只目标、收割2株成熟作物、通过2个不同水域区块，或完成一次调查/科研（不足时完成全量）；活动完成且符合资格后可领取，结束后保留7天领奖窗口。</p>'
    if d.get('activity_bonus'):
        doc+='<p>新增共享物资池独立于基础奖励，除标注专属权重的活动外，每个目标等权，按实际有效贡献占比结算（各材料按比例取整、余量分配）。贡献≥1分但没有获得池内物资时可得面包×1。即使未达基础领奖门槛，也可以领到自己分到的额外物资；基础资格与7天领奖期限保留。个人可用 <code>/wq activities</code> 查看结算。已开启周期保留原奖励快照，以当前周期活动为准。</p>'
    if d.get('activity_policy'):doc+='<p>未来新版周常、远征、突发和旅人按冻结目标权重结算，科技条件不足时选择可完成的委托。自然超时且有实际投入者可领取有限补偿：普通实物捐献约返还一半；合格战斗或调查另按实际进度、最多正常共享池20%分配低阶补给，无完整礼包、纪念物或额外权益券。旧周期和元旦保持原规则；春节新周期也采用冻结权重。</p>'
    if any(a.get('regional_weekly') for a in d['events']):doc+='<p>区域复兴后，相关委托加入下一期世界周常轮换，不额外新增周常次数。当期在指定区域调查、清理附近感染者，物资提交与领奖均在联络员附近。未复兴站点不会进入轮换。</p>'
    for cat in ('festival','weekly','expedition','incident'):
        doc+=f'<h3>{CATEGORIES[cat]}</h3>'
        for a in [x for x in d['events'] if x['category']==cat]:
            when=f'<p class="small">北京时间 {E(a["start"])} 至 {E(a["end"])} 00:00（结束日不含）</p>' if a.get('start') else ''
            bonus=('<p><b>未来周期共享贡献池：</b>'+E('、'.join(f'{k} ×{v}' for k,v in a.get('bonus_pool',{}).items()))+'</p>') if a.get('bonus_pool') else ''
            if a.get('newyear'):
                policy=d['newyear_policy'];signin=policy['pack'];rescue='<p>实际领取共享或个人物资者另附坐骑救援券 ×1。</p>' if d.get('newyear_rescue') else ''
                doc+=f'<details class="quest" id="newyear2027"><summary><strong>{E(a["title"])}</strong><span class="category">时代 {a["era"]} 起</span></summary>{when}<p>先到联络员附近接广播 (11,72,13)，交付灯笼6个 (13,72,12)，清剿感染者后在纪念碑 (10,73,12) 登记。全部共享目标完成才结算。不依赖区域恢复或科技研究。</p><ul>'+''.join(f'<li>{E(g["label"])} ×{g["target"]}</li>' for g in a['goals'])+f'</ul><p><b>个人礼包：</b>{E(a["reward"])}</p><p>提交4份物资、击杀2只感染者或完成两项不同现场登记可拿个人礼包及附赠TPA/航线券。未达标的有效贡献仍按上列权重分享总池。</p>{bonus}{rescue}<p><b>独立签到：</b>活动期间到联络员附近 (13,72,12)，在游戏内 <code>/menu events</code> 点击「元旦个人签到」或 <code>/wq activities newyear</code>，一人一份曙光纪念钟 ×{signin["CLOCK"]}、烟花火箭 ×{signin["FIREWORK_ROCKET"]}；共享完成后仍可签到。1月4日 00:00 前签到，1月11日 00:00 前领取，不附资源池、经验或权益券。</p></details>'
            elif a.get('id')=='supply_investigation':
                doc+=f'<details class="quest" id="supply-investigation"><summary><strong>{E(a["title"])}</strong><span class="category">时代 {a["era"]} 起 · 1–4人</span></summary><p>活动开放时，在 <code>/menu events</code> 追踪，前往旧信号站（36,72,36）。现场依次点击调查、报名战斗（20秒内可加入）、回收补给。战斗共3只感染者，其中1只<a href="/guide/mechanics.html#scene-monsters">装甲巡卫</a>；限时4分钟。完成后由有战斗贡献的玩家在现场回收补给，7天内到联络员附近领奖。调查与回收必须主动点击，单纯到达不会结算。</p><ul>'+''.join(f'<li>{E(g["label"])} ×{g["target"]}</li>' for g in a['goals'])+f'</ul><p>有效贡献可分享物资；战斗贡献达到10%，或完成调查与回收两个现场操作（回收者须有战斗贡献），可领个人礼包。事件怪不掉落普通战利品或经验，也不计入其他任务。</p><p><b>个人礼包：</b>{E(a["reward"])}</p>{bonus}</details>'
            elif a.get('id')=='wireless_rescue':
                doc+=f'<details class="quest" id="wireless-rescue"><summary><strong>{E(a["title"])}</strong><span class="category">时代 {a["era"]} 起 · 1–4人</span></summary><p>活动开放时，在 <code>/menu events</code> 追踪并前往旧信号站（36,72,36）。提前带烤马铃薯8个、玻璃瓶4个。接通广播后有20秒报名时间，限时4分钟清理2只普通感染者与1只医护感染者。优先击败<a href="/guide/mechanics.html#scene-monsters">医护感染者</a>可阻止它有限治疗同伴。</p><ul>'+''.join(f'<li>{E(g["label"])} ×{g["target"]}</li>' for g in a['goals'])+f'</ul><p>完成战斗后，队友可分批现场提交物资；有真实战斗或物资贡献者负责撤离确认。有效战斗贡献10%、实际交付至少4份物资，或完成广播与撤离且有实际贡献，可获得个人礼包；7天内到联络员附近领奖。</p><p><b>个人礼包：</b>{E(a["reward"])}</p>{bonus}</details>'
            elif a.get('id')=='deep_relay':
                doc+=f'<details class="quest" id="deep-relay"><summary><strong>{E(a["title"])}</strong><span class="category">第二时代起 · 第5章完成且两站点公开核验 · 1–4人</span></summary><p>在 <code>/menu events</code> 追踪。先到西部复兴工坊检查运输记录，再到已公开的应急哨站核对路标；交付红石12个和铜锭8个（可分批分工）；报名击退三只拦截者（含一只装甲巡卫），最后在现场交接，不用折返。目的地未公开时不会展示坐标，开放后按当期追踪位置前往。</p><ul>'+''.join(f'<li>{E(g["label"])} ×{g["target"]}</li>' for g in a['goals'])+f'</ul><p>进度可跨日保留；拦截失败后15分钟可再试，每周最多3次战斗尝试，不重复扣除已交付材料，失败战斗分不保留。有效战斗贡献达10%或实际交付至少4份物资可领个人礼包，真实调查支持也可分享贡献池。原运输线远征与升级版共用一个周周期，不额外叠加奖池。完成后7天内在联络员附近领奖。</p><p><b>个人礼包：</b>{E(a["reward"])}</p>{bonus}<p class="small">礼包内的运输线调查罗盘可选外观，不增加传送权限。<a href="/guide/rewards.html#collectible-art">收藏图鉴</a></p></details>'
            elif a.get('id') in ('blackout_stabilization','frost_sample'):
                if a['id']=='blackout_stabilization':
                    anchor='blackout-stabilization'
                    desc='在 <code>/menu events</code> 追踪，前往西部复兴工坊。先检查设施、交付红石6个和铜锭4个（可分批分工），再20秒内报名战斗。限时4分钟，共3只敌人（含1只<a href="/guide/mechanics.html#scene-monsters">电网畸变感染者</a>）。清场后，在现场连续校准6秒；已解锁基础能源研究的玩家只需3秒，研究不是必须条件。校准时移动、受击或离开会中断。'
                    opening='第二时代起'
                else:
                    anchor='frost-sample'
                    desc='先完成第10章并等待现场核验。活动开放后在 <code>/menu events</code> 追踪已开放的北境前哨：调查异常踪迹、交付煤炭12个，再20秒内报名战斗。限时4分钟，共3只敌人（含1只<a href="/guide/mechanics.html#scene-monsters">寒霜守卫</a>）。清场后前往独立采样点确认，具体位置随追踪指示。'
                    opening='第三时代起 · 第10章完成后'
                doc+=f'<details class="quest" id="{anchor}"><summary><strong>{E(a["title"])}</strong><span class="category">{opening} · 1–4人</span></summary><p>{desc}</p><ul>'+''.join(f'<li>{E(g["label"])} ×{g["target"]}</li>' for g in a['goals'])+f'</ul><p>实际战斗贡献达10%或真实交付至少4份物资可获得个人礼包；仅点击调查与收尾不够。真实有效贡献仍可分享物资；收尾须有战斗或交付贡献。事件怪不掉落普通战利品或经验。完成后7天内到联络员附近领奖。</p><p><b>个人礼包：</b>{E(a["reward"])}</p>{bonus}</details>'
            elif a.get('id')=='spring2027' and d.get('spring_policy'):
                signin=d['spring_policy']
                doc+=f'<details class="quest" id="spring2027"><summary><strong>{E(a["title"])}</strong><span class="category">时代 {a["era"]} 起</span></summary>{when}<p>收获成熟作物、筹备面包和灯笼，到联络员附近登记。作物按不同位置计数。</p><ul>'+''.join(f'<li>{E(g["label"])} ×{g["target"]}</li>' for g in a['goals'])+f'</ul><p><b>个人礼包：</b>{E(a["reward"])}</p>{bonus}<p><b>个人签到：</b>在联络员附近 (13,72,12)，打开 <code>/menu events</code> 点击春节个人签到，或输入 <code>/wq activities spring</code>。独立领取团圆纪念灯 ×{signin["LANTERN"]}、烟花 ×{signin["FIREWORK_ROCKET"]}，无需等待共享完成。2月14日0点前签到，2月21日0点前领取。</p></details>'
            else:
                doc+=f'<details class="quest"><summary><strong>{E(a["title"])}</strong><span class="category">时代 {a["era"]} 起{(" · 复兴后轮换" if a.get("regional_weekly") else "")}</span></summary>{when}<ul>'+''.join(f'<li>{E(g["label"])} ×{g["target"]}</li>' for g in a['goals'])+f'</ul><p><b>基础奖励：</b>{E(a["reward"])}</p>{bonus}</details>'
    return doc+'</section></div></details>'
def make_pages(d,page,title,demo=False):
    if d.get('p3_plan'):
        import p3_pages
        plan=d['p3_plan']; rules=mechanics(d).replace('四个时代的世界篇章完成后，合格贡献者申请推进；在安全黎明切换。最终时代完成后保持第四档。','完成同一时代的四章主线后，在安全黎明推进；最终时代完成后保持第四档。')
        return {'guide/mechanics.html':page('生存、领地与传送','survival',title('生存、领地与传送','感染、防护、领地与交通')+'<nav class="subnav"><a href="/guide/mechanics.html" aria-current="page">生存机制</a><a href="/guide/travel.html">营地、领地传送与权益券</a></nav><nav class="page-jumps" aria-label="生存常用入口"><a href="#infection">感染治疗</a><a href="#death">死亡规则</a><a href="#territory-tpa">圈地与脱困</a><a href="/guide/travel.html#travel-normal">普通传送</a><a href="#scene-monsters">怪物图鉴</a><a href="#difficulty">刷怪参数</a></nav>'+rules+p3_pages.mechanics_extra()),
                'guide/rewards.html':page('奖励与收藏','rewards',title('奖励与收藏','世界奖池、个人选奖、坐骑与纪念外观')+p3_pages.rewards_page(plan,demo=demo,collectibles=d.get("collectibles"),collection_availability=d.get("special_scene_availability"))),
                'guide/travel.html':page('交通与权益券','survival',title('交通与权益券','营地、领地、TPA与公共航线')+'<nav class="subnav"><a href="/guide/mechanics.html">生存机制</a><a href="/guide/travel.html" aria-current="page">营地、领地传送与权益券</a></nav>'+p3_pages.travel_page(d)),
                'guide/regions.html':page('区域复兴任务','play',title('区域复兴任务','已发现的公共区域、任务与设施')+subnav('regions')+p3_pages.regions_page()),
                'guide/quests.html':page('个人任务与每日委托','play',title('个人任务与每日委托',f'{len(d["quests"])} 项个人任务与轮值委托')+quests(d)),
                'guide/world.html':page('世界主线','play',title('世界主线',f'16篇章 · {sum(len(c["goals"]) for c in plan["chapters"])}项共享目标')+p3_pages.world(plan)),
                'guide/events.html':page('事件与活动','play',title('事件与活动','血月、空投、远征、节日与随机旅人')+events(d)+'''<section class="section"><h2>巡回旅人</h2><p>已发现的公共区域偶尔出现流动NPC，最多一位。出现后约'''+('45' if d.get('upgraded_events') else '30')+'''分钟有效，找到旅人并交谈，携带材料再次确认交付；完成后约6小时冷却。只在已加载公共区域刷新，不进入私人领地。不同角色有独立任务与奖池，使用 <code>/menu events</code> 查看当期实际目标及奖励，在活动详情点「追踪本活动」，手册首页会显示下一步、方向与剩余时间。方向仅供指引，不会传送。也可用 <code>/wq activities</code> 查看文字版。</p></section>''')}
    return {'guide/rewards.html':page('奖励与收藏','rewards',title('奖励与收藏')+'<p>旧赛季共享奖励请查看 <a href="/guide/world.html">世界进度</a>。</p>'),
            'guide/regions.html':page('区域复兴任务','play',title('区域复兴任务')+'<p>游戏内使用 /wq regions 查看。</p>'),
            'guide/travel.html':page('交通与权益券','survival',title('交通与权益券')+'<p>旧赛季规则请查看 <a href="/guide/mechanics.html">生存机制</a>。</p>'),
            'guide/mechanics.html':page('生存机制','survival',title('生存机制','理解刷怪、感染、难度与防护')+mechanics(d)),
            'guide/quests.html':page('个人任务与每日委托','play',title('个人任务与每日委托',f'{len(d["quests"])} 项个人任务与轮值委托')+quests(d)),
            'guide/world.html':page('世界主线','play',title('世界主线',f'{len(d["chapters"])} 篇章 · {sum(len(c["goals"]) for c in d["chapters"])} 项共享目标')+world(d)),
            'guide/events.html':page('事件与活动','play',title('事件与活动','当前活动、血月、空投与节日安排')+events(d))}

