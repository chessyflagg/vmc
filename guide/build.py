#!/usr/bin/env python3
"""从唯一内容源生成玩家手册。仅 Python 标准库。"""
import argparse,csv,html,json,os,pathlib,shutil,tempfile,hashlib,re,struct
from html.parser import HTMLParser
from urllib.parse import urlsplit
import sys
sys.dont_write_bytecode=True
import game_data,game_pages
ROOT=pathlib.Path(__file__).resolve().parent
C=ROOT/'content'
PACKS=ROOT/'packs'
PACK_EXTS={'.mrpack','.json','.txt','.sha256','.sha1'}
PACK_MAX_BYTES=5*1024*1024
PUBLIC=ROOT/'public'
MAP=ROOT.parent/'bluemap/web'
E=lambda s:html.escape(str(s),quote=True)
NAV=[('首页','/guide-zh.html','home'),('入服与整合包','/guide/start.html','start'),('任务与活动','/guide/play.html','play'),('奖励收藏','/guide/rewards.html','rewards'),('生存、领地与传送','/guide/mechanics.html','survival'),('科技','/tech-zh.html','tech'),('地图、指令与反馈','/guide/tools.html','tools')]
def read(s):return (C/s).read_text(encoding='utf-8')
def data(s):return json.loads(read(s))
def asset_version(name):return hashlib.sha256((ROOT/'assets'/name).read_bytes()).hexdigest()[:12]
def page(title,kind,content,demo=False):
    links=''.join(f'<a href="{url}"'+(' aria-current="page"' if key==kind else '')+f'>{label}</a>' for label,url,key in NAV)
    back='<a href="/guide-zh.html">← 返回手册</a>' if kind!='home' else ''
    navigation='<nav class="focus-global-nav" aria-label="主导航">'+back+'<a class="repo-link" href="https://github.com/chessyflagg/vmc" target="_blank" rel="noopener noreferrer" aria-label="VMC GitHub 开源仓库（新标签页）">GitHub<span aria-hidden="true">↗</span></a><details class="focus-menu"><summary>指南目录</summary><div class="focus-menu-links">'+links+'</div></details></nav>'
    demo_attr=' data-demo="true"' if demo else ''
    demo_banner='<aside class="notice" role="note"><strong>离线演示 · 归档公开规则参考</strong><p>不是正式服实时页面：章节、活动、反馈与服务器状态不接入；示例规则不代表当前开放或已结算资格。地图、整合包及皮肤文件未随演示提供。</p></aside>' if demo else ''
    return f'''<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="robots" content="noindex, nofollow"><meta name="description" content="废土复兴玩家手册：任务进度、奖励收藏、生存出行、科技与工具。">
<title>{E(title)} · 废土复兴</title><link rel="icon" type="image/svg+xml" sizes="any" href="/guide/assets/favicon.svg?v={asset_version("favicon.svg")}"><link rel="stylesheet" href="/guide/assets/style.css?v={asset_version("style.css")}"><script defer src="/guide/assets/app.js?v={asset_version("app.js")}"></script></head>
<body data-page="{kind}"{demo_attr}><a class="skip" href="#main">跳到正文</a><header class="site-header"><div><a class="brand" href="/guide-zh.html"><span class="brand-emblem" aria-hidden="true">V</span><span class="brand-copy"><b>废土复兴</b><small>VOLCANO · 生存手册</small></span></a>{navigation}</div></header>
<main id="main" tabindex="-1">{demo_banner}{content}</main>
<footer class="site-footer"><div><a href="/guide-zh.html">玩家手册</a><a href="/guide/commands.html">指令</a><a href="/guide/feedback.html">反馈</a><a href="/guide/changelog.html">更新</a><a href="/guide/admin.html">管理员指南</a><span>Java 26.4.1 · 亲友服</span></div></footer></body></html>'''
def title(h,p=''):
    return f'<div class="page-title"><h1>{E(h)}</h1>'+ (f'<p>{E(p)}</p>' if p else '')+'</div>'
ENTRY_ICONS={'/guide/start.html': '<circle cx="12" cy="12" r="9"/><path d="m15.5 8.5-2 5-5 2 2-5 5-2Z"/>', '/guide/play.html': '<rect x="5" y="5" width="14" height="16" rx="1"/><path d="M9 5V3h6v2M9 11h6m-6 4h6"/>', '/guide/rewards.html': '<path d="m3 9 9-5 9 5v9l-9 4-9-4V9Zm0 0 9 4 9-4M12 13v9m-4-8v2"/>', '/guide/mechanics.html': '<path d="M12 3 4 6v6c0 4 4 7 8 9 4-2 8-5 8-9V6l-8-3Z"/><path d="M12 8v8m-4-4h8"/>', '/tech-zh.html': '<rect x="7" y="7" width="10" height="10" rx="1"/><path d="M10 3v4m4-4v4m-4 10v4m4-4v4M3 10h4m-4 4h4m10-4h4m-4 4h4m-9-4h2v2h-2z"/>', '/': '<path d="m3 6 6-3 6 3 6-3v15l-6 3-6-3-6 3V6Zm6-3v15m6-12v15"/>', '/guide/tools.html': '<path d="M8 3h8l5 5-5 5h-4l-7 7-2-2 7-7V7l4-4"/><path d="M16 3v5h5"/>', '/guide/commands.html': '<path d="M4 5h16v14H4zM7 9l3 3-3 3m5 0h5"/>', '/guide/feedback.html': '<path d="M4 5h16v11H9l-5 4V5Zm4 4h8m-8 3h5"/>', '/guide/changelog.html': '<rect x="5" y="3" width="14" height="18" rx="1"/><path d="M8 8h8m-8 4h8m-8 4h5"/>'}
def card(label,desc,href):
    path=ENTRY_ICONS.get(href,'')
    icon=(f'<svg aria-hidden="true" focusable="false" class="entry-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.55" stroke-linecap="round" stroke-linejoin="round">{path}</svg>' if path else '')
    return f'<a class="entry" href="{href}">{icon}<strong>{E(label)}</strong><span>{E(desc)}</span><span aria-hidden="true" class="arrow">→</span></a>'
def choose(v,labels):
    return f'<option value="">全部{v}</option>'+''.join(f'<option value="{E(x)}">{E(x)}</option>' for x in labels)
def command_list(commands,role):
    rows=[x for x in commands if x['role']==role]
    groups=list(dict.fromkeys(x['group'] for x in rows))
    def render_row(x):
        cmd=E(x['command']);name=E(x['title']);desc=E(x['description']);group=E(x['group'])
        search=E(' '.join([x['command'],x['title'],x['description'],x['group'],x.get('keywords','')]))
        return f'<article class="command" data-group="{group}" data-search="{search}"><div class="command-info"><span class="category">{group}</span><h3>{name}</h3><p>{desc}</p></div><div class="cmdline"><code>{cmd}</code><button type="button" data-copy="{cmd}" aria-label="复制 {name}">复制</button></div></article>'
    controls='''<div class="tools"><label>搜索命令<input id="filter-q" type="search" placeholder="传送 / 科技 / 领地" autocomplete="off"></label><label>分类<select id="filter-group">'''+choose('分类',groups)+'''</select></label><button type="button" id="clear-filter">清除</button></div>
<p id="result-count" class="small" role="status">'''+str(len(rows))+''' 条命令</p><p id="empty" class="empty" hidden>没有匹配的命令，试试其他关键词。</p>'''
    if role=='管理员':
        return '<section class="section search-section"><h2>管理员命令</h2>'+controls+'<div id="filter-list" class="command-list">'+''.join(render_row(x) for x in rows)+'</div><p id="toast" class="small" role="status"></p></section>'
    result='<section class="section search-section"><h2>搜索指令</h2>'+controls
    common=[x for x in rows if x.get('common')]
    quick=sorted(common,key=lambda x:x.get('commonOrder',999))[:10]
    result+='<div id="command-quick-panel"><h3>最常用</h3><div class="focus-command-grid">'+''.join('<article><strong>'+E(x['title'])+'</strong><div class="cmdline"><code>'+E(x['command'])+'</code><button type="button" data-copy="'+E(x['command'])+'" aria-label="复制 '+E(x['title'])+'">复制</button></div></article>' for x in quick)+'</div></div>'
    result+='<h3>完整玩家命令索引</h3><p class="small">按分类展开；也可直接搜索中文关键词、指令或用途。</p><div id="filter-list" class="command-list">'
    for group in groups:
        entries=[x for x in rows if x['group']==group]
        result+=f'<details class="list-group" data-list-group><summary>{E(group)} <span class="small">· {len(entries)} 条</span></summary><div class="group-items">'+''.join(render_row(x) for x in entries)+'</div></details>'
    return result+'</div><p id="toast" class="small" role="status"></p></section>'

def industrial_start(game):
    path=C/'industrial-start.json'
    if not path.is_file():return ''
    spec=json.loads(path.read_text(encoding='utf-8'))
    assert spec['schema']==1 and len(spec['cards'])==3
    quest=next((q for q in game['quests'] if q['id']==spec['questId']),None)
    if quest is None:return '' # incomplete deployment: never advertise an unavailable commission
    reward=[*quest['rewards']]
    if quest['exp']:reward.append(f"经验 {quest['exp']} 点")
    doc='<section class="section" id="industrial-start"><h2>'+E(spec['title'])+'</h2><p>'+E(spec['intro'])+'</p>'
    doc+='<article class="mini"><h3>'+E(quest['name'])+'</h3><p>'+E(quest['intro'])+'</p><p><b>奖励：</b>'+E(' · '.join(reward))+'</p><a href="/guide/quests.html#quest-'+E(quest['id'])+'">查看任务前置、领取位置与完整奖励 →</a></article>'
    doc+='<div class="entry-grid">'
    for item in spec['cards']:
        doc+='<article class="mini"><h3>'+E(item['title'])+'</h3><ul>'+''.join('<li>'+E(line)+'</li>' for line in item['lines'])+'</ul></article>'
    doc+='</div>'
    if spec.get('routes'):
        assert len(spec['routes'])==3 and {x['slot'] for x in spec['routes']}=={11,13,15}
        doc+='<h3>中高级工业路线</h3><div class="entry-grid">'
        for item in spec['routes']:
            doc+='<article class="mini"><h3>'+E(item['title'])+'</h3><ul>'+''.join('<li>'+E(line)+'</li>' for line in item['lines'])+'</ul></article>'
        doc+='</div>'
    return doc+'<p class="small">游戏内入口：<code>/menu tech</code>。具体配方、研究和物品以原生科技指南为准。</p></section>'
def current_tool_settings(spec,items_path=None):
    # Only project the exact public settings named by the shared P4 resource.
    path=items_path if items_path is not None else ROOT.parent/'plugins/Slimefun/Items.yml'
    try:
        import yaml
    except ImportError:
        return {}
    try:
        raw=yaml.safe_load(pathlib.Path(path).read_text(encoding='utf-8'))
    except (OSError,UnicodeError,yaml.YAMLError):
        return {}
    if not isinstance(raw,dict):return {}
    result={}
    for c in spec['itemSettings']:
        node=raw.get(c['item'])
        value=node.get(c['setting']) if isinstance(node,dict) else None
        if type(value) is int and value>0:result[(c['item'],c['setting'])]=value
    return result
def current_industry_research(spec,research_path=None):
    # Project only these five public native research costs; never infer a missing value.
    path=research_path if research_path is not None else ROOT.parent/'plugins/Slimefun/Researches.yml'
    try:
        import yaml
    except ImportError:
        return {}
    try:
        raw=yaml.safe_load(pathlib.Path(path).read_text(encoding='utf-8'))
    except (OSError,UnicodeError,yaml.YAMLError):
        return {}
    items=raw.get('slimefun',{}) if isinstance(raw,dict) else {}
    result={}
    for key in ('copper_wire','gilded_iron','electric_motor','cargo_basics','cargo_nodes'):
        data=items.get(key,{}) if isinstance(items,dict) else {}
        if isinstance(data,dict) and data.get('enabled') is True and type(data.get('cost')) is int and data['cost']>0:result[key]=data['cost']
    return result

def p4_supplement(game,items_path=None,demo=False,research_path=None):
    path=C/'p4-supplement.json'
    if not path.is_file():return ''
    # The projection is deployed with the exact same data resource as the game plugin.
    spec=json.loads(path.read_text(encoding='utf-8'))
    assert spec['schema']==1 and len(spec['milestones'])==6
    tool_settings={} if demo else current_tool_settings(spec,items_path)
    prereq={m['questId'] for m in spec['milestones'] if m['requirementType']=='quest'}
    if not prereq or not prereq.issubset({q['id'] for q in game['quests']}):return ''
    doc='<section class="section" id="industrial-milestones"><h2>'+E(spec['title'])+'</h2><p>'+E(spec['intro'])+'</p>'
    doc+='<p>这里展示公共任务规则与一次性奖励。个人研究、登记、完成与待领状态仅在游戏内查看：<code>/menu tech</code>。不计入世界任务贡献。</p>'
    costs=current_industry_research(spec,(ROOT.parent/'fresh/configs/Slimefun/Researches.yml') if demo and research_path is None else research_path)
    doc+='<p><b>当前入门研究：</b>'+E(' · '.join(spec['researchNames'][key]+' '+(str(costs[key])+'级' if key in costs else '以游戏为准') for key in ('copper_wire','gilded_iron','electric_motor','cargo_basics','cargo_nodes')))+'</p><div class="entry-grid">'
    for m in spec['milestones']:
        rewards=m['rewards'];items=[]
        if rewards['xp']:items.append('研究经验 '+str(rewards['xp'])+' 点（研究经验瓶）')
        items.extend(i['name']+' ×'+str(i['amount']) for i in rewards['items'])
        assert items
        doc+='<article class="mini" id="industry-'+E(m['id'])+'"><span class="category">阶段 '+E(str(m['step']))+'</span><h3>'+E(m['title'])+'</h3><p><b>达成条件：</b>'+E(m['requirement'])+'</p><p><b>一次性奖励：</b>'+E(' · '.join(items))+'</p><p class="small">'+E(m['note'])+'</p><p class="small">领取：<code>/wq industry claim '+E(m['id'])+'</code></p></article>'
    doc+='</div><p>工坊入口：<code>/wq industry register</code>；自动取料核验：<code>/wq industry cargo</code>。也可在 <code>/menu tech</code> 点击。</p><p class="small">完整用法见 <a href="/guide/commands.html">指令查询</a>，实际状态以游戏内核验结果为准。</p></section>'
    doc+='<section class="section" id="equipment-tips"><h2>实用装备推荐</h2><p>按用途选择装备，不必一味追求数值；原生配方及研究要求仍以游戏科技指南为准。</p><div class="entry-grid">'
    for tip in spec['equipmentTips']:
        note=tip['note']
        if tip['itemId']=='PICKAXE_OF_VEIN_MINING':
            setting=next((c for c in spec['itemSettings'] if c['item']==tip['itemId']),None)
            actual=tool_settings.get((setting['item'],setting['setting'])) if setting else None
            note='连采上限：'+(str(actual)+' 块（当前配置）' if actual is not None else '以实际游戏配置为准')+'；领地保护验收前不承诺提升，请仅在授权区域使用。'
        doc+='<article class="mini"><span class="category">'+E(tip['scenario'])+'</span><h3>'+E(tip['name'])+'</h3><p>'+E(note)+'</p><p class="small">搜索：<code>/sfzh '+E(tip['search'])+'</code></p></article>'
    doc+='</div><h3>战斗增强适用范围</h3><ul>'
    for effect in (spec['combat']['vampireBlade'],spec['combat']['slimeSteel']):
        doc+='<li><b>'+E(effect['name'])+'：</b>'+E(effect['description'])+'</li>'
    doc+='</ul><h3>研究减负</h3><table class="rules-table"><thead><tr><th>研究</th><th>原等级</th><th>新等级</th></tr></thead><tbody>'
    for c in spec['researchCosts']:
        doc+='<tr><td data-label="研究">'+E(c['name'])+'</td><td data-label="原等级">'+E(str(c['from']))+'</td><td data-label="新等级">'+E(str(c['to']))+'</td></tr>'
    doc+='</tbody></table><h3>实用工具参数</h3><ul>'
    for c in spec['itemSettings']:
        actual=tool_settings.get((c['item'],c['setting']))
        shown=str(actual)+'（当前配置）' if actual is not None else '以实际游戏配置为准'
        doc+='<li>'+E(c['name'])+'：'+E(shown)+'</li>'
    doc+='</ul><p class="small">只展示实际 Items.yml 配置；未通过领地保护验收的增量不作承诺，实际游戏效果以原生运行状态为准。</p></section>'
    return doc
TECH_PAGE_SIZE=16
def tech_rows(rows):
    return ''.join(f'<tr><td>{E(group)}</td> <td>{E(zh)}</td> <td>{E(en)}</td> <td><code>{E(id_)}</code></td></tr>' for group,zh,en,id_ in rows)
def tech_table(rows,index_url):
    groups=list(dict.fromkeys(r[0] for r in rows))
    result='''<section id="index" class="section search-section"><h2>中英科技索引</h2><p>按中文名、英文名或物品 ID 搜索。配方、研究与实际物品以游戏内指南为准。</p>
<div class="tools" id="tech-controls" hidden><label>搜索物品<input id="filter-q" type="search" placeholder="量子 / 发电 / Network Controller / 物品 ID" autocomplete="off"></label><label>插件<select id="filter-group">'''+choose('插件',groups)+'''</select></label><button type="button" id="clear-filter">清除</button></div>
<p class="small"><a href="/guide/tech-index-all.html#index">完整静态列表（可用浏览器查找）</a></p>
<p id="result-count" role="status" class="small">'''+f'共 {len(rows)} 项 · 预览前 {min(len(rows),TECH_PAGE_SIZE)} 项'+'''</p><p id="empty" class="empty" hidden>没有匹配的物品。</p>
<table class="tech-table"><thead><tr><th>插件</th><th>中文名称</th><th>英文名称</th><th>物品 ID</th></tr></thead><tbody id="filter-list" data-page-size="'''+str(TECH_PAGE_SIZE)+'" data-total="'+str(len(rows))+'" data-index-url="'+E(index_url)+'">'+tech_rows(rows[:TECH_PAGE_SIZE])
    return result+'</tbody></table><div id="tech-pagination" hidden><button id="tech-prev" type="button" disabled>上一页</button> <span id="tech-page" class="small"></span> <button id="show-more" type="button">下一页</button></div>'+read('tech-sources.html')+'</section>'
def tech_full_table(rows):
    return '<section id="index" class="section"><h2>完整科技索引</h2><p>共 '+str(len(rows))+' 项。可用浏览器的查找功能（Ctrl+F / 手机菜单中的在页面中查找）按中文、英文或物品 ID 搜索，或返回 <a href="/tech-zh.html#index">快速科技索引</a>。</p><table class="tech-table"><thead><tr><th>插件</th><th>中文名称</th><th>英文名称</th><th>物品 ID</th></tr></thead><tbody>'+tech_rows(rows)+'</tbody></table>'+read('tech-sources.html')+'</section>'
def changes(logs):
    def render(a):
        return f'<article><time datetime="{E(a["date"])}">{E(a["date"])}</time><h2>{E(a["title"])}</h2><ul>'+''.join(f'<li>{E(s)}</li>' for s in a['changes'])+'</ul></article>'
    by_day={}
    for a in logs:by_day.setdefault(a['date'],[]).append(a)
    if not by_day:return '<section class="section changelog"></section>'
    today,*older=by_day
    latest=''.join(render(a) for a in by_day[today])
    history=''.join(game_pages.disclosure(E(day)+' · '+str(len(by_day[day]))+' 项更新',''.join(render(a) for a in by_day[day])) for day in older)
    return '<section class="section changelog">'+latest+history+'</section>'
class Check(HTMLParser):
    def __init__(self): super().__init__();self.refs=[];self.ids=set()
    def handle_starttag(self,tag,attrs):
        d=dict(attrs)
        if 'id' in d:
            assert d['id'] not in self.ids,('duplicate id',d['id'])
            self.ids.add(d['id'])
        for field in ['href','src','data-index-url']:
            if field in d:self.refs.append(d[field])
def collect_packs(pack_root=PACKS):
    pack_files={}
    if not pack_root.is_dir():return pack_files
    entries=[p for p in sorted(pack_root.iterdir()) if p.is_file() and not p.is_symlink() and not p.name.startswith('.')]
    for p in entries:
        assert p.suffix.lower() in PACK_EXTS,('disallowed pack extension',p.name)
        raw=p.read_bytes()
        assert len(raw)<=PACK_MAX_BYTES,('pack file too large',p.name,len(raw))
        pack_files[f'guide/packs/{p.name}']=raw
    sums_key='guide/packs/SHA256SUMS.txt'
    mrpacks=[p.name for p in entries if p.suffix.lower()=='.mrpack']
    if mrpacks:assert sums_key in pack_files,('missing SHA256SUMS.txt for packs',)
    if sums_key in pack_files:
        verified=set()
        for line in pack_files[sums_key].decode('utf-8').splitlines():
            line=line.strip()
            if not line or line.startswith('#'):continue
            parts=line.split(None,1)
            assert len(parts)==2 and len(parts[0])==64,('invalid SHA256SUMS line',line)
            digest,fname=parts[0].lower(),parts[1].lstrip('*')
            key=f'guide/packs/{fname}'
            assert key in pack_files,('SHA256SUMS references missing file',fname)
            actual=hashlib.sha256(pack_files[key]).hexdigest()
            assert actual==digest,('SHA256 mismatch',fname,actual,digest)
            verified.add(fname)
        for m in mrpacks:assert m in verified,('mrpack missing from SHA256SUMS.txt',m)
    return pack_files
def demo_game():
    """Archived public rules; never read an instance or its status in demo mode."""
    game=data('game-data.json')
    old_preview=game.pop('p3_plan',{})
    # Reject stale demos rather than guessing. Check the campaign and duplicated rule tables.
    _,fp,sha=game_data.plan(ROOT.parent/'rules/campaign.tsv')
    if game['fingerprint']!=fp or game['campaign_sha256']!=sha:
        raise ValueError('demo public rule snapshot stale; regenerate with an authorized instance')
    resources=ROOT.parent/'plugins/progression/resources'
    if (ROOT.parent/'rules/campaign.tsv').read_bytes()!=(resources/'campaign.tsv').read_bytes():
        raise ValueError('demo campaign source/resource mismatch')
    for n in ('p4-world-reward-policy.json','p4-world-reward-policy-v4.json','p4-world-reward-policy-v4-midgame.json','p4-world-reward-policy-v4-scarcity.json','p4-supplement.json','industrial-start.json'):
        if (C/n).read_bytes()!=(resources/n).read_bytes():
            raise ValueError('demo guide/game rule mismatch: '+n)
    # Only the archived rule revision boundary is retained, not its actual freeze/status.
    return game,old_preview.get('p4_first')

def demo_client_links(content):
    """No binary or download links in the source-only preview."""
    return re.sub(r'<a\b[^>]*href="/guide/packs/[^"]+"[^>]*>(.*?)</a>',
                  r'<span class="demo-unavailable" aria-disabled="true">\1（演示不提供文件）</span>',content,flags=re.S)

def generate(instance_root=None,demo=False):
    instance=pathlib.Path(instance_root).resolve() if instance_root is not None else ROOT.parent
    asset_root=instance/'guide'
    if demo:
        game,first=demo_game()
    else:
        game=game_data.collect(instance)
    collectible_manifest=C/'collectibles.json'
    collectible_files={}
    if collectible_manifest.is_file():
        manifest=json.loads(collectible_manifest.read_text(encoding='utf-8'))
        if manifest['version']!='26.4.1' or manifest['pack_format']!=[104,0]:raise ValueError('collectible pack version')
        if demo:
            game['collectibles']=manifest
        elif (asset_root/'collectibles'/manifest['filename']).is_file():
            for name,digest,maximum in ((manifest['filename'],manifest['sha256'],256*1024),(manifest['preview']['filename'],manifest['preview']['sha256'],512*1024)):
                if not re.fullmatch(r'[A-Za-z0-9_.-]+',name):raise ValueError('collectible asset name')
                raw=(asset_root/'collectibles'/name).read_bytes()
                if not 0<len(raw)<=maximum or hashlib.sha256(raw).hexdigest()!=digest:raise ValueError('collectible asset checksum')
                collectible_files['guide/assets/collectibles/'+name]=raw
            game['collectibles']=manifest
    render_page=lambda t,k,c: page(t,k,c,demo=demo)
    if (C/"p3-plan.json").is_file():
        import p3_pages
        game["p3_plan"]=p3_pages.load(C/"p3-plan.json")
        for chapter in game["p3_plan"]["chapters"]:
            for goal in chapter["goals"]:
                info=game.get('midgame_guide',{})
                if goal['id']+'.title' in info:goal['title']=info[goal['id']+'.title']
                if goal['id']+'.hint' in info:goal['midgame_hint']=info[goal['id']+'.hint']
        # Same projection and digest checks for both real and deliberately synthetic previews.
        p4path=C/"p4-world-reward-policy.json"
        v4path=C/"p4-world-reward-policy-v4.json"
        midgame_path=C/"p4-world-reward-policy-v4-midgame.json"
        scarcity_path=C/"p4-world-reward-policy-v4-scarcity.json"
        statuspath=instance/"plugins/WastelandProgression/p3-public-world.json"
        current=None
        if demo and p4path.is_file() and first is not None:
            base_sha=hashlib.sha256(p4path.read_bytes()).hexdigest()
            revision_sha=hashlib.sha256((scarcity_path if scarcity_path.is_file() else midgame_path if midgame_path.is_file() else v4path if v4path.is_file() else p4path).read_bytes()).hexdigest()
            plan=game["p3_plan"]
            # All chapters are hypothetical locked previews; no actual progress or rank is loaded.
            current={"p4PolicySha":base_sha,"catalogSha256":plan["catalogSha256"],
                     "seasonId":plan["seasonId"],"p4FirstChapter":first,
                     "chapters":[{"id":n,"state":"locked","p4ChapterPolicySha":revision_sha,
                                  "p4PolicyFrozen":False} for n in range(1,17)]}
        elif not demo and p4path.is_file() and statuspath.is_file():
            current=json.loads(statuspath.read_text(encoding="utf-8"))
        if current is not None:
            from p4_policy_projection import project
            if project(game["p3_plan"],current,p4path.read_bytes(),v4path.read_bytes() if v4path.is_file() else None,midgame_path.read_bytes() if midgame_path.is_file() else None,scarcity_path.read_bytes() if scarcity_path.is_file() else None):
                p3_pages.NAMES.update(game["p3_plan"].get("p4_gear_names",{}))
            elif demo:raise ValueError('demo public reward plan does not bind to its policy')

    cmds=data('p3-commands.json' if game.get('p3_plan') else 'commands.json');logs=data('changelog.json')
    if game.get("resource_world"):
        known={x["command"] for x in cmds}
        cmds += [x for x in game_data.resource_commands() if x["command"] not in known]
    assert cmds and logs and all(x['role'] in ('玩家','管理员') and x['command'] and x['title'] for x in cmds)
    assert len({(x['role'],x['command']) for x in cmds})==len(cmds)
    assert all(len(x['date'])==10 and x['changes'] for x in logs)
    with (C/'tech.tsv').open(encoding='utf-8',newline='') as f:
        r=csv.reader(f,delimiter='\t');next(r);rows=list(r)
    for index in (C/'mechanical-index.tsv',C/'fastmachines-index.tsv'):
        if not index.is_file():continue
        with index.open(encoding='utf-8',newline='') as f:
            r=csv.reader(f,delimiter='\t');next(r);extra=list(r)
        assert extra and len({r[3] for r in extra})==len(extra), 'duplicate or empty addon index'
        assert not ({r[3] for r in rows}&{r[3] for r in extra})
        rows.extend(extra)
    assert rows and all(len(r)==4 and all(r) for r in rows)
    # Compact, versioned search payload shares the exact merged TSV rows with
    # the initial HTML preview and the opt-in full static table.
    tech_index=json.dumps(rows,ensure_ascii=False,separators=(',',':'))+'\n'
    tech_index_url='/guide/assets/tech-index.json?v='+hashlib.sha256(tech_index.encode('utf-8')).hexdigest()[:12]
    home='<div class="focus-page-top">'+title('玩家手册')+'''<section class="status-box server-strip focus-server" aria-label="服务器运行状态"><div class="status-top"><span class="status-dot" id="status-dot"></span><strong id="server-status">正在获取状态</strong><span id="server-count"></span></div><details class="server-meta"><summary>状态详情</summary><div class="server-meta-watermark"><div class="status-info"><span id="server-version">Java 26.4.1</span><span id="status-time">等待更新</span></div><p class="small">游戏本机状态 · 服务器地址向服主索取</p></div></details></section></div>'''
    home+='''<section id="notice-panel" class="notice-panel" aria-label="服务器公告" hidden><article id="maintenance-card" class="notice-card maintenance-card" hidden><span class="category">维护通知</span><h2 id="maintenance-title"></h2><p id="maintenance-message"></p><p id="maintenance-time" class="small"></p></article></section>'''
    home+=f'''<details id="announcement-panel" class="focus-fold focus-updates" data-combined="true" data-latest-day="{E(logs[0]['date'])}" data-latest-title="{E(logs[0]['title'])}"><summary><span class="update-line"><span>公告与更新</span><strong id="update-summary-title">{E(logs[0]['title'])}</strong></span></summary><div class="focus-fold-body"><article id="announcement-card" hidden><strong id="announcement-title"></strong><p id="announcement-message"></p><a id="announcement-link" href="/guide/changelog.html">公告详情 →</a></article><p class="latest-update-line"><time>{E(logs[0]['date'])}</time> <a href="/guide/changelog.html">{E(logs[0]['title'])} →</a></p><a href="/guide/changelog.html">查看完整更新日志</a></div></details>'''
    if game.get('p3_plan'):
        home+=p3_pages.chapter_context(game['p3_plan'])
        home+='<section id="home-activity" class="section home-activity"><div class="home-activity-heading"><h2>正在进行的活动</h2><a id="home-event-link" href="/guide/events.html#active-periods">查看事件与活动 →</a></div><p id="event-fresh" class="small">正在同步活动状态。</p><div id="active-events" data-summary="true"></div></section>'
    common_links=(('个人任务与每日委托','/guide/quests.html'),('科技查询','/tech-zh.html#index'),('领地与传送','/guide/mechanics.html#territory-tpa'),('网页地图','/'),('常用指令','/guide/commands.html'),('整合包下载','/guide/start.html#client'))
    home+='<section class="focus-common" aria-label="常用功能"><h2>常用功能</h2><div class="focus-common-grid">'+''.join(f'<a class="focus-common-link" href="{E(href)}">{E(label)}<span class="link-arrow" aria-hidden="true">→</span></a>' for label,href in common_links)+'</div></section>'
    more_links=(('世界主线','/guide/world.html'),('全部奖励与收藏','/guide/rewards.html'),('区域复兴任务','/guide/regions.html'),('生存规则','/guide/mechanics.html'),('队友定位','/guide/tools.html#player-locator'),('问题反馈','/guide/feedback.html'))
    more_directory='<div class="focus-more-grid">'+''.join(f'<a class="focus-more-link" href="{E(href)}">{E(label)}<span class="link-arrow" aria-hidden="true">→</span></a>' for label,href in more_links)+'</div>'
    home+=game_pages.disclosure('更多玩法',more_directory)
    p3_start=read("start.html");p3_play=read("play.html");admin=read("admin.html")
    if game.get("p3_plan"):
        import p3_pages
        p3_start=p3_pages.start(p3_start);p3_play=p3_pages.play(game);admin=admin.replace("worldquest admin-status","worldquest season status")
    if demo:p3_start=demo_client_links(p3_start)
    industrial=industrial_start(game);supplement=p4_supplement(game,instance/"plugins/Slimefun/Items.yml",demo=demo)
    tech_jumps='<nav class="page-jumps" aria-label="科技常用入口"><a class="action-link primary-action" href="#index">查物品与 ID →</a>'
    if industrial:tech_jumps+='<a href="#industrial-start">工业起步</a>'
    if supplement:tech_jumps+='<a href="#industrial-milestones">个人里程碑</a><a href="#equipment-tips">实用装备</a>'
    tech_jumps+='</nav>'
    pages={
      'guide-zh.html':render_page('玩家手册','home',home),
      'guide/start.html':render_page('入服与整合包','start',title('入服与整合包','服务器连接、整合包下载与首日引导')+'<nav class="page-jumps start-jumps" aria-label="入服与整合包跳转"><a href="#join">加入服务器</a><a href="#client">整合包下载</a><a href="#start">第一天指南</a></nav>'+p3_start.replace('{{DEATH_RULES}}',E(game_data.death_text(game['death_rules'])))),
      'guide/play.html':render_page('任务与活动','play',title('任务与活动','世界主线、个人任务、区域、活动')+game_pages.overview()+p3_play),
      'guide/commands.html':render_page('命令速查','tools',title('命令速查','玩家可用指令')+command_list(cmds,'玩家')),
      'guide/admin.html':render_page('管理员指南','admin',title('管理员指南','维护、诊断与事件管理')+admin+command_list(cmds,'管理员')),
      'guide/changelog.html':render_page('更新日志','tools',title('更新日志')+changes(logs)),
      'guide/feedback.html':render_page('反馈公示','tools',title('反馈公示','游玩问题与建议')+read('feedback.html')),
      'guide/tools.html':render_page('地图、指令与反馈','tools',title('地图、指令与反馈','地图、命令、反馈与服务器更新')+
          '<div class="entry-grid">'+''.join(card(*x) for x in [('网页地图','查看已探索地图和标记','/'),('队友定位','游戏内地图与位置共享','/guide/tools.html#player-locator'),('命令速查','按中文关键词查询玩家用法','/guide/commands.html'),('公开反馈','查看反馈处理进度（提交请在游戏内）','/guide/feedback.html'),('更新日志','最近的玩法和规则调整','/guide/changelog.html')])+'</div>'+read('tracker.html')+'<section class="section"><h2>游戏反馈</h2><div class="cmdline"><code>/feedback 内容</code><button type="button" data-copy="/feedback ">复制游戏内反馈指令</button></div></section>'),
      'tech-zh.html':render_page('科技索引','tech',title('科技索引',f'{len(rows)} 项中英物品与发展路线')+tech_jumps+tech_table(rows,tech_index_url)+industrial+supplement+read('tech-intro.html')),
      'guide/tech-index-all.html':render_page('完整科技索引','tech',title('完整科技索引',f'{len(rows)} 项中英物品名称')+tech_full_table(rows)),
    }
    pages.update(game_pages.make_pages(game,render_page,title,demo=demo))
    if demo:
        # Existing map links target '/', a real BlueMap page in production.
        pages['index.html']=render_page('地图不可用（演示）','tools',title('网页地图（演示）')+
            '<p>离线源码演示不包含实际地图或世界存档。</p><p><a href="/guide-zh.html">返回手册 →</a></p>')
    files={**pages,'guide/assets/tech-index.json':tech_index,'guide/assets/favicon.svg':(ROOT/'assets/favicon.svg').read_text(encoding='utf-8'),'guide/assets/style.css':(ROOT/'assets/style.css').read_text(),'guide/assets/app.js':(ROOT/'assets/app.js').read_text(),'guide/health.txt':'wasteland-guide-v1\n'}
    pack_files={} if demo else collect_packs(asset_root/"packs")
    pack_files.update(collectible_files)
    # Actual binary publication stays strict; only demo omits assets.
    plan=json.loads((C/'p3-plan.json').read_text(encoding='utf-8'))
    gallery=plan.get('skinGallery')
    if gallery and not demo:
        assert gallery.get('schemaVersion')==1 and gallery.get('original') is True
        for entry in gallery['skins']+[gallery['preview']]:
            filename=entry['filename']
            assert re.fullmatch(r'[a-z0-9-]+\.png',filename)
            raw=(asset_root/'skins'/filename).read_bytes()
            assert 0<len(raw)<=32768 and raw.startswith(b'\x89PNG\r\n\x1a\n')
            assert hashlib.sha256(raw).hexdigest()==entry['sha256']
            w,h=struct.unpack('>II',raw[16:24])
            if 'skinType' in entry: assert (w,h)==(64,64)
            pack_files['guide/assets/skins/'+filename]=raw
    known_targets=set(files)|set(pack_files)
    checks={}
    for name,body in pages.items():
        c=Check();c.feed(body);checks[name]=c
    for name,c in checks.items():
        for ref in c.refs:
            u=urlsplit(ref)
            if u.scheme or u.netloc or u.path=='/':continue
            target=u.path.lstrip('/') if u.path else name
            assert target in known_targets,(name,'unknown link',ref)
            if u.fragment and target in checks:assert u.fragment in checks[target].ids,(name,'unknown anchor',ref)
    return files,pack_files,len(cmds),len(rows),game
def write_atomic(base,name,s):
    p=base/name;p.parent.mkdir(parents=True,exist_ok=True)
    fd,tmp=tempfile.mkstemp(prefix='.'+p.name+'.',dir=p.parent)
    try:
        with os.fdopen(fd,'w',encoding='utf-8') as f:f.write(s)
        os.chmod(tmp,0o644);os.replace(tmp,p)
    finally:
        if os.path.exists(tmp):os.unlink(tmp)
def write_atomic_bytes(base,name,b):
    p=base/name;p.parent.mkdir(parents=True,exist_ok=True)
    fd,tmp=tempfile.mkstemp(prefix='.'+p.name+'.',dir=p.parent)
    try:
        with os.fdopen(fd,'wb') as f:f.write(b)
        os.chmod(tmp,0o644);os.replace(tmp,p)
    finally:
        if os.path.exists(tmp):os.unlink(tmp)
def main():
    p=argparse.ArgumentParser()
    p.add_argument('--publish',action='store_true',help='同步到现有 BlueMap 网页作为兼容回退')
    p.add_argument('--demo',action='store_true',help='从归档公开规则构建离线演示，不连接实例')
    p.add_argument('--instance-root',type=pathlib.Path,help='只读指定实例以提取实际规则与已授权资产，默认现有目录')
    p.add_argument('--output',type=pathlib.Path,help='生成目录；离线演示默认 build-output/guide-demo/public')
    a=p.parse_args()
    if a.demo and (a.publish or a.instance_root is not None):
        p.error('--demo cannot use --publish or --instance-root')
    if a.publish and (a.instance_root is not None or a.output is not None):
        p.error('--publish is only available in the original instance guide directory')
    external=a.instance_root is not None
    if a.demo:
        default=ROOT.parent/'build-output/guide-demo/public'
    elif external:
        default=ROOT.parent/'build-output/guide-instance/public'
    else:
        default=PUBLIC
    output=(a.output or default).resolve()
    if a.demo:
        # Never overwrite a deployment or a non-demo directory.
        if output in (PUBLIC.resolve(),MAP.resolve()) or any(x.resolve() in output.parents for x in (ROOT,MAP)) or output==ROOT or output in ROOT.parents:
            p.error('demo output must not be a deployment or source root')
        marker=output/'.vmc-guide-demo'
        if output.exists() and (not output.is_dir() or (any(output.iterdir()) and
                (not marker.is_file() or marker.is_symlink() or marker.read_text()!='offline public rules preview\n'))):
            p.error('demo output must be empty or a marked previous demo')
        if output.exists() and any(x.is_symlink() for x in output.rglob('*')):
            p.error('demo output must not contain symlinks')
    if external:
        instance=a.instance_root.resolve()
        if output==instance or output in instance.parents or instance in output.parents:
            p.error('--instance-root is read-only; use output outside that instance')
    files,pack_files,n,m,game=generate(a.instance_root,demo=a.demo)
    if not a.demo and not external and a.output is None:
        write_atomic(C,'game-data.json',json.dumps(game,ensure_ascii=False,separators=(',',':'))+'\n')
    if a.demo:write_atomic(output,'.vmc-guide-demo','offline public rules preview\n')
    for name,body in files.items():write_atomic(output,name,body)
    for name,raw in pack_files.items():write_atomic_bytes(output,name,raw)
    if a.publish:
        assert MAP.is_dir() and ROOT.name=='guide'
        for name,body in files.items():write_atomic(MAP,name,body)
        for name,raw in pack_files.items():write_atomic_bytes(MAP,name,raw)
    print(f'OK: {len(files)} files, {len(pack_files)} pack files, {n} commands, {m} technology entries')
    if a.demo or external or a.output is not None:print('Output:',output)
if __name__=='__main__':main()

