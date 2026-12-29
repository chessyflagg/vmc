const fs=require('fs'),path=require('path');
const root=__dirname,lock=require('./candidate-packs/client-packs-v2-lock.json'),cat=require('./upstream-catalog.json');
const escape=s=>String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
const roles={light:'低配或只想流畅游玩：语音、动态光、性能、食物和快捷操作。',standard:'默认推荐：地表导航、怪物血条、装备耐久、方块识别、背包预览、矿石微光。',immersive:'高配可选：标准版加光影、连贯材质、角色动画、皮肤及环境声音；光影默认关闭。'};
const baseNames=['Fabric API','Simple Voice Chat 2.6.28（Beta）','Sodium 0.9.4','Lithium','FerriteCore','Entity Culling','LambDynamicLights'];
function link(m){return '<a href="https://modrinth.com/'+(m.entry.path.startsWith('resourcepacks/')?'resourcepack':m.entry.path.startsWith('shaderpacks/')?'shader':'mod')+'/'+escape(m.slug)+'/version/'+escape(m.versionId)+'">'+escape(m.title)+' '+escape(m.version)+'</a>'+(m.type!=='release'?'（'+escape(m.type)+'）':'')+(m.exact?'':'（26.4项目标签，内部允许26.4.1；待图形联测）')}
const cards=lock.packs.map((p,i)=>'<div class="mini"><h3>'+escape(p.title)+(i===1?' · 默认推荐':'')+'</h3><p>'+escape(roles[p.tier])+'</p><p><strong><a href="/guide/packs/'+escape(p.file)+'">下载'+escape(p.title)+'（联测候选）</a></strong> · '+p.mods+' 个模组／依赖'+(p.resourcepacks?' + '+p.resourcepacks+' 个资源包':'')+(p.shaderpacks?' + '+p.shaderpacks+' 个光影包':'')+' · 官方文件约 '+(p.download_bytes/1048576).toFixed(1)+' MiB（不含游戏本体）</p><details><summary>版本与组件</summary><p>'+escape(baseNames.join('、'))+'</p><p>'+lock.modules.filter(m=>m.level<=i).map(link).join(' · ')+'</p><p class="small">SHA256：<code>'+p.sha256+'</code></p></details></div>').join('\n');
const optional=[
 ['journeymap','地图替代','与 Xaero 小地图及世界地图二选一，保留个人路标，关闭实体雷达和洞穴地图。'],
 ['inventory-profiles-next','仓库进阶','批量整理、锁定槽位；先确认科技与领奖菜单兼容，不与 Mouse Tweaks 的同类操作重复。'],
 ['durability-tooltip','耐久提示','如希望在背包悬停时看到数字耐久。'],
 ['rei','原版配方查询','与 JEI 二选一；不能替代史莱姆科技和动力机械指南。'],
 ['chatting','聊天进阶','聊天分组与复制消息，注意不要过滤任务/系统提示。'],
 ['dynamic-fps','后台节能','切出游戏时降低后台资源消耗。'],
 ['makeup-ultra-fast-shaders','低开销光影','代替 Complementary，勿同时启用。'],
 ['lithos','32×材质','与矿石微光及服务器资源包检查覆盖顺序。'],
 ['entitytexturefeatures','生物纹理','与 EMF、相配资源包组合测试；不强制安装。'],
 ['entity-model-features','生物模型','与 ETF 一起使用，须有相应资源包才有明显效果。']
];
const optionalCards=optional.map(([slug,role,note])=>{let d=cat[slug],v=d.versions.find(v=>v.game_versions.includes('26.4.1')&&v.version_type==='release');if(!v)throw Error('no exact optional version '+slug);let kind=d.project.project_type==='resourcepack'?'resourcepack':d.project.project_type==='shader'?'shader':'mod';return '<div class="mod"><b>'+escape(role)+' · <a href="https://modrinth.com/'+kind+'/'+slug+'/version/'+v.id+'">'+escape(d.project.title)+' '+escape(v.version_number)+'</a></b><p>'+escape(note)+'</p></div>'}).join('\n');
const old=fs.readFileSync(path.join(root,'start-original.html'),'utf8');const start=old.indexOf('<div class="mini"><h3>新手推荐：先能进服，再按需添加</h3>');const end=old.indexOf('<div class="notice"><strong>皮肤与隐私</strong>',start);if(start<0||end<0)throw Error('guide source changed');
const newSection='<div class="notice"><strong>联测候选</strong><p>独立文件和三档依赖解析已核对；图形客户端及进服菜单尚未联测，未正式发布。</p></div><p>无需整合包也可使用原版 Java 26.4.1 直接连接。按电脑性能与兴趣选择，不要求安装沉浸版。</p><div class="split">'+cards+'</div><div class="mini"><h3>一键导入</h3><ol><li>使用 HMCL / Prism / Modrinth App 等支持 .mrpack 的启动器，选择导入整合包，将其作为新实例安装；官方地址自动下载并校验。</li><li>版本 Java 25／Minecraft 26.4.1／Fabric Loader 0.20.1。</li><li>进入游戏后按 V 设置语音、F 把火把放副手。标准版地图 Y 设置、U 管理路标；关闭实体雷达、洞穴地图和地图传送，已探索地形及普通路标保留。</li><li>沉浸版先关闭光影确认流畅，再在视频设置启用低档预设。切换档位不应覆盖旧实例的路标和按键。</li></ol><p><a href="/guide/packs/wasteland-fabric-26.4.1-v1.mrpack">旧基础版（排障回退）</a> · <a href="/guide/packs/client-packs-v2-lock.json">共同版本及依赖清单</a> · <a href="/guide/packs/SHA256SUMS-v2.txt">SHA256 校验</a></p></div><div class="mini" id="client-extras"><h3>按需拓展（不是必装）</h3><p>请核对组合依赖，不要重复安装不同地图、动态光、配方查看器或同类渲染模组。</p><div class="modlist">'+optionalCards+'</div><p class="small">客户端动态光源与矿石微光只改变显示，不影响实际方块亮度及刷怪规则；禁止透视、自动战斗及绕过服务器传送规则。</p></div>';
const html=old.slice(0,start)+newSection+old.slice(end);
for(const p of lock.packs)if(!html.includes(p.file)||!fs.existsSync(path.join(root,'candidate-packs',p.file)))throw Error('missing link');
if(!html.includes('{{DEATH_RULES}}')||!html.includes('皮肤与隐私'))throw Error('lost old guide content');
fs.writeFileSync(path.join(root,'start-candidate.html'),html);
console.log('GUIDE_CANDIDATE_PASS',lock.packs.length,optional.length,html.length)
