#!/bin/sh
set -eu
umask 077
d="$HOME/app/minecraft/volcano-wasteland"
cd "$d"
test "$(hostname)" = vmc-example-host
test -s STAGED && test -s VARIANTS_READY
grep -qx 'eula=true' eula.txt
mkdir -p .watchdog
exec 9>.start.lock
/usr/bin/flock -n 9 || exit 0
if [ "${1:-}" = "--watchdog" ]; then
  test ! -e .watchdog/hold || exit 0
else
  rm -f .watchdog/hold
fi
/usr/bin/tmux -L volcano-wasteland has-session -t =wasteland 2>/dev/null && exit 0
if /usr/bin/ss -H -ltn '( sport = :25565 )' | /usr/bin/grep -q .; then
  printf '%s\n' 'Port 25565 already in use.' >&2; exit 1
fi
# Keep mouse scrollback and a bounded history for this dedicated tmux server.
printf '%s\n' 'set-option -g mouse on' 'set-option -g history-limit 10000' > "$d/.volcano-tmux.conf"
/usr/bin/tmux -L volcano-wasteland -f "$d/.volcano-tmux.conf" new-session -d -s wasteland -c "$d" 'exec /bin/sh ./run-java.sh' \
  \; pipe-pane -O -o -t wasteland:0.0 "exec /usr/bin/cat >> '$d/console.log'" 8>&- 9>&-
