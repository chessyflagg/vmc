from pathlib import Path
from PIL import Image,ImageDraw,ImageFont
import json,zipfile,hashlib,math
import argparse
parser=argparse.ArgumentParser(description="Build optional VMC collectible inventory models from a local licensed 26.4.1 client JAR.")
parser.add_argument("--client-jar",required=True,type=Path)
parser.add_argument("--out",required=True,type=Path)
parser.add_argument("--preview",action="store_true")
args=parser.parse_args()
ROOT=args.out.resolve()
ROOT.mkdir(parents=True,exist_ok=True)
assert not any(ROOT.iterdir()),"use a new empty output directory"
with zipfile.ZipFile(args.client_jar) as source:
 vanilla={base:json.loads(source.read(f"assets/minecraft/items/{base}.json")) for base in ("clock","iron_nugget","compass","amethyst_shard","lantern")}
 version=json.loads(source.read("version.json"))
PACK=ROOT/'pack'
assert version['id']=='26.4.1'
ver=version['pack_version']
assert (ver['resource_major'],ver['resource_minor'])==(104,0)
def sprite():
 im=Image.new('RGBA',(32,32),(0,0,0,0));return im,ImageDraw.Draw(im)
# 2027 dawn clock: restrained brass, dark enamel and the first light over a broken horizon.
def clock():
 im,d=sprite()
 d.rectangle((12,1,20,6),fill='#332b25');d.rectangle((13,2,19,4),fill='#a27a41');d.line((14,2,18,2),fill='#e3b86d')
 d.polygon([(11,4),(21,4),(27,9),(29,15),(28,23),(22,29),(12,30),(5,26),(2,19),(3,12),(7,7)],fill='#292725')
 d.ellipse((3,4,28,29),fill='#684c30')
 d.ellipse((4,5,27,28),fill='#b58a48')
 d.arc((4,5,27,28),180,320,fill='#edd28f',width=2)
 d.arc((4,5,27,28),0,160,fill='#82613b',width=2)
 d.ellipse((7,8,24,25),fill='#332c28')
 d.ellipse((8,9,23,24),fill='#242e38')
 d.pieslice((9,11,22,25),180,360,fill='#55433b')
 # small horizon and pale sun
 d.rectangle((10,18,21,21),fill='#b27848')
 d.pieslice((12,12,19,19),180,360,fill='#f3cc78')
 d.polygon([(9,21),(13,17),(16,20),(19,18),(23,21),(23,23),(10,23)],fill='#394447')
 d.line((10,21,22,21),fill='#b99762')
 # time hand and center, subtle radial ticks
 d.line((16,17,16,10),fill='#f3d494',width=1);d.line((16,17,20,15),fill='#f3d494',width=1)
 d.rectangle((15,16,16,17),fill='#d7b474')
 for x,y in [(16,7),(25,16),(16,26),(6,16)]:d.point((x,y),fill='#efd5ad')
 d.point((5,22),fill='#dfa55a');d.point((24,9),fill='#dfa55a');d.point((23,26),fill='#8b6542')
 d.rectangle((13,28,19,29),fill='#4b382a')
 return im
# Foundry insignia: stamped steel gear and amber enamel, centered anvil symbol.
def badge():
 im,d=sprite()
 teeth=[(12,1),(19,1),(20,5),(24,4),(28,8),(26,11),(30,13),(30,19),(26,20),(27,24),(23,28),(20,26),(18,30),(12,30),(10,26),(6,27),(3,23),(5,20),(1,18),(1,12),(5,10),(4,6),(8,3),(11,5)]
 d.polygon(teeth,fill='#292e31')
 d.polygon([(13,3),(18,3),(19,7),(24,6),(26,9),(24,12),(28,14),(28,17),(24,19),(25,23),(22,25),(19,24),(17,28),(13,28),(11,24),(7,25),(5,22),(7,18),(3,17),(3,13),(7,11),(6,7),(9,5),(12,7)],fill='#727d7d')
 d.polygon([(13,3),(18,3),(19,7),(24,6),(25,9),(22,10),(18,8),(13,7),(9,8),(7,11),(4,12),(6,7),(9,5),(12,7)],fill='#aab6b2')
 d.ellipse((6,6,25,25),fill='#4b3c30')
 d.ellipse((7,7,24,24),fill='#b7894e')
 d.ellipse((9,9,22,22),fill='#293339')
 # stamped anvil silhouette with warm handworked highlight
 d.polygon([(9,11),(23,11),(23,12),(20,14),(18,15),(17,18),(19,20),(20,20),(20,21),(11,21),(11,20),(13,18),(13,16),(11,14),(9,13)],fill='#d7b06a')
 d.line((10,11,22,11),fill='#f1d69b')
 d.line((12,21,19,21),fill='#805a35')
 for pos in [(8,8),(24,8),(8,23),(23,23)]:d.point(pos,fill='#e5bc78')
 d.point((4,15),fill='#d9ded3');d.point((27,15),fill='#4a5457')
 return im

def radio():
 im,d=sprite()
 d.polygon([(7,8),(25,8),(28,11),(28,28),(4,28),(4,11)],fill='#252a25')
 d.line((24,9,26,2),fill='#b7b6a3',width=2);d.rectangle((25,1,27,3),fill='#5a5c53')
 d.rounded_rectangle((5,9,26,27),radius=2,fill='#666b46');d.rectangle((6,10,25,12),fill='#a4a67b')
 d.rectangle((7,14,19,21),fill='#292e27');d.rectangle((8,15,18,18),fill='#546456')
 d.line((9,17,11,16,13,18,15,15,17,17),fill='#a3ca80',width=1)
 d.ellipse((20,14,25,19),fill='#302a25');d.ellipse((21,15,24,18),fill='#d4a76a')
 d.rectangle((8,23,24,26),fill='#3a4034')
 for x in range(9,24,3): d.line((x,23,x,25),fill='#85836a')
 d.rectangle((6,28,10,29),fill='#282b25');d.rectangle((22,28,25,29),fill='#282b25')
 return im
def compass():
 im,d=sprite()
 d.ellipse((2,2,29,29),fill='#372b24');d.ellipse((3,3,28,28),fill='#966d3f');d.arc((3,3,28,28),165,330,fill='#ebca84',width=2)
 d.ellipse((6,6,25,25),fill='#263b40');d.ellipse((7,7,24,24),fill='#36595c')
 for x,y in [(15,7),(24,15),(15,24),(7,15)]:d.rectangle((x,y,x+1,y+1),fill='#c9c7a0')
 d.line((9,20,12,16,16,18,20,11,22,12),fill='#85b1a7',width=1)
 d.polygon([(21,9),(17,17),(11,23),(14,15)],fill='#e4b36c')
 d.polygon([(21,9),(17,17),(14,15)],fill='#d56852');d.rectangle((15,15,16,16),fill='#f1dfb1')
 d.rectangle((12,1,19,3),fill='#79603d');d.line((13,1,18,1),fill='#d6b074')
 return im
def frost():
 im,d=sprite()
 d.polygon([(15,1),(23,6),(26,15),(22,25),(16,30),(8,25),(5,13),(9,5)],fill='#253b45')
 d.polygon([(15,2),(22,7),(24,15),(20,24),(16,28),(10,23),(7,13),(10,6)],fill='#6ab4cf')
 d.polygon([(15,2),(16,15),(7,13),(10,6)],fill='#c4eef0')
 d.polygon([(16,15),(22,7),(24,15),(20,24)],fill='#4387a8')
 d.polygon([(7,13),(16,15),(16,28),(10,23)],fill='#7fd8e1')
 d.line((13,6,11,11,12,15),fill='#f0fcf7',width=1)
 d.line((5,19,11,23,16,24,23,21,26,17),fill='#364348',width=3);d.line((6,19,12,22,16,23,23,20,25,17),fill='#a3abab',width=1)
 d.rectangle((13,24,19,26),fill='#59686c');d.rectangle((15,24,17,25),fill='#d6c497')
 return im
def meter():
 im,d=sprite()
 d.rounded_rectangle((3,3,28,29),radius=3,fill='#292e2c')
 d.rounded_rectangle((4,4,27,27),radius=2,fill='#656f57')
 d.rectangle((6,6,25,20),fill='#bbb993');d.rectangle((7,7,24,19),fill='#d5d1a8')
 d.arc((8,9,23,23),180,350,fill='#515c46',width=1)
 for x,y in [(9,14),(11,11),(15,10),(19,11),(22,14)]:d.point((x,y),fill='#4a5444')
 d.line((15,18,21,12),fill='#ad593b',width=2);d.rectangle((14,17,16,19),fill='#4d4c40')
 d.rectangle((7,22,24,25),fill='#303e32');d.rectangle((9,23,14,24),fill='#a6d18a');d.rectangle((18,22,22,25),fill='#b88b4b')
 d.line((5,5,26,5),fill='#969b78');d.rectangle((10,28,21,30),fill='#343831')
 return im
def lantern():
 im,d=sprite()
 d.rectangle((12,1,19,4),fill='#684b31');d.rectangle((14,2,17,3),fill='#e7be78')
 d.polygon([(9,5),(22,5),(26,10),(26,23),(22,28),(9,28),(5,23),(5,10)],fill='#4b2b29')
 d.polygon([(10,6),(21,6),(24,11),(24,22),(21,26),(10,26),(7,22),(7,11)],fill='#b74d37')
 d.rectangle((10,8,21,24),fill='#d47849');d.rectangle((12,10,19,22),fill='#f4c17b')
 d.rectangle((14,12,17,20),fill='#ffe3a4')
 for x in (10,21):d.line((x,9,x,24),fill='#8f3d31',width=2)
 d.rectangle((8,5,23,8),fill='#ad7947');d.line((9,5,22,5),fill='#ebc582')
 d.rectangle((8,25,23,28),fill='#9f653e');d.line((10,25,21,25),fill='#dda15b')
 d.line((15,28,15,31),fill='#c25c3c');d.line((17,28,17,30),fill='#c25c3c')
 return im
# The foreman's stamped serial plate uses a rusty-copper lip, cold metal face and relief emblem.
def foreman():
 im,d=sprite()
 d.polygon([(6,5),(22,5),(28,9),(28,24),(24,28),(5,28),(2,24),(2,10)],fill='#241f1d')
 d.polygon([(6,6),(22,6),(27,10),(27,23),(23,27),(6,27),(3,23),(3,11)],fill='#925c3d')
 d.line((6,6,22,6,27,10),fill='#d49768',width=2)
 d.line((3,23,6,27,23,27),fill='#513c31',width=2)
 d.polygon([(7,9),(22,9),(24,11),(24,22),(21,24),(7,24),(6,22),(6,11)],fill='#344247')
 d.polygon([(7,10),(22,10),(23,12),(23,21),(21,23),(8,23),(7,21)],fill='#768484')
 d.line((8,10,22,10),fill='#b3c3bd')
 # Relief helmet / furnace stamp, set apart from the gear-shaped foundry badge.
 d.polygon([(11,12),(19,12),(21,14),(21,19),(19,19),(19,21),(12,21),(12,19),(10,19),(10,14)],fill='#364143')
 d.rectangle((12,13,19,15),fill='#b5b6a3')
 d.rectangle((13,16,14,17),fill='#df8e56');d.rectangle((17,16,18,17),fill='#df8e56')
 d.line((13,20,18,20),fill='#6f7c7a')
 for x,y in ((5,11),(25,11),(5,23),(25,23)):
  d.rectangle((x,y,x+1,y+1),fill='#e3b688')
 d.line((10,25,20,25),fill='#bf8660')
 return im

# Original chart-inspired compass face. Needle frames follow the vanilla compass_00 down,
# _08 left, _16 up, _24 right mapping; this is the client dispatch, NOT a custom teleport.
def survey_compass(frame):
 im,d=sprite()
 d.rounded_rectangle((2,4,29,29),radius=4,fill='#362c22')
 d.polygon([(5,4),(11,3),(15,5),(22,3),(27,5),(28,25),(23,28),(17,26),(11,28),(5,26)],fill='#825b3e')
 d.polygon([(6,5),(11,4),(15,6),(22,4),(26,6),(27,24),(23,26),(17,24),(11,26),(6,24)],fill='#d8b579')
 d.polygon([(11,4),(15,6),(15,24),(11,26)],fill='#ac915d')
 d.polygon([(15,6),(22,4),(23,26),(17,24)],fill='#e1c28c')
 d.line((7,8,12,10,16,8,24,9),fill='#8c8f67')
 d.line((7,22,10,20,12,21,16,19,23,22,25,21),fill='#777f5b')
 d.ellipse((7,7,24,24),fill='#59412f')
 d.ellipse((8,8,23,23),fill='#ac7c4b')
 d.arc((8,8,23,23),165,315,fill='#ead09a',width=1)
 d.ellipse((10,10,21,21),fill='#283736')
 for x,y in ((15,9),(22,15),(15,22),(9,15)):d.point((x,y),fill='#edd4a2')
 angle=2*math.pi*frame/32
 dx,dy=-math.sin(angle),math.cos(angle)
 cx,cy=15.5,15.5
 pos=lambda a,b:(round(cx+dx*a-dy*b),round(cy+dy*a+dx*b))
 d.polygon([pos(6,0),pos(0,2),pos(-5,0),pos(0,-2)],fill='#b9a17a')
 d.polygon([pos(6,0),pos(0,2),pos(0,-2)],fill='#d34d40')
 d.line([pos(5,0),pos(0,0)],fill='#f79b6d',width=1)
 d.rectangle((15,15,16,16),fill='#f5dfb0')
 return im

def compass_dispatch(node):
 # Preserve all original conditions/range properties including lodestone tracking and wobble.
 if isinstance(node,list):return [compass_dispatch(x) for x in node]
 if isinstance(node,dict):
  out={k:compass_dispatch(v) for k,v in node.items()}
  model=out.get('model')
  if out.get('type')=='minecraft:model' and isinstance(model,str) and model.startswith('minecraft:item/compass_'):
   frame=model.split('_')[-1]
   assert frame.isdigit() and 0<=int(frame)<32
   out['model']='volcano:item/relay_survey_compass_'+frame
  return out
 return node

samples=[
 dict(id='dawn_clock',base='clock',key='volcano:dawn_clock_v1',receipt='2027元旦个人签到（仅新发放阶段的候选模型绑定）',name='2027 · 曙光纪念钟',accent='#D6B474',description='黄铜钟壳 / 暮蓝珐琅 / 破晓光',sprite=clock()),
 dict(id='foundry_badge',base='iron_nugget',key='volcano:foundry_badge_v1',receipt='MEMENTO_WORKSHOP_BADGE · 第5章冶炼工坊',name='冶炼工坊徽记',accent='#92A5A3',description='冲压钢齿 / 琥珀嵌边 / 工坊铁砧',sprite=badge())
,
 dict(id='signal_radio',base='clock',key='volcano:signal_radio_v1',receipt='MEMENTO_FIRST_SIGNAL_RADIO',name='第一束信号纪念钟',accent='#D0A65C',description='橄榄绿电台 / 黄铜旋钮',sprite=radio()),
 dict(id='route_compass',base='compass',key='volcano:route_compass_v1',receipt='MEMENTO_ERA2_SUPPLY_MONUMENT',name='补给航线纪念罗盘',accent='#66B1B3',description='旧航路图 / 铜质指针',sprite=compass()),
 dict(id='frost_core',base='amethyst_shard',key='volcano:frost_core_v1',receipt='MEMENTO_FROST_CORE_TROPHY',name='寒霜核心陈列品',accent='#93D9E2',description='冰晶 / 金属固定环',sprite=frost()),
 dict(id='grid_meter',base='clock',key='volcano:grid_meter_v1',receipt='MEMENTO_GRID_EMBLEM',name='废土电网纪念仪表',accent='#9DBA73',description='搪瓷表盘 / 电压读数',sprite=meter()),
 dict(id='spring_lantern',base='lantern',key='volcano:spring_lantern_v1',receipt='春节独立签到候选（未启用）',name='团圆纪念灯',accent='#E49962',description='红铜灯身 / 暖金灯芯',sprite=lantern()),
 dict(id='foreman_badge',base='iron_nugget',key='volcano:foreman_badge_v1',receipt='boss-foreman',name='铁甲监工铭牌',accent='#CC895D',description='锈铜包边 / 铁质冲压铭牌',source_label='击退失控的工坊监工；有效贡献达10%，每个成功挑战窗口一件',scene='foreman_boss',sprite=foreman()),
 dict(id='relay_survey_compass',base='compass',key='volcano:relay_survey_compass_v1',receipt='deep_relay',name='运输线调查罗盘',accent='#D4B776',description='折叠航图 / 动态原版指针',source_label='重返失联运输线 · 达标个人礼包内的指南针；同一周期只发一次',scene='deep_relay',dynamic_compass=True,sprite=survey_compass(20))
]

def write(path,obj):
 path.parent.mkdir(parents=True,exist_ok=True);path.write_text(json.dumps(obj,ensure_ascii=False,separators=(',',':'))+'\n',encoding='utf-8')
write(PACK/'pack.mcmeta',{'pack':{'description':'VOLCANO · 废土收藏','min_format':[104,0],'max_format':[104,0]}})
bases={}
for s in samples:
 frames=[(f"{s['id']}_{i:02d}",survey_compass(i)) for i in range(32)] if s.get('dynamic_compass') else [(s['id'],s['sprite'])]
 for image_id,image in frames:
  t=PACK/'assets/volcano/textures/item'/f"{image_id}.png";t.parent.mkdir(parents=True,exist_ok=True);image.save(t)
  write(PACK/'assets/volcano/models/item'/f"{image_id}.json",{'parent':'minecraft:item/generated','textures':{'layer0':f"volcano:item/{image_id}"}})
 bases.setdefault(s['base'],[]).append(s)
 assert s['sprite'].size==(32,32) and s['sprite'].mode=='RGBA'
for base,group in bases.items():
 old=vanilla[base]
 new=dict(old);new['model']={'type':'minecraft:select','property':'minecraft:custom_model_data','index':0,'cases':[{'when':s['key'],'model':compass_dispatch(old['model']) if s.get('dynamic_compass') else {'type':'minecraft:model','model':f"volcano:item/{s['id']}"}} for s in group],'fallback':old['model']}
 assert new['model']['fallback']==old['model']
 write(PACK/'assets/minecraft/items'/f"{base}.json",new)
out=ROOT/'volcano-collectibles-26.4.1.zip'
with zipfile.ZipFile(out,'w',compression=zipfile.ZIP_DEFLATED,compresslevel=9) as z:
 for f in sorted(PACK.rglob('*')):
  if f.is_file():
   i=zipfile.ZipInfo(f.relative_to(PACK).as_posix(),(2026,12,31,0,0,0));i.compress_type=zipfile.ZIP_DEFLATED
   z.writestr(i,f.read_bytes())
with zipfile.ZipFile(out) as z:
 assert z.testzip() is None and len(z.namelist())==1+2*(len(samples)-1+32)+len(bases)
 for base,group in bases.items():
  a=json.loads(z.read('assets/minecraft/items/'+base+'.json'));o=vanilla[base]
  assert a['model']['fallback']==o['model'] and [x['when'] for x in a['model']['cases']]==[s['key'] for s in group]
  assert {k:v for k,v in a.items() if k!='model'}=={k:v for k,v in o.items() if k!='model'}
  if base=='compass':
   case=next(c for c in a['model']['cases'] if c['when']=='volcano:relay_survey_compass_v1')
   assert case['model']==compass_dispatch(o['model'])
   assert all(f'assets/volcano/models/item/relay_survey_compass_{i:02d}.json' in z.namelist() for i in range(32))
# Preview is optional; the runtime pack never requires fonts.
if args.preview:
 fontpath='/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc'
 def font(size,bold=False):
  return ImageFont.truetype('/usr/share/fonts/opentype/noto/NotoSansCJK-Bold.ttc' if bold else fontpath,size,index=2)
 board=Image.new('RGB',(1260,1260),'#111618');d=ImageDraw.Draw(board)
 d.text((36,25),'VOLCANO / 废土收藏',font=font(34,True),fill='#E7D5AD')
 d.text((38,76),'32×32 原创像素纹理 · 章节、节日及事件专属藏品',font=font(19),fill='#A2A9A5')
 for i,s in enumerate(samples):
  x=36+(i%3)*400;y=130+(i//3)*363
  d.rounded_rectangle((x,y,x+380,y+343),radius=10,fill='#202729',outline='#394143',width=1)
  d.rectangle((x,y,x+380,y+4),fill=s['accent'])
  d.rectangle((x+14,y+24,x+366,y+222),fill='#171d20')
  for n in range(0,352,22):
   d.line((x+16+n,y+25,x+16+n,y+221),fill='#1d2528')
  for n in range(0,198,22):d.line((x+16,y+25+n,x+365,y+25+n),fill='#1d2528')
  large=s['sprite'].resize((192,192),Image.Resampling.NEAREST)
  board.paste(large,(x+94,y+27),large)
  d.text((x+14,y+238),s['name'],font=font(20,True),fill=s['accent'])
  d.text((x+14,y+271),s['description'],font=font(15),fill='#D1D7D2')
  d.text((x+14,y+302),('事件新增 · 领取门槛见图鉴' if i>=7 else '节日候选' if i==6 else '原有奖励 · 外观增强'),font=font(15),fill='#8E9797')
 d.text((38,1215),'实际纹理放大预览 · 非游戏截图 · 原版模型完整保留',font=font(19),fill='#9BABA7')
 board.save(ROOT/'VOLCANO-collectibles-expanded.png')
doc={'version':version['id'],'pack_format':[104,0],'samples':[{k:v for k,v in s.items() if k!='sprite'} for s in samples],'zip_bytes':out.stat().st_size,'sha1':hashlib.sha1(out.read_bytes()).hexdigest(),'sha256':hashlib.sha256(out.read_bytes()).hexdigest(),'fallback':'exact original client model JSON structure','scope':'optional inventory and display-frame visuals; no reward identity or game-rule modification'}
doc['filename']=out.name
if args.preview:
 preview=ROOT/'VOLCANO-collectibles-expanded.png'
 doc['preview']={'filename':preview.name,'sha256':hashlib.sha256(preview.read_bytes()).hexdigest(),'width':1260,'height':1260}
write(ROOT/'manifest.json',doc);print(json.dumps(doc,ensure_ascii=False,indent=2))
