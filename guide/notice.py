"""公告与维护状态：唯一内容源、原子状态文件、无新增常驻进程。"""
import argparse,json,os,pathlib,re,tempfile,time,uuid
ROOT=pathlib.Path(__file__).resolve().parent
GAME=ROOT.parent
STATIC=ROOT/'content/announcement.json'
RUNTIME=GAME/'.maintenance/notice.json'
MAX_BYTES=8192
PATHS={'/guide/changelog.html','/guide-zh.html','/guide/commands.html','/guide/play.html'}
ID=re.compile(r'^[a-zA-Z0-9][a-zA-Z0-9_-]{0,79}$')

def read(path):
    try:
        if path.stat().st_size>MAX_BYTES:return None
        data=json.loads(path.read_text(encoding='utf-8'))
        return data if isinstance(data,dict) else None
    except (OSError,ValueError,UnicodeError):return None

def short(s,n):return isinstance(s,str) and 0<len(s.strip())<=n and not any(ord(c)<32 or 127<=ord(c)<=159 for c in s)
def integer(v):return type(v) is int
def active_static(data,now):
    if not isinstance(data,dict):return None
    keys={'id','title','message','published_at','expires_at','url'}
    if set(data)!=keys:return None
    if not isinstance(data['id'],str) or not ID.fullmatch(data['id']):return None
    if not short(data['title'],40) or not short(data['message'],180) or not isinstance(data['url'],str) or data['url'] not in PATHS:return None
    start,end=data['published_at'],data['expires_at']
    if not integer(start) or not integer(end) or not start<=now<end or end-start>31*86400:return None
    return {k:data[k] for k in keys}

def active_maintenance(data,now):
    if not isinstance(data,dict):return None
    keys={'id','phase','message','started_at','deadline','expires_at','updated_at'}
    if set(data)!=keys or not isinstance(data['id'],str) or not ID.fullmatch(data['id']):return None
    if not isinstance(data['phase'],str) or data['phase'] not in ('countdown','restarting','restored') or not short(data['message'],120):return None
    vals=[data[k] for k in ('started_at','deadline','expires_at','updated_at')]
    if not all(integer(v) for v in vals):return None
    start,deadline,expire,updated=vals
    if not start<=updated<=now+5 or deadline<start or expire<=now or expire-updated>1800:return None
    if data['phase']=='countdown' and now>=deadline:
        return {**data,'phase':'restarting'}
    return {k:data[k] for k in keys}

def fields(now=None):
    now=int(time.time()) if now is None else int(now)
    a=active_static(read(STATIC),now);m=active_maintenance(read(RUNTIME),now)
    out={}
    if a:out['announcement']=a
    if m:out['maintenance_notice']=m
    return out

def atomic(path,data,mode):
    path.parent.mkdir(parents=True,exist_ok=True)
    fd,tmp=tempfile.mkstemp(prefix='.'+path.name+'.',dir=path.parent)
    try:
        with os.fdopen(fd,'w',encoding='utf-8') as f:json.dump(data,f,ensure_ascii=False,separators=(',',':'));f.write('\n')
        os.chmod(tmp,mode);os.replace(tmp,path)
    finally:
        if os.path.exists(tmp):os.unlink(tmp)

def immediate(phase):
    # Use existing probe only after success/cancellation when necessary.
    # While countdown or stop, keep last known player count and sample age; never fabricate freshness.
    import refresh_status as rs
    now=int(time.time())
    if phase in ('countdown','restarting'):
        old=read(ROOT/'public/guide/status.json') or {}
        data={k:v for k,v in old.items() if k in ('checked_at','version','online','max')}
        if not integer(data.get('checked_at')) or not 0<=now-data['checked_at']<=150:
            data={'checked_at':now}
        data['state']='maintenance'
    else:
        result=rs.probe();data=rs.payload(False,(GAME/'.watchdog/hold').exists(),result,now)
    data.update(fields(now))
    for target in [ROOT/'public/guide/status.json',GAME/'bluemap/web/guide/status.json']:rs.atom(target,data)

def change(mode,seconds=None,message=None):
    now=int(time.time());data=read(RUNTIME)
    if mode=='begin':
        if not integer(seconds) or not 15<=seconds<=600 or not short(message,120):raise ValueError('无效维护倒计时或说明')
        data=dict(id='maintenance-'+uuid.uuid4().hex,phase='countdown',message=message,started_at=now,deadline=now+seconds,expires_at=now+seconds+300,updated_at=now)
    elif mode in ('stopping','finish'):
        if not data or not active_maintenance(data,now):raise ValueError('没有有效的维护记录')
        data={**data,'phase':'restarting' if mode=='stopping' else 'restored','updated_at':now,'expires_at':now+(600 if mode=='stopping' else 1800)}
    elif mode=='cancel':
        RUNTIME.unlink(missing_ok=True);immediate('cancel');return
    else:raise ValueError('unknown operation')
    atomic(RUNTIME,data,0o600);immediate(data['phase'])

def main():
    p=argparse.ArgumentParser();sub=p.add_subparsers(dest='action',required=True)
    b=sub.add_parser('begin');b.add_argument('seconds',type=int);b.add_argument('message')
    for k in ('stopping','finish','cancel','check','refresh','clear-announcement'):sub.add_parser(k)
    b=sub.add_parser('announce');b.add_argument('title');b.add_argument('message');b.add_argument('--days',type=int,default=7);b.add_argument('--url',choices=sorted(PATHS),default='/guide/changelog.html')
    a=p.parse_args()
    if a.action=='check':
        print(json.dumps(fields(),ensure_ascii=False));return
    if a.action in ('announce','clear-announcement','refresh'):
        if a.action=='announce':
            now=int(time.time());d=dict(id='release-'+uuid.uuid4().hex,title=a.title,message=a.message,published_at=now,expires_at=now+a.days*86400,url=a.url)
            if not active_static(d,now):raise ValueError('公告标题、内容或期限无效；期限1-31天。')
            atomic(STATIC,d,0o600)
        elif a.action=='clear-announcement':STATIC.unlink(missing_ok=True)
        import refresh_status as rs
        rs.main();return
    change(a.action,getattr(a,'seconds',None),getattr(a,'message',None))
if __name__=='__main__':main()

