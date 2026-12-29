import fcntl, json, os, pathlib, shutil, socket, subprocess, sys, time
ROOT=pathlib.Path('/path/to/server-instance')
WD=ROOT/'.watchdog'
HOLD=WD/'hold'
STATE=WD/'state.json'
LOG=WD/'watchdog.log'
TMUX=['/usr/bin/tmux','-L','volcano-wasteland']
HOST='vmc-example-host'
MIN_MEM=3072
MIN_DISK=3072
MAX_ATTEMPTS=3
WINDOW=1800
BACKOFF=120
def clean_shutdown(text):
    lower=text.lower()
    if any(x in lower for x in ('outofmemoryerror','encountered an unexpected exception','this crash report has been saved','a fatal error has been detected')):
        return False
    return 'stopping server' in lower and 'all regionfile i/o tasks to complete' in lower
def choose(hold,session,java,port,clean,mem,disk,attempts,now):
    if hold:return 'hold'
    if session or java:return 'running'
    if port:return 'port-occupied'
    if clean:return 'manual-stop'
    if mem<MIN_MEM:return 'low-memory'
    if disk<MIN_DISK:return 'low-disk'
    recent=[t for t in attempts if now-t<WINDOW]
    if len(recent)>=MAX_ATTEMPTS:return 'retry-limit'
    if recent and now-recent[-1]<BACKOFF:return 'backoff'
    return 'restart'
def selftest():
    args=(False,False,False,False,False,4096,5000,[],10000)
    cases=[('restart',args),('hold',(True,*args[1:])),('running',(False,True,*args[2:])),('running',(False,False,True,*args[3:])),('port-occupied',(*args[:3],True,*args[4:])),('manual-stop',(*args[:4],True,*args[5:])),('low-memory',(*args[:5],500,*args[6:])),('low-disk',(*args[:6],100,*args[7:])),('backoff',(*args[:7],[9950],10000)),('retry-limit',(*args[:7],[9000,9400,9700],10000))]
    for expected,a in cases:
        result=choose(*a)
        assert result==expected,(expected,result)
        print('PASS',expected)
    assert clean_shutdown('Stopping server\nAll RegionFile I/O tasks to complete')
    assert not clean_shutdown('OutOfMemoryError\nStopping server\nAll RegionFile I/O tasks to complete')
    assert not clean_shutdown('Abruptly killed')
    print('PASS clean vs abnormal classification')
    assert not backup_owner_alive('daily-backup:999999999')
    print('PASS stale maintenance PID detection')
def backup_owner_alive(token):
    try:
        pid=int(token.strip().split(':',1)[1])
        p=pathlib.Path('/proc')/str(pid)
        if (p/'cwd').resolve()!=ROOT:return False
        args=(p/'cmdline').read_bytes().split(b'\0')
        return any(pathlib.Path(os.fsdecode(a)).name=='daily-backup.py' for a in args)
    except (ValueError,IndexError,OSError):return False
def read_state():
    try:return json.loads(STATE.read_text())
    except FileNotFoundError:return {}
    except (ValueError,OSError):
        # Fail closed on damaged state rather than allowing restart storms.
        return {'attempts':[time.time()]*MAX_ATTEMPTS,'reason':'state-invalid'}
def write_state(s):
    temp=WD/'state.tmp';temp.write_text(json.dumps(s,separators=(',',':')));os.replace(temp,STATE)
def mem_mib():
    return next(int(l.split()[1])//1024 for l in pathlib.Path('/proc/meminfo').read_text().splitlines() if l.startswith('MemAvailable:'))
def live_java():
    for p in pathlib.Path('/proc').iterdir():
        try:
            if not p.name.isdigit() or p.stat().st_uid!=os.getuid():continue
            if (p/'cwd').resolve()!=ROOT:continue
            a=(p/'cmdline').read_bytes().split(b'\0')
            if a and pathlib.Path(os.fsdecode(a[0])).name=='java' and b'-jar' in a and b'paper.jar' in a:return True
        except (PermissionError,FileNotFoundError,ProcessLookupError,OSError):continue
    return False
def read_log():
    f=ROOT/'logs/latest.log'
    try:
        marker=WD/'run-start'
        if marker.exists() and f.stat().st_mtime+2 < float(marker.read_text().strip()):return ''
        with f.open('rb') as h:
            h.seek(max(0,f.stat().st_size-131072));return h.read().decode('utf-8','replace')
    except (FileNotFoundError,OSError,ValueError):return ''
def log(msg):
    if LOG.exists() and LOG.stat().st_size>262144:
        os.replace(LOG,WD/'watchdog.log.1')
    with LOG.open('a') as h:h.write(time.strftime('%F %T')+' '+msg+'\n')
def sample():
    session=subprocess.run(TMUX+['has-session','-t','=wasteland'],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode==0
    java=live_java()
    listener=subprocess.run(['/usr/bin/ss','-H','-ltn','( sport = :25565 )'],capture_output=True,text=True,check=True).stdout.strip()
    mem=mem_mib();disk=shutil.disk_usage(ROOT).free//1048576
    return session,java,bool(listener),mem,disk
def run(status=False):
    if socket.gethostname()!=HOST or pathlib.Path.cwd().resolve()!=ROOT: raise SystemExit('wrong hostname or path')
    WD.mkdir(mode=0o700,exist_ok=True)
    with (WD/'lock').open('a') as lock:
        try:fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError: return
        now=time.time();s=read_state();attempts=[t for t in s.get('attempts',[]) if now-t<WINDOW]
        session,java,port,mem,disk=sample()
        # Existing Java may not yet use the launch wrapper; fall back to a clean shutdown log.
        # Recover an interrupted unattended backup, while preserving deliberate stop.sh holds.
        if HOLD.exists() and not status:
            token=HOLD.read_text()
            if token.startswith('daily-backup:') and not backup_owner_alive(token):
                with (ROOT/'.start.lock').open('a') as startlock:
                    try:fcntl.flock(startlock,fcntl.LOCK_EX|fcntl.LOCK_NB)
                    except BlockingIOError:pass
                    else:
                        if HOLD.exists() and HOLD.read_text()==token:
                            HOLD.unlink();s['recover_backup']=True
                            log('stale unattended backup hold cleared')
        exit_marker=WD/'exit-kind'
        clean=exit_marker.read_text().strip()=='clean' if exit_marker.exists() else clean_shutdown(read_log())
        if s.get('recover_backup'):clean=False
        action=choose(HOLD.exists(),session,java,port,clean,mem,disk,attempts,now)
        if status:
            print(json.dumps({'action':action,'hold':HOLD.exists(),'tmux':session,'java':java,'port':port,'mem_available_mib':mem,'disk_available_mib':disk,'attempts_last_30m':len(attempts),'last_reason':s.get('reason')},ensure_ascii=False))
            return
        prior=s.get('reason')
        if action=='running' and java and port:
            s.pop('recover_backup',None)
            stable=s.get('stable_since',now) if prior=='running' else now
            s['stable_since']=stable
            if now-stable>=300:attempts=[]
        else:s.pop('stable_since',None)
        if action=='manual-stop':
            HOLD.write_text('normal console shutdown detected\n')
        if action=='restart':
            attempts.append(now)
            s.update(attempts=attempts,reason='restart')
            write_state(s)
            log('unexpected server exit; restart attempt '+str(len(attempts))+' / '+str(MAX_ATTEMPTS))
            result=subprocess.run(['/bin/sh',str(ROOT/'start.sh'),'--watchdog'],cwd=ROOT,timeout=20,capture_output=True,text=True)
            log('start.sh return='+str(result.returncode)+' '+(result.stdout+result.stderr).strip()[:300])
        elif action!=prior:log('state='+action+' mem_mib='+str(mem)+' disk_mib='+str(disk))
        s.update(attempts=attempts,reason=action)
        write_state(s)
if __name__=='__main__':
    if '--self-test' in sys.argv:selftest()
    else:run('--status' in sys.argv)
