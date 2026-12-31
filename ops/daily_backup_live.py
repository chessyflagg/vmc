#!/usr/bin/python3
import argparse,fcntl,json,os,pathlib,re,shutil,signal,socket,subprocess,sys,time
os.umask(0o077)
from backup import settings, selected, make_archive, rotate, listed as sorted_backups, verified, digest, backup_lock

def stamp():return time.strftime('%Y%m%d-%H%M%S')
def say(msg):print(time.strftime('%Y-%m-%d %H:%M:%S'),msg,flush=True)
def run(args,**kwargs):return subprocess.run(args,cwd=ROOT,**kwargs)
def configure(a):
 global CFG,ROOT,D,M,W,H,HOST,TMUX,SESSION,PORT
 CFG=settings(a.root,a.config);ROOT=CFG.root;D=CFG.backup_dir;M=ROOT/'.maintenance';W=ROOT/'.watchdog';H=W/'hold'
 HOST=CFG.live['expected_host'];TMUX=['/usr/bin/tmux','-L',CFG.live['tmux_socket']];SESSION=CFG.live['tmux_session'];PORT=CFG.live['port']
 if CFG.mode!='live':raise ValueError('set mode=live for the existing tmux adapter')
 if HOST and socket.gethostname()!=HOST:raise ValueError('live backup host mismatch')
 D.mkdir(mode=0o700,parents=True,exist_ok=True);M.mkdir(mode=0o700,exist_ok=True);W.mkdir(mode=0o700,exist_ok=True)
def status():
 try:
  txt=run(['/usr/bin/python3','status.py'],capture_output=True,text=True,timeout=8,check=True).stdout.strip()
  n=json.loads(txt)['players']['online']
  return n if isinstance(n,int) and not isinstance(n,bool) and n>=0 else None
 except (ValueError,KeyError,TypeError,subprocess.SubprocessError,OSError):return None
def active():
 return run(TMUX+['has-session','-t','='+SESSION],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode==0
def console_attached():
 p=run(TMUX+['list-clients','-t',SESSION,'-F','#{client_name}'],capture_output=True,text=True)
 return p.returncode!=0 or bool(p.stdout.strip())
def port_taken():
 return bool(run(['/usr/bin/ss','-H','-ltn',f'( sport = :{PORT} )'],capture_output=True,text=True,check=True).stdout.strip())
def send(text):
 p=run(TMUX+['list-panes','-s','-t',SESSION,'-F','#{pane_id}'],capture_output=True,text=True,check=True).stdout.strip()
 assert re.fullmatch(r'%[0-9]+',p)
 run(TMUX+['send-keys','-t',p,'End','C-u'],check=True)
 run(TMUX+['send-keys','-t',p,'-l',text],check=True)
 run(TMUX+['send-keys','-t',p,'Enter'],check=True)
def own_hold(token):return H.exists() and H.read_text()==token
def interrupted(signum,frame):raise InterruptedError('backup interrupted')
def completed_today(directory,last,now):
 # A maintenance/manual archive also counts, after its SHA-256 is verified.
 today=now.replace('-','')
 backups=sorted_backups(directory)
 if not backups or today not in backups[0].name:return False
 latest=backups[0]
 if last.exists() and last.read_text().strip()==now and latest.with_name(latest.name+'.sha256').is_file():
  return True
 if not verified(latest):return False
 last.write_text(now+'\n')
 return True
def daily(manual=False):
 now=time.strftime('%F')
 last=M/'last-backup-date'
 if not manual and completed_today(D,last,now):say('SKIP verified backup already exists today');return
 if H.exists():say('SKIP manual stop/maintenance');return
 if status()!=0 or not active():say('SKIP player online or server not reachable');return
 if console_attached():say('SKIP interactive console attached');return
 task=ROOT/'plugins/Chunky/tasks.log'
 if task.exists():
  lines=[l for l in task.read_text(errors='replace').splitlines() if 'world=' in l]
  if lines and '] started ' in lines[-1]:say('SKIP Chunky busy');return
 if shutil.disk_usage(D).free<CFG.min_free_gib*1024**3:say('SKIP backup destination below configured free-space threshold');return
 # A missing source dependency must not trigger a needless stop.
 selected(CFG)
 token='daily-backup:'+str(os.getpid())+'\n'
 # Serialize the intent with the launcher and explicit stop command.
 with (ROOT/'.start.lock').open('a') as lock:
  fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
  if H.exists() or status()!=0 or console_attached():say('SKIP state changed');return
  H.write_text(token)
 stopped=False;success=False;dest=None;stop_sent=False
 try:
  if console_attached():say('SKIP interactive console attached');return
  send('save-all flush');time.sleep(3)
  if status()!=0:say('SKIP player joined during save');return
  if not own_hold(token) or console_attached():say('SKIP admin changed maintenance state or console attached');return
  send('stop');stop_sent=True
  for _ in range(90):
   if not active() and not port_taken():
    stopped=True;break
   time.sleep(1)
  if not stopped:raise RuntimeError('clean stop timeout; no files copied')
  say('STOPPED cleanly for cold backup')
  dest=make_archive(CFG,'manual' if manual else 'auto')
  success=True;say('BACKUP_OK '+dest.name+' bytes='+str(dest.stat().st_size))
 except Exception as e:
  say('ERROR '+repr(e));raise
 finally:
  if dest is not None:
   tmp=dest.with_name('.'+dest.name+'.part')
   if tmp.is_file():tmp.unlink()
  if own_hold(token):
   if stop_sent and not stopped:
    for _ in range(60):
     if not active() and not port_taken():break
     time.sleep(1)
   # Never override an explicit stop.sh issued by the user during maintenance.
   if not active() and not port_taken():
    (W/'exit-kind').write_text('backup-resume\n');say('RESUME server');run(['/bin/sh','start.sh'],check=True,timeout=30)
   else:
    H.unlink();say('Existing server still running; maintenance hold cleared')
 if success:
  rotate(D,CFG.keep)
  last.write_text(now+'\n');say('RETAINED '+', '.join(p.name for p in sorted_backups(D)))
def selftest():
 import tempfile
 with tempfile.TemporaryDirectory() as t:
  d=pathlib.Path(t)
  for i in range(5):
   f=d/('auto-2026122'+str(i)+'-040500.tar.gz');f.write_bytes(bytes([i]));f.with_name(f.name+'.sha256').write_text(digest(f)+'  '+f.name)
  assert len(rotate(d,3,True))==3 and len(sorted_backups(d))==5
  rotate(d,3)
  assert len(sorted_backups(d))==3
  newest=sorted_backups(d)[0];newest.write_bytes(b'bad')
  f=d/'auto-20261225-040500.tar.gz';f.write_bytes(b'new');f.with_name(f.name+'.sha256').write_text(digest(f)+' '+f.name)
  try:rotate(d,3);raise AssertionError('corrupt retained backup should block deletion')
  except ValueError as e:
   assert 'checksum failed' in str(e)
  assert len(sorted_backups(d))==4
  print('PASS retention, dry-run, checksum-failure protection')
if __name__=='__main__':
 p=argparse.ArgumentParser(description='Linux VMC cold live-backup adapter')
 p.add_argument('--root',type=pathlib.Path);p.add_argument('--config',type=pathlib.Path);p.add_argument('--manual',action='store_true');p.add_argument('--dry-run',action='store_true');p.add_argument('--rotate-now',action='store_true');p.add_argument('--self-test',action='store_true');a=p.parse_args()
 if a.self_test:selftest();sys.exit(0)
 if a.root is None and a.config is None:a.root=pathlib.Path(__file__).resolve().parent
 configure(a)
 signal.signal(signal.SIGTERM,interrupted)
 with (M/'backup.lock').open('a') as lock:
  try:fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
  except BlockingIOError:sys.exit(0)
  with backup_lock(D):
   if a.rotate_now:rotate(D,CFG.keep)
   elif a.dry_run:rotate(D,CFG.keep,dry=True);say('online='+str(status())+' hold='+str(H.exists()))
   else:daily(a.manual)
