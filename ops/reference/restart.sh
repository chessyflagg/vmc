#!/bin/bash
# Notify players, gracefully stop and restart the Wasteland server.
set -euo pipefail
umask 077
die(){ printf '%s\n' "$*" >&2; exit 1; }
usage(){ echo '用法：./restart.sh [15-600 秒] [维护说明]，默认 60 秒；运行前先脱离游戏控制台。'; }
case "${1:-}" in -h|--help) usage; exit 0;; esac
[[ $# -le 2 && "${1:-60}" =~ ^[1-9][0-9]{1,2}$ ]] || { usage; exit 2; }
seconds=${1:-60}
reason=${2:-例行维护，请提前回到安全位置。}
((seconds>=15 && seconds<=600)) || { usage; exit 2; }
[[ "$(hostname)" = vmc-example-host && "$(id -un)" = ops ]] || die '错误：非预期服务器或用户。'
cd /path/to/server-instance
mkdir -p .maintenance
exec 8>.maintenance/backup.lock
flock -n 8 || die '备份或其他维护正在进行，请稍后再试。'
tm(){ /usr/bin/tmux -L volcano-wasteland "$@"; }
running(){ tm has-session -t =wasteland 2>/dev/null; }
portopen(){ [[ -n "$(/usr/bin/ss -H -ltn '( sport = :25565 )')" ]]; }
healthy(){ running && python3 status.py >/dev/null 2>&1; }
safe_console(){
  running && [[ ! -e .watchdog/hold ]] || die '服务器未运行或被主动停机，取消重启。'
  local clients
  clients=$(tm list-clients -t wasteland -F '#{client_name}') || die '无法检查控制台。'
  [[ -z "$clients" ]] || die '有人连接控制台，请先 Ctrl+B D 脱离再执行。'
}
send(){
  local pane
  safe_console
  pane=$(tm list-panes -s -t wasteland -F '#{pane_id}')
  [[ "$pane" =~ ^%[0-9]+$ ]] || die '控制台窗格不唯一，停止操作。'
  tm send-keys -t "$pane" End C-u
  tm send-keys -t "$pane" -l "$1"
  tm send-keys -t "$pane" Enter
}
healthy || die '服务器状态不可确认；请先排查或使用 start.sh。'
safe_console
notice_active=0
finished=0
cleanup(){
  local rc=$?
  if ((notice_active && !finished)); then python3 guide/notice.py cancel || echo '警告：公告清理失败，状态有过期保护。' >&2; fi
  exit "$rc"
}
cancel(){
  echo "重启已取消；未执行停服。"
  send 'say 【维护通知】本次重启已取消。' || true
  exit 130
}
trap cleanup EXIT
trap cancel INT TERM
python3 guide/notice.py begin "$seconds" "$reason"
notice_active=1
echo "已进入维护倒计时：$seconds 秒。"
send "say 【维护通知】服务器将在 $seconds 秒后重启。$reason"
if ((seconds>15)); then
  sleep "$((seconds-15))"
  send 'say 【维护通知】还有 15 秒，服务器即将重启。'
fi
sleep 15
send 'save-all flush'
# stop.sh 再次执行正常保存并设置 hold；等待实际退出，不强制杀进程。
sleep 2
safe_console
trap - INT TERM
python3 guide/notice.py stopping || echo "警告：网页维护状态更新失败，仍执行已通知的正常维护。" >&2
./stop.sh
for ((i=0;i<120;i++)); do
  if ! running && ! portopen; then break; fi
  sleep 1
done
if running || portopen; then
  die '停服超时，未强行终止或重复启动。请检查日志和 hold 状态。'
fi
./start.sh
for ((i=0;i<120;i++)); do
  if healthy && grep -q 'Done (.*)! For help' logs/latest.log; then
    echo '重启完成，游戏状态协议及启动日志验证通过。'
    if python3 guide/notice.py finish; then finished=1; else echo '警告：维护公告恢复标记失败，游戏已正常启动。' >&2; fi
    python3 status.py
    exit 0
  fi
  sleep 1
done
die '启动尚未通过健康检查；请查看 logs/latest.log 或 watchdog 状态。'

