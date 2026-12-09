#!/usr/bin/env bash
# Installs the fallback voice-control script: no app involved, everything in one shell process.
#
#   TV=192.168.31.212 ./install.sh          # install and start
#   TV=192.168.31.212 ./install.sh status   # is it running?
#   TV=192.168.31.212 ./install.sh stop     # stop it
#
# Use this when the TV has no Shizuku. Aerial's own path binds a Shizuku service that runs as
# shell, so each instruction costs a binder call; this one starts `am` and `input` processes
# instead, 120-200 ms apiece, which is late enough for the assistant to get a few syllables of
# its refusal out before the cut lands. It works either way, and it does not need Aerial at all.
#
# The reader cannot survive a reboot: a shell process cannot be started by an app, and that is
# exactly what makes it able to read the log. Re-run this afterwards. tools/voice-reader-up.sh in
# the main tools directory is the same thing for the Aerial variant.

set -uo pipefail
TV="${TV:-192.168.31.212}"
case "$TV" in *:*) SERIAL="$TV" ;; *) SERIAL="$TV:5555" ;; esac
HERE=$(cd "$(dirname "$0")" && pwd)
REMOTE=/data/local/tmp/voice-shell.sh

log() { printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*"; }

adb_open() {
    adb -s "$SERIAL" get-state >/dev/null 2>&1 || adb connect "$SERIAL" >/dev/null 2>&1
    [ "$(adb -s "$SERIAL" get-state 2>/dev/null)" = device ] || { log "连不上 $SERIAL"; exit 1; }
}

running() {
    adb -s "$SERIAL" shell "pgrep -f voice-shell.sh" >/dev/null 2>&1
}

case "${1:-install}" in
status)
    adb_open
    if running; then
        PID=$(adb -s "$SERIAL" shell "pgrep -f voice-shell.sh | head -1" | tr -d '\r')
        log "在运行 (pid $PID)"
        adb -s "$SERIAL" shell "tail -n 5 $REMOTE.log" 2>/dev/null | tr -d '\r'
    else
        log "没在运行"
        exit 1
    fi
    ;;
stop)
    adb_open
    adb -s "$SERIAL" shell "kill -9 \$(pgrep -f voice-shell.sh) 2>/dev/null; kill -9 \$(pgrep -f 'logcat.*=vc=app=proc=') 2>/dev/null" || true
    sleep 1
    if running; then log "停不掉"; exit 1; else log "已停止"; fi
    ;;
install)
    adb_open
    adb -s "$SERIAL" push "$HERE/voice-shell.sh" "$REMOTE" >/dev/null
    adb -s "$SERIAL" shell chmod 755 "$REMOTE"
    # setsid: otherwise it dies with this adb session, and voice control would only work while a
    # computer is attached.
    adb -s "$SERIAL" shell "setsid /system/bin/sh $REMOTE </dev/null >/dev/null 2>&1 &" || true
    sleep 2
    if running; then
        PID=$(adb -s "$SERIAL" shell "pgrep -f voice-shell.sh | head -1" | tr -d '\r')
        log "已启动 (pid $PID)"
        log "日志: $REMOTE.log"
        log "试一句「暂停」「下一集」「第三集」"
    else
        log "启动失败"
        exit 1
    fi
    ;;
*)
    sed -n '2,20p' "$0"
    exit 2
    ;;
esac
