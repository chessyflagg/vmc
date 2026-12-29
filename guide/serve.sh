#!/bin/bash
# Existing BusyBox httpd, only the dedicated public directory, loopback.
set -euo pipefail
umask 077
cd "$(dirname "$(realpath "$0")")"
[[ "$(hostname)" = vmc-example-host && "$(id -un)" = ops ]] || exit 1
ROOT="$PWD"; PORT=18764
mkdir -p .runtime
exec 9>.runtime/service.lock
flock -w 5 9 || exit 1
health(){ [[ "$(curl -fsS --max-time 2 "http://127.0.0.1:$PORT/guide/health.txt" 2>/dev/null)" == wasteland-guide-v1 ]]; }
owned(){
 [[ -s .runtime/httpd.pid ]] || return 1
 pid=$(cat .runtime/httpd.pid)
 [[ "$pid" =~ ^[0-9]+$ ]] || return 1
 [[ -r /proc/"$pid"/cmdline ]] || return 1
 python3 - "$pid" "$ROOT/public" "$PORT" <<'PY'
import pathlib,sys
try:
 a=pathlib.Path('/proc',sys.argv[1],'cmdline').read_bytes().split(b'\0')
 expected=[b'/usr/bin/busybox',b'httpd',b'-f',b'-p',('127.0.0.1:'+sys.argv[3]).encode(),b'-h',sys.argv[2].encode(),b'-c',str(pathlib.Path(sys.argv[2]).parent/'httpd.conf').encode(),b'']
 assert a==expected
except (OSError,AssertionError):sys.exit(1)
PY
}
case "${1:-status}" in
  status) if owned && health; then echo "运行中：127.0.0.1:$PORT，PID $pid"; else echo '未运行或健康检查失败'; exit 1; fi;;
  stop) touch .runtime/hold; if owned; then kill -TERM "$pid"; fi; echo '已请求停止独立网页，保留手动停止标记';;
  start|ensure)
    if [[ "$1" = start ]]; then rm -f .runtime/hold; elif [[ -e .runtime/hold ]]; then exit 0; fi
    if owned && health; then exit 0; fi
    if [[ -n "$(ss -H -ltn "( sport = :$PORT )")" ]]; then echo '端口已被占用或健康失败，未终止未知进程' >&2; exit 1; fi
    test -s public/guide/health.txt
    nohup /usr/bin/busybox httpd -f -p "127.0.0.1:$PORT" -h "$ROOT/public" -c "$ROOT/httpd.conf" </dev/null >/dev/null 2>&1 8>&- 9>&- &
    pid=$!;printf '%s\n' "$pid" > .runtime/httpd.pid
    for i in 1 2 3 4 5; do if owned && health; then exit 0; fi; sleep 1; done
    echo '独立网页未通过健康检查' >&2; exit 1;;
  *) echo '用法：./serve.sh start|stop|ensure|status';exit 2;;
esac

