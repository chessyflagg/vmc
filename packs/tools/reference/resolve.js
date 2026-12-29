const fs=require('fs'),path=require('path'),crypto=require('crypto');
const root=__dirname, cat=require('./upstream-catalog.json'), base=require('./base-index.json');
const API='https://api.modrinth.com/v2',mc='26.4.1';
const hdr={'User-Agent':'WastelandPack/1.0 (private server pack compatibility)'};
const wait=ms=>new Promise(r=>setTimeout(r,ms));
async function req(url,json=true){let e;for(let i=0;i<3;i++){try{let r=await fetch(url,{headers:hdr,signal:AbortSignal.timeout(25000)});if(!r.ok)throw Error('HTTP '+r.status);return json?await r.json():Buffer.from(await r.arrayBuffer())}catch(x){e=x;await wait(350*(i+1))}}throw Error(url+' '+e.message)}
const ids={};
for(let f of base.files){let m=new URL(f.downloads[0]).pathname.match(/\/data\/([^/]+)\/versions\/([^/]+)\//);ids[m[1]]={slug:f.path,version:m[2],entry:f,base:true,required:[]}}
const defs={
 light:['immediatelyfast','modmenu','appleskin','mouse-tweaks'],
 standard:['xaeros-minimap','xaeros-world-map','jade','neat','armor-hud','shulkerboxtooltip','held-item-info','controlling','chat-heads','subtly-glowing-ores'],
 immersive:['iris','complementary-reimagined','continuity','not-enough-animations','presence-footsteps','sound-physics-remastered','3dskinlayers']
};
const explicit={'neat':'PUU9fRiM','modmenu':'YGfRZrvk','iris':'nBF8yX1c','subtly-glowing-ores':'H0Go4xwb','continuity':'Jt2sCWTQ','sound-physics-remastered':'7Btn3DqG'};
const chosen=new Map(),checks=[];
function pick(vs,slug){if(explicit[slug]){let v=vs.find(v=>v.id===explicit[slug]);if(!v)throw Error('missing reviewed version '+slug);return v}let ok=vs.filter(v=>v.game_versions.includes(mc));let v=ok.find(v=>v.version_type==='release')||ok.find(v=>v.version_type==='beta');if(!v)throw Error('no exact supported release/beta '+slug);return v}
async function loadProject(id){let d=Object.values(cat).find(o=>o.project?.id===id||o.project?.slug===id);if(d&&d.versions.length)return d;let p=await req(API+'/project/'+id);let vs=await req(API+'/project/'+id+'/version?game_versions='+encodeURIComponent(JSON.stringify([mc,'26.4'])));if(p.project_type==='mod')vs=vs.filter(v=>v.loaders.includes('fabric'));d={project:p,versions:vs};cat[p.slug]=d;return d}
async function add(slug,forced,level,reason){let d=await loadProject(slug),p=d.project,v=forced?d.versions.find(o=>o.id===forced):pick(d.versions,p.slug);if(!v&&forced)v=await req(API+'/version/'+forced);
if(!v)throw Error('No version '+slug);
if(p.project_type==='mod'&&!v.loaders.includes('fabric'))throw Error('not Fabric '+slug);
if(!v.game_versions.includes(mc)&&p.slug!=='neat')throw Error('no exact '+slug);
if(ids[p.id]){if(forced&&ids[p.id].version!==forced)throw Error('pinned dependency clash '+p.slug);return p.id}
if(chosen.has(p.id)){let x=chosen.get(p.id);if(x.v.id!==v.id&&forced)throw Error('dep version clash '+slug);x.level=Math.min(x.level,level);return p.id}
let f=v.files.find(f=>f.primary)||v.files[0];if(!f||!f.hashes.sha512||!f.hashes.sha1)throw Error('missing file hash '+slug);
let folder=p.project_type==='resourcepack'?'resourcepacks':p.project_type==='shader'?'shaderpacks':'mods';
let entry={path:folder+'/'+f.filename,hashes:f.hashes,env:{client:'required',server:'unsupported'},downloads:[f.url],fileSize:f.size};
let x={slug:p.slug,title:p.title,projectId:p.id,versionId:v.id,version:v.version_number,type:v.version_type,exact:v.game_versions.includes(mc),gameVersions:v.game_versions,entry,v,level,reason,required:[]};chosen.set(p.id,x);
for(let dep of v.dependencies){if(dep.dependency_type!=='required')continue;if(!dep.project_id&&!dep.version_id)throw Error('unresolved dependency '+p.slug);let id=dep.project_id;if(!id)id=(await req(API+'/version/'+dep.version_id)).project_id;if(ids[id]){if(dep.version_id&&ids[id].version!==dep.version_id)throw Error('base pinned clash '+p.slug);x.required.push(id);continue}let key=await add(id,dep.version_id,level,'dependency of '+p.slug);x.required.push(key)}
return p.id}
(async()=>{for(let [i,name] of Object.keys(defs).entries()){for(let s of defs[name]){try{await add(s,null,i,'approved '+name);console.log('SELECT',s)}catch(e){checks.push({slug:s,error:e.message});console.log('BLOCK',s,e.message)}}}
for(let x of chosen.values())for(let d of x.v.dependencies){if(d.dependency_type==='incompatible'&&(chosen.has(d.project_id)||ids[d.project_id]))checks.push({slug:x.slug,error:'incompatible with '+d.project_id})}
let rows=[...chosen.values()].map(({v,...x})=>({...x,dependencies:v.dependencies}));let lock={minecraft:mc,loader:base.dependencies['fabric-loader'],baseline:base.files,tiers:defs,modules:rows,errors:checks,notes:['Neat published 26.4 only; verify fabric.mod.json and runtime before release','Mod Menu RC and Sound Physics beta explicitly flagged','Subtly Glowing Ores exact variant requires Continuity; shared in standard and immersive']};fs.writeFileSync(path.join(root,'pack-lock-draft.json'),JSON.stringify(lock,null,2));fs.writeFileSync(path.join(root,'upstream-catalog.json'),JSON.stringify(cat,null,2));console.log('LOCK',rows.map(x=>[x.slug,x.version,x.type,x.exact,x.level,x.required.length]),checks)
})().catch(e=>{console.error(e);process.exit(1)})
