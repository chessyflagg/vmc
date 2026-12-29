#!/usr/bin/env python3
"""每分钟读取原有 Minecraft 状态；只发布公开字段，不记录玩家身份。"""
import fcntl,json,os,pathlib,subprocess,tempfile,time,sys
sys.dont_write_bytecode=True
import game_data
import region_public_reader
import notice
ROOT=pathlib.Path(__file__).resolve().parent
GAME=ROOT.parent
def is_maintenance():
    try:
        with (GAME/'.maintenance/backup.lock').open('rb') as f:
            try:fcntl.flock(f,fcntl.LOCK_EX|fcntl.LOCK_NB)
            except BlockingIOError:return True
            else:fcntl.flock(f,fcntl.LOCK_UN)
    except FileNotFoundError:pass
    return False
def probe():
    try:
        p=subprocess.run([sys.executable,str(GAME/'status.py')],cwd=GAME,timeout=7,capture_output=True,text=True,check=True)
        raw=json.loads(p.stdout)
        online=raw['players']['online'];maximum=raw['players']['max']
        version=raw['version']['name']
        if not (type(online) is int and type(maximum) is int and 0<=online<=maximum<=10000 and isinstance(version,str) and 0<len(version)<=100):return None
        return version,online,maximum
    except (OSError,ValueError,KeyError,TypeError,subprocess.SubprocessError):return None
def payload(maintenance,hold,result,now):
    d={'checked_at':int(now),'state':'maintenance' if maintenance or (hold and result) else 'stopped' if hold else 'online' if result else 'unavailable'}
    if result:
        version,online,maximum=result
        d.update(version=version,online=online,max=maximum)
    return d
def atom(p,data):
    p.parent.mkdir(parents=True,exist_ok=True)
    fd,tmp=tempfile.mkstemp(prefix='.status.',dir=p.parent)
    try:
        with os.fdopen(fd,'w') as f:json.dump(data,f,ensure_ascii=False,separators=(',',':'));f.write('\n')
        os.chmod(tmp,0o644);os.replace(tmp,p)
    finally:
        if os.path.exists(tmp):os.unlink(tmp)
def selftest():
    r=('Paper 26.4.1',0,10)
    for m,h,p,state in [(False,False,r,'online'),(True,False,r,'maintenance'),(True,True,None,'maintenance'),(False,True,None,'stopped'),(False,False,None,'unavailable'),(False,True,r,'maintenance')]:
        d=payload(m,h,p,123);assert d['state']==state
        assert ('online' in d)==bool(p) and 'sample' not in d
    print('6 status cases passed (online zero, maintenance, stopped, unavailable, transition)')
def main():
    if '--self-test' in sys.argv:selftest();return
    result=probe()
    now=int(time.time()); detail=notice.fields(now)
    ongoing=detail.get('maintenance_notice',{}).get('phase') in ('countdown','restarting')
    # A maintenance notice is active only within its expiry; a held lock covers a cold backup or unlabeled maintenance.
    data=payload(ongoing or is_maintenance(),(GAME/'.watchdog/hold').exists(),result,now)
    data.update(detail)
    if '--check' in sys.argv:print(json.dumps(data,ensure_ascii=False));return
    assert ROOT.name=='guide'
    for target in [ROOT/'public/guide/status.json',GAME/'bluemap/web/guide/status.json']:atom(target,data)
    try:
        static=json.loads((ROOT/'content/game-data.json').read_text())
        world=game_data.snapshot(GAME,static,int(time.time()))
    except (OSError,ValueError,KeyError,TypeError,AssertionError):
        world={'checked_at':int(time.time()),'state':'unavailable'}
    try:
        era=max(0,int(world.get('era',1))-1)
        world.update(region_public_reader.region_projection(GAME/'plugins/WastelandProgression',era))
    except Exception:
        world.update({'regions_state':'unavailable','regions_fresh':False,'regions':[]})
    for target in [ROOT/'public/guide/world.json',GAME/'bluemap/web/guide/world.json']:atom(target,world)

if __name__=='__main__':main()

