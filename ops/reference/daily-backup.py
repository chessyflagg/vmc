#!/usr/bin/python3
import fcntl,hashlib,json,os,pathlib,re,shutil,signal,socket,subprocess,sys,time,tarfile
os.umask(0o077)
ROOT=pathlib.Path('/path/to/server-instance')
D=ROOT/'backups'; M=ROOT/'.maintenance'; W=ROOT/'.watchdog'; H=W/'hold'
HOST='vmc-example-host'
TMUX=['/usr/bin/tmux','-L','volcano-wasteland']
PAT=re.compile(r'^(?:pre-[a-zA-Z0-9\-]+|auto)-([0-9]{8}-[0-9]{6})\.tar\.gz$')
def stamp():return time.strftime('%Y%m%d-%H%M%S')
def say(msg):
 print(time.strftime('%Y-%m-%d %H:%M:%S'),msg,flush=True)
def run(args,**kwargs):return subprocess.run(args,cwd=ROOT,**kwargs)
def digest(path):
 h=hashlib.sha256()
 with path.open('rb') as f:
  for b in iter(lambda:f.read(1048576),b''):h.update(b)
 return h.hexdigest()
def sorted_backups(d):
 return sorted((p for p in d.iterdir() if p.is_file() and not p.is_symlink() and PAT.fullmatch(p.name)),key=lambda p:PAT.fullmatch(p.name)[1],reverse=True)
def verified(p):
 side=p.with_name(p.name+'.sha256')
 if not side.is_file() or side.is_symlink():return False
 try: return digest(p)==side.read_text().split()[0]
 except (OSError,IndexError):return False
def rotate(d,keep=2,dry=False):
 files=sorted_backups(d);keepfiles=files[:keep]
 if len(files)>keep:
  assert len(keepfiles)==keep and all(verified(p) for p in keepfiles),'retained backup checksum failed; no deletion'
  for f in files[keep:]:
   assert f.resolve().parent==d.resolve()
   say(('WOULD_REMOVE ' if dry else 'REMOVE ')+f.name+' '+str(f.stat().st_size))
   if not dry:
    f.unlink()
    s=f.with_name(f.name+'.sha256')
    if s.is_file() and not s.is_symlink():s.unlink()
 return keepfiles
def status():
 try:
  txt=run(['/usr/bin/python3','status.py'],capture_output=True,text=True,timeout=8,check=True).stdout.strip()
  n=json.loads(txt)['players']['online']
  return n if isinstance(n,int) and not isinstance(n,bool) and n>=0 else None
 except (ValueError,KeyError,TypeError,subprocess.SubprocessError,OSError):return None
def active():
 return run(TMUX+['has-session','-t','=wasteland'],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode==0
def console_attached():
 p=run(TMUX+['list-clients','-t','wasteland','-F','#{client_name}'],capture_output=True,text=True)
 return p.returncode!=0 or bool(p.stdout.strip())
def port_taken():
 return bool(run(['/usr/bin/ss','-H','-ltn','( sport = :25565 )'],capture_output=True,text=True,check=True).stdout.strip())
def send(text):
 p=run(TMUX+['list-panes','-s','-t','wasteland','-F','#{pane_id}'],capture_output=True,text=True,check=True).stdout.strip()
 assert re.fullmatch(r'%[0-9]+',p)
 run(TMUX+['send-keys','-t',p,'End','C-u'],check=True)
 run(TMUX+['send-keys','-t',p,'-l',text],check=True)
 run(TMUX+['send-keys','-t',p,'Enter'],check=True)
def own_hold(token):return H.exists() and H.read_text()==token
def interrupted(signum,frame):raise InterruptedError('backup interrupted')
def daily():
 now=time.strftime('%F')
 last=M/'last-backup-date'
 if last.exists() and last.read_text().strip()==now:say('SKIP completed today');return
 if H.exists():say('SKIP manual stop/maintenance');return
 if status()!=0 or not active():say('SKIP player online or server not reachable');return
 if console_attached():say('SKIP interactive console attached');return
 task=ROOT/'plugins/Chunky/tasks.log'
 if task.exists():
  lines=[l for l in task.read_text(errors='replace').splitlines() if 'world=' in l]
  if lines and '] started ' in lines[-1]:say('SKIP Chunky busy');return
 if shutil.disk_usage(ROOT).free<2*1024**3:say('SKIP disk below 2GiB; keep old backups');return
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
  dest=D/('auto-'+stamp()+'.tar.gz')
  tmp=dest.with_name('.'+dest.name+'.part')
  targets=['wasteland','plugins','data-storage','config','paper.jar','server.properties','bukkit.yml','spigot.yml','commands.yml','permissions.yml','ops.json','whitelist.json','banned-ips.json','banned-players.json','usercache.json','eula.txt','README.md','PLAYER-GUIDE-zh.html','TECHNOLOGY.md','MIGRATION-VERIFICATION.txt','UPGRADE-4186-VERIFICATION.txt','UPGRADE-TINKER-VERIFICATION.txt','bluemap/web/tech-zh.html','bluemap/web/guide-zh.html','status.py','start.sh','run-java.sh','stop.sh','restart.sh','watchdog.py','daily-backup.py','log-maintenance.sh','logrotate.conf','guide/content','guide/assets','guide/packs','guide/build.py','guide/game_data.py','guide/game_pages.py','guide/p3_pages.py','guide/skins','guide/refresh_status.py','guide/region_public_reader.py','guide/notice.py','guide/serve.sh','guide/tick.sh','guide/httpd.conf','guide/README.md','guide/VERIFICATION.txt']
  for f in ('upgrade-2641-stage/frost-delta.zip','upgrade-2641-stage/FrostPatch.java'):
   if (ROOT/f).is_file():targets.append(f)
  targets=[x for x in targets if (ROOT/x).exists()]
  assert all(x in targets for x in ('wasteland','plugins','data-storage','paper.jar','server.properties'))
  run(['/usr/bin/nice','-n','10','/usr/bin/ionice','-c3','/bin/tar','-I','gzip -1','-cf',str(tmp),*targets],check=True,timeout=240)
  with tarfile.open(tmp,'r|gz') as t:
   tops={m.name.split('/')[0] for m in t}
  assert {'wasteland','plugins','paper.jar','server.properties','data-storage'}<=tops
  sha=digest(tmp)
  os.replace(tmp,dest);dest.with_name(dest.name+'.sha256').write_text(sha+'  '+str(dest.relative_to(ROOT))+'\n')
  assert verified(dest)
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
  rotate(D)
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
  except AssertionError as e:
   assert 'checksum failed' in str(e)
  assert len(sorted_backups(d))==4
  print('PASS retention, dry-run, checksum-failure protection')
if __name__=='__main__':
 if '--self-test' in sys.argv:selftest();sys.exit(0)
 assert socket.gethostname()==HOST and pathlib.Path.cwd().resolve()==ROOT
 M.mkdir(mode=0o700,exist_ok=True)
 signal.signal(signal.SIGTERM,interrupted)
 with (M/'backup.lock').open('a') as lock:
  try:fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
  except BlockingIOError:sys.exit(0)
  if '--rotate-now' in sys.argv:rotate(D)
  elif '--dry-run' in sys.argv:
   rotate(D,dry=True);say('online='+str(status())+' hold='+str(H.exists()))
  else:daily()
