(()=>{"use strict";
const $=id=>document.getElementById(id),norm=x=>String(x).normalize("NFKC").toLowerCase().trim();
function revealAnchor(){if(!location.hash)return;let id;try{id=decodeURIComponent(location.hash.slice(1))}catch{return}const el=$(id);if(!el)return;for(let x=el;x;x=x.parentElement)if(x.tagName==="DETAILS")x.open=true;requestAnimationFrame(()=>el.scrollIntoView({block:"start"}))}window.addEventListener("hashchange",revealAnchor);if(location.hash)revealAnchor();
const legacy={"#start":"/guide/start.html","#client":"/guide/start.html#client","#gameplay":"/guide/play.html","#commands":"/guide/commands.html","#admin":"/guide/admin.html","#admin-commands":"/guide/admin.html"};
if(document.body.dataset.page==="home"&&legacy[location.hash]){location.replace(legacy[location.hash]);return}
const q=$("filter-q"),g=$("filter-group"),list=$("filter-list"),count=$("result-count"),empty=$("empty"),more=$("show-more");
if(q&&g&&list&&list.dataset.indexUrl){
  // First page is server-rendered; fetch once on search or pagination.
  // Keep one bounded page of table nodes in the DOM.
  const size=Number(list.dataset.pageSize),total=Number(list.dataset.total),prev=$("tech-prev"),page=$("tech-page"),pagination=$("tech-pagination");
  let index=null,pending=null,request=0,position=0,composing=false;
  $("tech-controls").hidden=false;pagination.hidden=total<=size;
  prev.disabled=true;more.disabled=total<=size;page.textContent="第 1 / "+Math.ceil(total/size)+" 页";
  function load(){
    if(index)return Promise.resolve(index);
    if(!pending)pending=(async()=>{
      try {
        const r=await fetch(list.dataset.indexUrl,{signal:AbortSignal.timeout(8000)});
        if(!r.ok)throw Error("HTTP");
        const rows=await r.json();
        if(!Array.isArray(rows)||rows.length!==total||!rows.every(row=>Array.isArray(row)&&row.length===4&&row.every(x=>typeof x==="string")))throw Error("index");
        index=rows.map(row=>({row,search:norm(row.join(" "))}));
        return index;
      }finally{pending=null}
    })();
    return pending;
  }
  function matching(rows){
    const terms=norm(q.value).split(/\s+/).filter(Boolean);
    return rows.filter(item=>(!g.value||item.row[0]===g.value)&&terms.every(t=>item.search.includes(t)));
  }
  function draw(rows){
    const start=position*size,end=Math.min(start+size,rows.length),fragment=document.createDocumentFragment();
    for(const {row} of rows.slice(start,end)){
      const tr=document.createElement("tr");
      for(let i=0;i<4;i++){
        const td=document.createElement("td");
        if(i===3){const code=document.createElement("code");code.textContent=row[i];td.append(code)}
        else td.textContent=row[i];
        tr.append(td);
      }
      fragment.append(tr);
    }
    list.replaceChildren(fragment);
    count.textContent="匹配 "+rows.length+" / "+total+" 项"+(rows.length?" · 显示 "+(start+1)+"–"+end:"");
    empty.hidden=rows.length!==0;
    pagination.hidden=rows.length<=size;
    prev.disabled=position===0;more.disabled=end>=rows.length;
    page.textContent="第 "+(position+1)+" / "+Math.max(1,Math.ceil(rows.length/size))+" 页";
  }
  async function filter(target=0,jump=false){
    const current=++request;
    if(!index){count.textContent="正在载入完整科技索引…";prev.disabled=true;more.disabled=true}
    try{
      const rows=await load();if(current!==request)return;
      const matches=matching(rows);position=Math.max(0,Math.min(target,Math.ceil(matches.length/size)-1));draw(matches);if(jump)list.closest("table")?.scrollIntoView({block:"start"});
    }catch{
      if(current!==request)return;
      count.textContent="完整索引暂未载入，保留 "+list.children.length+" 项原显示。可重试搜索，或打开完整静态列表。";
      empty.hidden=true;prev.disabled=position===0;more.disabled=total<=size;
    }
  }
  q.addEventListener("focus",()=>{load().catch(()=>{});});
  q.addEventListener("compositionstart",()=>composing=true);
  q.addEventListener("compositionend",()=>{composing=false;filter()});
  q.addEventListener("input",()=>{if(!composing)filter()});
  g.addEventListener("change",()=>filter());
  $("clear-filter").addEventListener("click",()=>{q.value="";g.value="";filter();q.focus()});
  prev.addEventListener("click",()=>{filter(position-1,true)});
  more.addEventListener("click",()=>{filter(position+1,true)});
}else if(q&&g&&list){const rows=[...list.querySelectorAll("[data-group][data-search]")],groups=[...list.querySelectorAll("[data-list-group]")],pageSize=Number(list.dataset.pageSize)||rows.length;let limit=pageSize;
function filter(reset=true){if(reset)limit=pageSize;const terms=norm(q.value).split(/\s+/).filter(Boolean);let matched=0,shown=0;const searching=!!g.value||terms.length>0;
for(const row of rows){const hit=(!g.value||(row.dataset.group||row.cells?.[0]?.textContent)===g.value)&&terms.every(t=>norm(row.dataset.search||row.textContent).includes(t));if(hit)matched++;const show=hit&&shown<limit;if(show)shown++;row.hidden=!show}
for(const group of groups){const has=[...group.querySelectorAll("[data-group][data-search]")].some(row=>!row.hidden);group.hidden=!has;if(searching&&has&&!group.open){group.open=true;group.dataset.filterOpened="true"}if(!searching&&group.dataset.filterOpened==="true"){let target=null;try{target=$(decodeURIComponent(location.hash.slice(1)))}catch{}if(!target||!group.contains(target))group.open=false;delete group.dataset.filterOpened}}
const quick=$("command-quick-panel");if(quick)quick.hidden=searching;
count.textContent="匹配 "+matched+" / "+rows.length+(pageSize<rows.length?" 项 · 显示 "+shown:" 条");empty.hidden=matched!==0;if(more)more.hidden=shown>=matched}
q.addEventListener("input",()=>filter());g.addEventListener("change",()=>filter());$("clear-filter").addEventListener("click",()=>{q.value="";g.value="";filter();q.focus()});if(more)more.addEventListener("click",()=>{limit+=pageSize;filter(false)});filter();
}
async function copy(s){if(navigator.clipboard&&window.isSecureContext){try{await navigator.clipboard.writeText(s);return true}catch{}}const t=document.createElement("textarea");t.value=s;t.style.position="fixed";t.style.opacity="0";document.body.append(t);t.select();let ok=false;try{ok=document.execCommand("copy")}catch{}t.remove();return ok}
document.addEventListener("click",async e=>{const b=e.target.closest("[data-copy]");if(!b)return;const ok=await copy(b.dataset.copy);const old=b.textContent;b.textContent=ok?"已复制":"复制失败";const toast=$("toast");if(toast)toast.textContent=ok?"已复制 "+b.dataset.copy:"请手动选中指令复制";setTimeout(()=>b.textContent=old,1400)});
if($("server-status")&&document.body.dataset.demo==="true"){$("server-status").textContent="离线演示 · 未连接服务器";$("status-time").textContent="不读取实时状态";return}
if($("server-status")){let timer=null,busy=false;const names={online:"游戏在线",maintenance:"维护中",stopped:"已停服",unavailable:"暂不可用",stale:"状态未更新"};
let noticeData=null;
const safeNoticePaths=new Set(["/guide/changelog.html","/guide-zh.html","/guide/commands.html","/guide/play.html"]);
function drawNotice(actual){
  const panel=$("notice-panel");if(!panel)return;
  const now=Math.floor(Date.now()/1000),a=actual?.announcement,m=actual?.maintenance_notice;
  const showA=!!a&&Number.isInteger(a.published_at)&&Number.isInteger(a.expires_at)&&a.published_at<=now&&now<a.expires_at&&typeof a.title==="string"&&typeof a.message==="string"&&safeNoticePaths.has(a.url);
  const showM=!!m&&["countdown","restarting"].includes(m.phase)&&Number.isInteger(m.expires_at)&&m.expires_at>now&&Number.isInteger(m.deadline)&&typeof m.message==="string";
  $("announcement-card").hidden=!showA;$("maintenance-card").hidden=!showM;const ordinary=$("announcement-panel");if(ordinary){panel.hidden=!showM;if(ordinary.dataset.combined==="true"){ordinary.hidden=false;const latestAt=Date.parse(ordinary.dataset.latestDay+"T00:00:00+08:00")/1000;$("update-summary-title").textContent=showA&&a.published_at>=latestAt?a.title:ordinary.dataset.latestTitle}else{ordinary.hidden=!showA}}else{panel.hidden=!(showA||showM)};
  if(showA){$("announcement-title").textContent=a.title;$("announcement-message").textContent=a.message;$("announcement-link").href=a.url;}
  if(showM){const remaining=Math.max(0,m.deadline-now);$("maintenance-title").textContent=m.phase==="countdown"&&remaining>0?"即将维护":"维护进行中";$("maintenance-message").textContent=m.message;$("maintenance-time").textContent=m.phase==="countdown"&&remaining>0?"预计 "+remaining+" 秒后停服 · "+new Date(m.deadline*1000).toLocaleTimeString("zh-CN",{timeZone:"Asia/Shanghai",hour12:false})+"（北京时间）":"服务器恢复后将自动更新状态。";}
}
function render(state,actual){noticeData=actual;drawNotice(actual);$("server-status").textContent=names[state]||names.unavailable;$("status-dot").className="status-dot "+(state==="online"?"online":state==="maintenance"?"maintenance":state==="stopped"||state==="unavailable"?"unavailable":"");
$("server-count").textContent=actual&&Number.isInteger(actual.online)&&Number.isInteger(actual.max)?actual.online+"/"+actual.max:"";
$("server-version").textContent=actual&&actual.version?actual.version:"Java 26.4.1";
$("status-time").textContent=actual&&actual.checked_at?"更新 "+new Date(actual.checked_at*1000).toLocaleTimeString("zh-CN",{timeZone:"Asia/Shanghai",hour12:false,hour:"2-digit",minute:"2-digit"})+"（北京时间）":"暂未获取更新时间"}
async function refresh(){if(busy||document.hidden)return;busy=true;try{const r=await fetch("/guide/status.json?t="+Math.floor(Date.now()/60000),{cache:"no-store",signal:AbortSignal.timeout(8000)});if(!r.ok)throw Error("HTTP");const d=await r.json();const age=Date.now()/1000-d.checked_at;if(!Number.isFinite(age)||age>150||age<-60){render("stale",null)}else if(!Object.hasOwn(names,d.state)){render("unavailable",null)}else{render(d.state,d)}}catch{render("unavailable",null)}finally{busy=false}}
function watch(){clearInterval(timer);if(!document.hidden){refresh();timer=setInterval(refresh,30000)}}document.addEventListener("visibilitychange",watch);setInterval(()=>{if(!document.hidden&&noticeData?.maintenance_notice?.phase==="countdown")drawNotice(noticeData)},1000);watch()}
})();

(()=>{"use strict";
const $=id=>document.getElementById(id),by=(root,selector)=>[...root.querySelectorAll(selector)],days=["周一","周二","周三","周四","周五","周六","周日"],eras=["失联·火种","重建·工坊","工业·远征","反攻·黎明"],cats={weekly:"世界周常",festival:"节日活动",expedition:"区域远征",incident:"突发事件",defense:"据点防守",boss:"首领挑战"};
const nowWeek=()=>{const s=new Intl.DateTimeFormat("en-US",{weekday:"short",timeZone:"Asia/Shanghai"}).format(new Date());return ["Mon","Tue","Wed","Thu","Fri","Sat","Sun"].indexOf(s)+1};
let shownDay=0;
function refreshToday(){
 const day=nowWeek();if(day<1||day>7||day===shownDay)return;shownDay=day;
 const p=$("today-quests"),root=$("today-quest-cards"),selected=by(document,"[data-weekday]").filter(x=>Number(x.dataset.weekday)===day);
 const families=new Map();for(const q of selected){const key=q.dataset.family||q.id;if(!families.has(key))families.set(key,[]);families.get(key).push(q)}
 if(p)p.textContent=days[day-1]+" · "+families.size+" 组委托，每组任选一路";
 if(root){root.replaceChildren();for(const variants of families.values()){const card=document.createElement("article");card.className="today-quest-card";const title=document.createElement("h3");title.textContent=variants[0].querySelector("summary strong")?.textContent?.split("·").at(-1)||"今日委托";card.append(title);
 for(const q of variants){const detail=document.createElement("details");const label=document.createElement("summary");label.textContent=q.id.includes("_alt_")?"备选路线："+(q.querySelector("summary strong")?.textContent?.split("·").at(-1)||""):"原路线";detail.append(label);
 for(const sel of [".quest-pre",".quest-requires",".quest-steps",".cmdline"]){const el=q.querySelector(sel);if(el)detail.append(el.cloneNode(true))}card.append(detail)}
 const reward=variants[0].querySelector(".quest-rewards");if(reward)card.append(reward.cloneNode(true));root.append(card)}}
 const overview=$("today-overview-label");if(overview){overview.textContent=days[day-1]+" · 北京时间";for(const e of by(document,"[data-overview-day]"))e.hidden=Number(e.dataset.overviewDay)!==day}
}
if($("today-quests")||$("today-overview-label")){refreshToday();document.addEventListener("visibilitychange",()=>{if(!document.hidden)refreshToday()});setInterval(()=>{if(!document.hidden)refreshToday()},60000)}
const w=$("world-era"),f=$("event-fresh"),rg=$("world-regions");
if(!w&&!f&&!rg)return;
const date=t=>new Date(t*1000).toLocaleString("zh-CN",{timeZone:"Asia/Shanghai",hour12:false,month:"numeric",day:"numeric",hour:"2-digit",minute:"2-digit"});
let busy=false,timer=null,first=true;
/* P1-B-rev2 只读区域复兴网页渲染片段（待审核通过后并入 guide/assets/app.js）
 * 严格对齐 RegionPublicExporter.java 与 WEB-GUIDE-INTEGRATION-CONTRACT.md：
 * - 使用 restored_features / restored_features_active / verified / verification_state / transition / regions_fresh
 * - 未发现区域（state === "undiscovered"）不显示坐标、不显示剧情、不显示目标列表。
 */
const regionStateLabel={undiscovered:"未发现",investigating:"调查中",repairing:"抢修中",restored:"已登记恢复"};
const regionVerifyLabel={unverified_startup:"启动核实中",waiting_unloaded:"待加载核实",fault_mismatch:"核实异常",stale:"状态过期"};
const regionTransitionLabel={requested:"待切换",applying:"切换中",invalid:"状态异常"};
const regionFeatLabel={safe_zone:"平时安全区（非血月）",daily_supply:"每日公共补给",airdrop_pad:"定向空投坪"};
function smallText(text,cls="small",el="p"){const node=document.createElement(el);node.className=cls;node.textContent=text;return node}
function regionInfo(r,d){
 const goals=Array.isArray(r.stage_goals)?r.stage_goals:[],next=goals.find(g=>Number(g.count)<Number(g.target)||(g.kind==="sfplace"&&typeof g.ready_count==="number"&&g.ready_count<g.target));
 const all=goals.length>0&&!next,check=(r.verified===false)||d.regions_fresh===false,restored=r.state==="restored";
 let badge=r.waiting_next_era?"调查已完成":restored&&!check?"已恢复":(regionStateLabel[r.state]||"状态未知");
 if(r.transition&&r.transition!=="none"&&regionTransitionLabel[r.transition])badge+=" · "+regionTransitionLabel[r.transition];else if(r.verified===false&&regionVerifyLabel[r.verification_state])badge+=" · "+regionVerifyLabel[r.verification_state];else if(d.regions_fresh===false)badge+=" · 状态待核实";else if(r.paused)badge+=" · 暂缓";
 let focus="",reason="";
 if(!restored){if(r.waiting_next_era)focus="等待第 "+r.waiting_next_era+" 时代开放抢修。";else if(next)focus="下一目标："+next.title+" · "+next.count+" / "+next.target+(next.kind==="sfplace"&&typeof next.ready_count==="number"?"（在位就绪 "+next.ready_count+"/"+next.target+"）":"");else if(all)focus="本阶段目标已齐（"+goals.length+"/"+goals.length+"），尚未确认区域恢复。";else focus="请在游戏内 /wq regions 查看下一步。"}
 if(check){const why=r.verification_state==="waiting_unloaded"?"到场后自动加载并核实设施，不是任务进度丢失。":r.verification_state==="fault_mismatch"?"设施核实结果不匹配，请以游戏内状态为准。":r.verification_state==="unverified_startup"?"启动后尚未完成现场核实。":"当前公开状态尚待复核。";reason=why+(all&&!restored?"目标计数已保存，不代表区域已经恢复。":"")}else if(r.paused)reason="当前阶段暂缓，实际可执行情况以游戏内为准。";if(r.business_paused)reason="当前区域操作已暂缓。"+(reason?" "+reason:"");
 const feats=Array.isArray(r.restored_features)?r.restored_features:[];
 const features=restored?(r.restored_features_active===false||check?"恢复功能暂不可用或待核实。":feats.length?"已开放功能："+feats.map(f=>regionFeatLabel[f]||f).join(" · "):"恢复功能以游戏内状态为准。"):"";
 return {badge,focus,reason,features,goals};
}
function regionsDraw(d){
 const root=$("world-regions"),note=$("regions-fresh");if(!root||!note)return;root.replaceChildren();
 if(d.regions_state==="disabled"){note.textContent="区域复兴模块当前未启用。";return}
 if(d.regions_state!=="ok"||!Array.isArray(d.regions)){note.textContent="区域复兴进度暂不可用，请以游戏内 /menu 或 /wq regions 为准。";return}
 const sum=d.regions_summary||{},summary=root.dataset.summary==="true",known=d.regions.filter(r=>r.state!=="undiscovered"),unknown=d.regions.length-known.length;
 note.textContent="已发现 "+(sum.discovered??known.length)+" / "+(sum.total??d.regions.length)+" · 账本登记恢复 "+(sum.restored??0)+(d.regions_fresh===false?" · 状态待核实":"");
 let visible=summary?known.filter(r=>r.state!=="restored").slice(0,2):known;
 if(summary&&!visible.length)visible=known.slice(0,2);
 if(!visible.length)root.append(smallText("暂无已发现的公共区域。"));
 for(const r of visible){
  const info=regionInfo(r,d),card=document.createElement("article");card.className=summary?"overview-region-row":"quest world-region";
  const head=document.createElement("div");head.className="status-top";const title=document.createElement("strong");title.textContent=r.title||"公共区域";head.append(title,smallText(info.badge,"category","span"));card.append(head);
  if(info.focus)card.append(smallText(info.focus,"region-next"));if(info.reason)card.append(smallText(info.reason,"region-reason"));
  if(!summary&&Array.isArray(r.coords)&&r.coords.length===3)card.append(smallText("公开坐标：("+r.coords.join(", ")+")"));
  if(info.features)card.append(smallText(info.features,"region-next"));
  if(!summary&&(r.summary||info.goals.length)){const fold=document.createElement("details");fold.className="focus-fold";const label=document.createElement("summary");label.textContent="查看区域说明与完整目标";fold.append(label);if(r.summary)fold.append(smallText(r.summary,"small"));
   if(info.goals.length){const ul=document.createElement("ul");ul.className="goal-list";for(const goal of info.goals){const li=document.createElement("li");const suffix=goal.kind==="sfplace"&&typeof goal.ready_count==="number"?"（在位就绪 "+goal.ready_count+"/"+goal.target+"）":"";li.textContent=goal.title+"："+goal.count+" / "+goal.target+suffix;if(Array.isArray(goal.coords)&&goal.coords.length)li.append(smallText("地点："+goal.coords.map(p=>"("+p.join(", ")+")").join("；")));ul.append(li)}fold.append(ul)}card.append(fold)}
  root.append(card)
 }
 if(!summary&&unknown>0)root.append(smallText("另有 "+unknown+" 处尚未探明区域；名称与坐标未公开。"));
}

function contextUnknown(){for(const el of by(document,"[data-ctx-card]"))el.hidden=true;const p=$("ctx-unavailable");if(p){p.hidden=false;p.textContent="当前进度暂不可用，请使用游戏内 /menu；也可浏览完整指南。"}for(const el of by(document,"[data-reward-state]"))el.textContent="等待同步";}
function openChapterPath(el){for(let x=el;x;x=x.parentElement)if(x.tagName==="DETAILS")x.open=true}
function contextDraw(d){const active=d.chapters.find(c=>c.state==="open"||c.state==="paused"),root=$("ctx-unavailable");if(root){root.hidden=!!active;root.textContent=d.finished?"全服主线已完成。":d.transition!=="NONE"?"等待时代推进，请按游戏内提示行动。":"当前没有开放章节。"}for(const el of by(document,"[data-ctx-card]")){el.hidden=!active||Number(el.dataset.ctxCard)!==active.id;if(el.hidden)continue;el.querySelector("[data-ctx-state]").textContent=active.state==="paused"||d.paused?"暂时暂停 · 请查看游戏内状态":"当前进行中 · 全服共享进度";const next=el.querySelector("[data-ctx-next]");if(next){let goals=by(el,"[data-ctx-goal]");let g=goals.find(g=>Number.isInteger(active.goals[g.dataset.ctxGoal])&&active.goals[g.dataset.ctxGoal]<Number(g.dataset.ctxTarget));next.textContent=d.paused||active.state==="paused"?"当前任务暂停":g?"下一个未完成目标："+g.textContent+" · "+active.goals[g.dataset.ctxGoal]+" / "+g.dataset.ctxTarget+(Array.isArray(active.goalPlaces?.[g.dataset.ctxGoal])?" · "+active.goalPlaces[g.dataset.ctxGoal].map(p=>p.label+" ("+[p.x,p.y,p.z].join(", ")+")").join("；"):""):"共同目标已完成，请查看游戏内下一步。"}const mismatch=active.rewardPolicyMatches===false;el.querySelector("[data-ctx-policy-warning]").hidden=!mismatch;el.querySelector("[data-ctx-reward-links]").hidden=mismatch;}
for(const el of by(document,"[data-reward-chapter]")){const c=d.chapters.find(x=>x.id===Number(el.dataset.rewardChapter));if(!c)continue;const state={done:"已完成",open:"本章适用",locked:"尚未开放 · 预览",paused:"暂时暂停"}[c.state]||"状态未知";el.querySelector("[data-reward-state]").textContent=state;const preview=el.querySelector("[data-reward-preview]");if(preview)preview.hidden=c.state!=="locked";const mismatch=c.rewardPolicyMatches===false;el.querySelector("[data-policy-warning]").hidden=!mismatch;el.querySelector("[data-policy-summary]").hidden=mismatch;if(first&&(c.state==="open"||c.state==="paused")&&!location.hash)openChapterPath(el)}
}
function worldUnknown(){contextUnknown();for(const el of by(document,"[data-goal-places]")){el.hidden=true;el.textContent="";}if(!w)return;for(const x of by(document,"[data-optional-bounty]"))x.textContent="";for(const r of by(document,"[data-chapter-ranks]"))r.replaceChildren();for(const r of by(document,"[data-rank-status]"))r.textContent="等待同步";$("era-rank-list")?.replaceChildren();w.textContent="世界进度暂不可用";$("world-fresh").textContent="未获取到有效账本，游戏内 /wq world 可查看。";$("world-total").textContent="";for(const c of by(document,".world-chapter")){c.querySelector("[data-chapter-state]").textContent="等待更新";for(const e of by(c,"[data-goal]")){e.textContent="— / "+e.dataset.target;e.nextElementSibling.hidden=true}}for(const h of by(document,"[data-honor]"))h.querySelector("span").textContent="等待同步"}
function showRanks(root,rows,total,settled,era=false){
 if(!root)return;root.replaceChildren();root.style.listStyle="none";
 if(!Array.isArray(rows)){root.textContent="尚未同步";return}
 if(!rows.length){root.textContent="暂无有效贡献";return}
 for(const r of rows){const li=document.createElement("li");li.textContent=(r.rank>0?r.rank+". ":"暂未达标 · ")+r.name+" · "+r.score+" 分"+(era?" · 贡献 "+r.active+" 章":"");root.append(li)}
 if(total>rows.length){const li=document.createElement("li");li.textContent="其余贡献者请在游戏内查看完整榜单";root.append(li)}
}
function worldDraw(d){if(!w)return;if(!Array.isArray(d.chapters)||!Number.isInteger(d.era)||d.era<1||d.era>4)throw Error("invalid");
w.textContent=d.finished?"黎明计划完成":"时代 "+d.era+" · "+eras[d.era-1];
$("world-fresh").textContent="已保存的共享进度 · "+date(d.checked_at)+"（北京时间）"+(d.paused?" · 已暂停":d.transition==="REQUESTED"?" · 等待安全黎明推进":d.transition==="APPLYING"?" · 时代切换中":"");
contextDraw(d);const mapped=new Map(d.chapters.map(c=>[String(c.id),c]));let completed=0,goals=0,total=0;
for(const c of by(document,".world-chapter")){const v=mapped.get(c.dataset.chapter);if(!v)throw Error("missing chapter");let done=0,n=0;for(const e of by(c,"[data-goal]")){const value=v.goals[e.dataset.goal];const max=Number(e.dataset.target);if(!Number.isInteger(value)||value<0||value>max)throw Error("invalid count");n++;total++;if(value===max){done++;goals++}e.textContent=value+" / "+max;e.nextElementSibling.value=value;e.nextElementSibling.hidden=false}
for(const el of by(c,"[data-goal-places]")){const rows=v.state==="open"?v.goalPlaces?.[el.dataset.goalPlaces]:null;el.textContent=Array.isArray(rows)?rows.map(p=>p.label+" · "+p.world+" ("+[p.x,p.y,p.z].join(", ")+")").join("；"):"";el.hidden=!el.textContent;}
const list=c.querySelector("[data-chapter-ranks]"),status=c.querySelector("[data-rank-status]");
const p4line=c.querySelector("[data-p4-thresholds]");if(p4line&&Array.isArray(v.p4Thresholds)){p4line.textContent="10/20/30档门槛："+v.p4Thresholds.join(" / ")+" 分"+(v.state==="done"?"（已冻结）":"（结算前预估）");}
if(list){showRanks(list,v.contributionRanks,v.contributorCount,v.state==="done");if(status)status.textContent=v.state==="done"?"已结算":v.state==="locked"?"尚未开放":"实时预估，结算前可能变化"}
for(const e of by(c,"[data-optional-bounty]")){let b=v.optionalBounty;e.textContent=b&&b.goal===e.dataset.optionalBounty?"额外悬赏（"+(b.team?"全队固定池，按有效击杀权重分配":"每个有效单位")+"）："+b.label+"。可选目标完成或章末结算。":""}
const label={done:"已完成",open:"进行中",locked:"尚未开放",paused:"暂时暂停"}[v.state];if(!label)throw Error("invalid chapter state");c.querySelector("[data-chapter-state]").textContent=label+" · "+done+"/"+n;if(v.state==="done")completed++;if(first&&(v.state==="open"||v.state==="paused")&&!location.hash)openChapterPath(c);const warning=c.querySelector("[data-policy-warning]");if(warning){warning.hidden=v.rewardPolicyMatches!==false;c.querySelector("[data-policy-summary]").hidden=v.rewardPolicyMatches===false}}
const eraRoot=$("era-rank-list");if(eraRoot){eraRoot.replaceChildren();for(const row of d.eraRanks||[]){const section=document.createElement("details"),summary=document.createElement("summary"),list=document.createElement("ol");summary.textContent="时代 "+row.era+" · "+(row.settled?"已结算":"累计预估");section.append(summary,list);showRanks(list,row.ranks,row.contributorCount,row.settled,true);eraRoot.append(section)}}
const active=d.chapters.find(c=>c.state==="open"||c.state==="paused");
const activeTitle=active?by(document,".world-chapter").find(c=>Number(c.dataset.chapter)===Number(active.id))?.querySelector("summary strong")?.textContent:null;
$("world-total").textContent=(total>0?"篇章 "+completed+" / "+mapped.size+" · 目标 "+goals+" / "+total:
"已完成篇章 "+d.chapters.filter(c=>c.state==="done").length+" / "+mapped.size)+(active?" · 当前 "+(activeTitle||("第"+active.id+"章")):"");
for(const h of by(document,"[data-honor]")){const v=(d.history||[]).find(x=>Number(h.dataset.honor)===x.era);h.querySelector("span").textContent=v?(Number.isFinite(v.at)?"完成于 "+date(v.at):"已完成"):"尚未取得"}
first=false}
function eventUnknown(){if(!f)return;const home=$("home-activity");if(home){home.hidden=false;f.hidden=false;f.textContent="活动状态暂未同步，请在游戏内 /menu events 查看。";$("home-event-link").textContent="查看事件与活动 →"}else{f.textContent="活动状态暂不可用，请以游戏内 /wq activities 为准。"}$("active-events").replaceChildren();if($("completed-events"))$("completed-events").replaceChildren(smallText("活动状态暂未同步。"))}
function eventDraw(d){if(!f)return;const root=$("active-events");root.replaceChildren();f.hidden=false;f.textContent="已保存的活动进度 · "+date(d.checked_at)+"（北京时间）";if(!Array.isArray(d.events))throw Error("invalid events");
const home=$("home-activity");if(home&&root.dataset.summary==="true"){
home.hidden=false;f.hidden=true;const visible=d.events.filter(a=>a.state==="open");$("home-event-link").textContent=visible.length?"查看活动目标与奖励 →":"查看事件与活动 →";
if(!visible.length){const p=document.createElement("p");p.className="small event-empty";p.textContent="当前没有进行中的共享活动。";root.append(p);return}
for(const a of visible.slice(0,3)){const row=document.createElement("article");row.className="home-event-row";const lead=document.createElement("div");lead.className="home-event-main";const h=document.createElement("h3");h.textContent=a.title;const meta=document.createElement("span");meta.className="small home-event-meta";const mins=Math.max(0,Math.ceil((a.end-Date.now()/1000)/60));meta.textContent=(cats[a.category]||"活动")+" · "+(mins>0?(mins>=1440?Math.floor(mins/1440)+"天 "+Math.floor(mins%1440/60)+"小时":mins>=60?Math.floor(mins/60)+"小时 "+mins%60+"分钟":mins+"分钟")+"后结束":"等待结算");lead.append(h,meta);const next=document.createElement("p");next.className="home-event-goal";const g=Array.isArray(a.goals)?a.goals.find(v=>v.count<v.target):null;next.textContent=g?"下一目标："+g.label+" · "+g.count+"/"+g.target:"在游戏内 /menu events 查看当前目标";row.append(lead,next);root.append(row)}
const hint=document.createElement("p");hint.className="small event-hint";hint.textContent=(visible.length>3?"另有 "+(visible.length-3)+" 项进行中活动；":"")+"游戏内 /menu events 查看目标地点、提交物资和参与条件。";root.append(hint);return
}
const completed=$("completed-events");if(completed)completed.replaceChildren();
const active=d.events.filter(a=>a.state!=="done"),ended=d.events.filter(a=>a.state==="done");
if(!active.length)root.append(smallText("当前没有进行中的共享活动。"));
if(completed&&!ended.length)completed.append(smallText("暂无公开已完成活动。"));
function eventGoalList(a){const ul=document.createElement("ul");ul.className="event-targets";for(const g of Array.isArray(a.goals)?a.goals:[]){const li=document.createElement("li");li.textContent=g.label+" · "+g.count+" / "+g.target;ul.append(li)}return ul}
function eventPrizePreview(raw){const items=[...String(raw||"").matchAll(/(?:^|[、；：])\s*([^、；：]+? ×\d+)/gu)].map(m=>m[1].trim()).filter(Boolean);return items.slice(0,3).join("、")}
function showEventCard(a,finished){
 const card=document.createElement("article");card.className="active-event event-detail-card";const h=document.createElement("h3");h.textContent=a.title;card.append(h);
 const kind=(cats[a.category]||"活动")+" · "+({done:"公开目标已完成",open:"进行中",paused:"暂时暂停"}[a.state]||"状态待核实");card.append(smallText(kind,"category","span"));
 card.append(smallText("活动截止："+(Number.isFinite(a.end)?date(a.end):"以游戏内为准")+(a.claim_deadline?" · 领取查询截止："+date(a.claim_deadline):"")));
 if(finished){const closed=Number.isFinite(a.claim_deadline)&&a.claim_deadline<=Date.now()/1000;card.append(smallText(closed?"公示的领取查询期限已到；实际结算以游戏内回执为准。":"游戏内 /menu events 查询本人结算与领取资格，公开完成不代表本人有奖。","event-instruction"))}
 else{card.append(smallText(a.state==="open"?"参加与前置条件：游戏内 /menu events 查看。":"活动暂缓或待核实；实际参加情况以游戏内 /menu events 为准。","event-instruction"));const next=Array.isArray(a.goals)?a.goals.find(g=>Number(g.count)<Number(g.target)):null;if(next)card.append(smallText("现在做： "+next.label+" · "+next.count+"/"+next.target,"region-next"));const goals=eventGoalList(a);if(goals.children.length)card.append(goals);const example=eventPrizePreview(a.reward);if(example)card.append(smallText("部分奖品示例："+example+"（非个人领取承诺）","event-prize-preview"))}
 const details=document.createElement("details");details.className="focus-fold";const label=document.createElement("summary");label.textContent=finished?"查看活动目标、完整奖励与条件":"查看完整奖励与领取条件";details.append(label);
 if(finished){const goals=eventGoalList(a);if(goals.children.length)details.append(goals)}
 details.append(smallText(a.reward||"以游戏内实际奖励为准。","event-reward-full"));card.append(details);return card
}
for(const a of active)root.append(showEventCard(a,false));
for(const a of ended)(completed||root).append(showEventCard(a,true));
}
async function refresh(){if(busy||document.hidden)return;busy=true;try{const r=await fetch("/guide/world.json?t="+Math.floor(Date.now()/60000),{cache:"no-store",signal:AbortSignal.timeout(8000)});if(!r.ok)throw Error("HTTP");const d=await r.json();const age=Date.now()/1000-d.checked_at;if(d.state!=="ok"||!Number.isFinite(age)||age>150||age<-60)throw Error("stale");worldDraw(d);eventDraw(d);regionsDraw(d)}catch{worldUnknown();eventUnknown();regionsDraw({regions_state:"unavailable"})}finally{busy=false}}
if(document.body.dataset.demo==="true"){worldUnknown();eventUnknown();regionsDraw({regions_state:"unavailable"});for(const id of ["world-fresh","regions-fresh","event-fresh"])if($(id))$(id).textContent="离线规则演示 · 未读取实际状态";return}
function watch(){clearInterval(timer);if(!document.hidden){refresh();timer=setInterval(refresh,60000)}}document.addEventListener("visibilitychange",watch);watch()
})();


(()=>{"use strict";const root=document.getElementById("feedback-list");if(!root)return;
const $=id=>document.getElementById(id),states={pending:"待处理",working:"处理中",resolved:"已解决",declined:"暂不处理"};
if(document.body.dataset.demo==="true"){$("feedback-pending").textContent="离线演示 · 未读取真实反馈";$("feedback-published").textContent="";$("feedback-fresh").textContent="不连接服务器";$("feedback-refresh").disabled=true;return}
let busy=false;async function refresh(){if(busy)return;busy=true;$("feedback-refresh").disabled=true;
try{const r=await fetch("/guide/feedback.json",{cache:"no-store",signal:AbortSignal.timeout(8000)});if(!r.ok)throw Error("HTTP");const d=await r.json();if(!Number.isInteger(d.pending_count)||d.pending_count<0||!Number.isInteger(d.published_count)||d.published_count<0||!Array.isArray(d.entries)||d.entries.length>100)throw Error("shape");$("feedback-pending").textContent="待处理 "+d.pending_count+" 条";$("feedback-published").textContent="已公示 "+d.published_count+" 条";$("feedback-fresh").textContent=Number.isInteger(d.checked_at)?"更新于 "+new Date(d.checked_at*1000).toLocaleString("zh-CN",{timeZone:"Asia/Shanghai",hour12:false}):"";root.replaceChildren();
for(const x of d.entries){if(typeof x.id!=="string"||typeof x.summary!=="string"||!Object.hasOwn(states,x.status)||!Number.isInteger(x.created_at))continue;const row=document.createElement("article");row.className="feedback-row";const meta=document.createElement("div");meta.className="feedback-meta";const id=document.createElement("code");id.textContent=x.id;const status=document.createElement("span");status.className="category";status.textContent=states[x.status];const date=document.createElement("time");date.className="small";date.textContent=new Date(x.created_at*1000).toLocaleString("zh-CN",{timeZone:"Asia/Shanghai",hour12:false,month:"numeric",day:"numeric",hour:"2-digit",minute:"2-digit"});meta.append(id,status,date);const body=document.createElement("p");body.textContent=x.summary;row.append(meta,body);root.append(row);} $("feedback-empty").hidden=root.children.length!==0;
}catch{$("feedback-pending").textContent="暂无法获取反馈";$("feedback-published").textContent="";$("feedback-fresh").textContent="请稍后刷新。";root.replaceChildren();$("feedback-empty").hidden=true}finally{busy=false;$("feedback-refresh").disabled=false}}
$("feedback-refresh").addEventListener("click",refresh);refresh();})();
