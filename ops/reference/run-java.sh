#!/bin/sh
set -u
umask 077
d="$HOME/app/minecraft/volcano-wasteland"
cd "$d" || exit 1
test "$(hostname)" = vmc-example-host || exit 1
mkdir -p .watchdog logs
date +%s > .watchdog/run-start
rm -f .watchdog/exit-kind
./jre/bin/java -Xms2G -Xmx6G -XX:+ExitOnOutOfMemoryError -Xlog:gc:file=logs/gc.log:time,uptime,level,tags:filecount=3,filesize=5M -jar paper.jar nogui
rc=$?
kind=crash
if [ "$rc" -eq 0 ] && /usr/bin/python3 -c 'import watchdog; import pathlib; assert watchdog.clean_shutdown(watchdog.read_log())'; then
 kind=clean
 if [ ! -e .watchdog/hold ]; then
  printf '%s\n' 'normal Minecraft stop' > .watchdog/hold
 fi
fi
printf '%s\n' "$kind" > .watchdog/exit-kind.tmp
mv .watchdog/exit-kind.tmp .watchdog/exit-kind
printf '%s rc=%s kind=%s\n' "$(date -Is)" "$rc" "$kind" >> .watchdog/java-exit.log
exit "$rc"
