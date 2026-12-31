#!/usr/bin/env python3
"""Local, low-volume MC maintenance alerts. No network calls to storage."""
import argparse, datetime as dt, fcntl, json, os, pathlib, re, shutil, subprocess, time
from backup import listed, sidecar, expected

GIB = 1024**3
HOUR = 3600
def read(path):
    try: return json.loads(path.read_text())
    except (OSError, ValueError): return {}
def epoch(value):
    try: return dt.datetime.fromisoformat(value).timestamp()
    except (ValueError, TypeError): return 0
def age(timestamp, now):
    return max(0, (now-timestamp)/HOUR)
def latest_archive(root):
    for p in listed(root/'backups'):
        try:
            if expected(p) and p.stat().st_size > 0:
                return p.name, p.stat().st_mtime
        except (OSError, ValueError, IndexError): pass
    return None, 0
def mc_ok(root):
    try:
        p = subprocess.run(['python3','-B','status.py'], cwd=root, capture_output=True, text=True, timeout=9, check=True)
        n = json.loads(p.stdout)['players']['online']
        return isinstance(n,int) and n>=0
    except (OSError, ValueError, KeyError, subprocess.SubprocessError): return False
def host_cleanup_issue(path,now):
    if path is None:return ""
    d=read(path);jobs=d.get('jobs',{})
    if not isinstance(jobs,dict):return '主机清理状态暂不可读取，请检查维护入口。'
    labels={'docker-cache':('Docker构建缓存',9*24),'astrbot-cache':('AstrBot临时缓存',48),'napcat-cache':('NapCat媒体缓存',48)}
    issues=[]
    for k,(label,hours) in labels.items():
        j=jobs.get(k,{})
        ts=epoch(j.get('checked_at') or d.get('checked_at'))
        if j.get('consecutive_failures',0)>=2:issues.append(label+'连续失败')
        elif not j or not ts or age(ts,now)>hours:issues.append(label+'检查超期')
    return '主机维护：'+'；'.join(issues)+'。请使用 maintain status 查看。' if issues else ''
def observe(root, state, now, check=mc_ok, host_status=None):
    meta=root/'.maintenance'; out={}
    free=shutil.disk_usage(root).free
    cap=read(meta/'capacity.json')
    if free<10*GIB: out['disk']='磁盘紧急：剩余不足10 GiB，暂停新增冷备和解包。'
    elif free<20*GIB or cap.get('level') in ('warning','urgent'):
        out['disk']='磁盘预警：剩余不足20 GiB或增长趋势接近警戒线。'
    name, stamp=latest_archive(root)
    if not stamp or age(stamp,now)>48: out['cold']='本地有效冷备超过48小时未更新，请检查在线玩家与备份日志。'
    remote=read(meta/'remote-status.json'); rc=read(meta/'remote-capacity.json')
    if rc.get('remote_bytes',0)>=8_000_000_000: out['b2']='B2已达8 GB，暂停新增上传；只在确认免费额度后整理。'
    elif rc.get('remote_bytes',0)>=6_000_000_000: out['b2']='B2已达6 GB预警线，请查看控制台免费余量。'
    if name and remote.get('last_archive')!=name and age(epoch(remote.get('last_success')),now)>48:
        out['remote']='异地冷备超过48小时未同步，请检查本地远程状态；不要扩大付费额度。'
    # Only persistent failure, and suppress signals during intentional stop/backup.
    held=(root/'.watchdog/hold').exists()
    state['mc_misses']=0 if held or check(root) else state.get('mc_misses',0)+1
    if state['mc_misses']>=3: out['mc']='MC连续3次状态检测失败，请检查 watchdog 和启动日志。'
    if not held and remote.get('status')=='error':
        state['remote_misses']=state.get('remote_misses',0)+1
    else: state['remote_misses']=0
    if state['remote_misses']>=3:
        out.setdefault('remote','异地备份持续失败，请检查本地 remote-status.json。')
    res=read(meta/'resource-world-maintenance-health.json')
    if res.get('alert') is True: out['resource']='资源世界自动重置遇到阻塞，请查看维护健康状态。'
    issue=host_cleanup_issue(host_status,now)
    if issue:out['host-cleanup']=issue
    return out
def send(cfg, body):
    # HTTP is bound to container loopback. Secret travels via stdin, not argv/logs.
    if not re.fullmatch(r'[A-Za-z0-9_.-]+',cfg['container']): raise ValueError('bad container')
    port=int(cfg['port']); uid=int(cfg['recipient']); token=cfg['token']
    if not 1<=port<=65535 or uid<=0 or not re.fullmatch(r'[A-Za-z0-9_-]+',token): raise ValueError('bad alert config')
    data=json.dumps({'user_id':uid,'message':[{'type':'text','data':{'text':body}}]},ensure_ascii=False)
    config='url = "http://127.0.0.1:'+str(port)+'/send_private_msg"\nheader = "Content-Type: application/json"\nheader = "Authorization: Bearer '+token+'"\ndata = '+json.dumps(data,ensure_ascii=False)+'\n'
    p=subprocess.run(['docker','exec','-i',cfg['container'],'curl','-sS','--max-time','12','--config','-'], input=config,text=True,capture_output=True,timeout=16,check=True)
    result=json.loads(p.stdout)
    if result.get('status')!='ok' or result.get('retcode')!=0: raise RuntimeError('NapCat did not accept message')
    return result.get('data',{}).get('message_id')
def save(path,state):
    tmp=path.with_suffix('.tmp')
    tmp.write_text(json.dumps(state,ensure_ascii=False,indent=2)+'\n')
    os.replace(tmp,path)
def changes(previous,current):
    return [v for k,v in current.items() if previous.get(k)!=v], [k for k in previous if k not in current]
def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--root',type=pathlib.Path,default=pathlib.Path(__file__).resolve().parent)
    p.add_argument('--config',type=pathlib.Path,default=pathlib.Path.home()/'.config/vmc-alert/napcat.json')
    p.add_argument('--test-send',action='store_true');p.add_argument('--preview',action='store_true');p.add_argument('--host-status',type=pathlib.Path,help='optional local host maintenance summary')
    args=p.parse_args();os.umask(0o077);root=args.root.resolve()
    meta=root/'.maintenance';meta.mkdir(exist_ok=True)
    if args.test_send:
        mid=send(read(args.config),'【废土复兴·维护通知】告警渠道测试成功。仅为连通性测试，服务器无需停服。')
        print('NAPCAT_ACCEPTED',mid);return
    with (meta/'alert.lock').open('a') as lock:
        try:fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError:return
        path=meta/'alert-status.json';state=read(path);now=time.time()
        current=observe(root,state,now,host_status=args.host_status); prev=state.get('sent',{})
        state.update(checked_at=dt.datetime.now().astimezone().isoformat(),current=current)
        new,recovered=changes(prev,current)
        if args.preview:
            print(json.dumps({'current':current,'new':new,'recovered':recovered},ensure_ascii=False));return
        if new or recovered:
            if now>=state.get('retry_after',0):
                lines=['【废土复兴·维护通知】']+new
                labels={'disk':'磁盘','cold':'本地冷备','remote':'异地备份','b2':'B2容量','mc':'MC服务','resource':'资源世界','host-cleanup':'主机清理'}
                lines+=['已恢复：'+labels.get(k,k) for k in recovered]
                try:
                    mid=send(read(args.config),'\n'.join(lines))
                    state.update(sent=current,last_send_id=mid,last_send_at=state['checked_at'],retry_after=0,delivery='accepted')
                except Exception:
                    # Avoid printing credentials, raw HTTP response or repeated sends.
                    state.update(delivery='failed_or_unconfirmed',retry_after=now+HOUR)
        save(path,state)
if __name__=='__main__':main()
