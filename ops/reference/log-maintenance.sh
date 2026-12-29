#!/bin/sh
set -eu
umask 077
cd "$HOME/app/minecraft/volcano-wasteland"
test "$(hostname)" = vmc-example-host
mkdir -p .maintenance
/usr/sbin/logrotate -s .maintenance/logrotate.state logrotate.conf
/usr/bin/python3 - <<'PY'
import pathlib,re,time
d=pathlib.Path('logs')
a=sorted((p for p in d.iterdir() if p.is_file() and not p.is_symlink() and re.fullmatch(r'\d{4}-\d{2}-\d{2}-\d+\.log\.gz',p.name)),key=lambda p:p.stat().st_mtime,reverse=True)
for i,p in enumerate(a):
 if i>=20 or time.time()-p.stat().st_mtime>14*86400:
  print('prune archived Paper log',p.name);p.unlink()
PY
