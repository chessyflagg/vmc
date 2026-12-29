#!/bin/sh
set -eu
umask 077
d="$HOME/app/minecraft/volcano-wasteland"
cd "$d"
test "$(hostname)" = vmc-example-host
mkdir -p .watchdog
exec 9>.start.lock
/usr/bin/flock -w 15 9
printf '%s\n' 'manual stop.sh' > .watchdog/hold
if /usr/bin/tmux -L volcano-wasteland has-session -t =wasteland 2>/dev/null; then
 p=$(/usr/bin/tmux -L volcano-wasteland list-panes -s -t wasteland -F '#{pane_id}')
 # Clear any unfinished JLine input before issuing the intentional stop.
 /usr/bin/tmux -L volcano-wasteland send-keys -t "$p" End C-u
 /usr/bin/tmux -L volcano-wasteland send-keys -t "$p" -l 'stop'
 /usr/bin/tmux -L volcano-wasteland send-keys -t "$p" Enter
 echo 'Stop requested; watchdog held until start.sh.'
else
 echo 'Already stopped; watchdog held until start.sh.'
fi
