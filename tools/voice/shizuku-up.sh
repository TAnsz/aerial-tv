#!/usr/bin/env bash
# shizuku-up.sh — 在电视上把 Shizuku 服务拉起来。
#
# 为什么需要这一脚本：Shizuku 的服务端要靠 adb shell 启动，每次电视重启后都得再来一次。
# 它本身不能开机自启（那是 root 才有的能力），所以要么手动，要么由 tv-adb-guard.sh 在
# ADB 恢复之后顺带调一下——后者让「重启后语音控制自动可用」成为可能。
#
# 用法:
#   ./shizuku-up.sh                    # 启动（已在跑则跳过）
#   ./shizuku-up.sh --force            # 重启服务
#   TV=192.168.31.212 ./shizuku-up.sh
#
# 退出码: 0 起来了 / 1 失败 / 2 电视上没装 Shizuku

set -uo pipefail

TV="${TV:-192.168.31.212}"
case "$TV" in *:*) SERIAL="$TV" ;; *) SERIAL="$TV:5555" ;; esac

log() { printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*"; }

adb -s "$SERIAL" get-state >/dev/null 2>&1 || adb connect "$SERIAL" >/dev/null 2>&1
if [ "$(adb -s "$SERIAL" get-state 2>/dev/null)" != "device" ]; then
    log "连不上 $SERIAL"
    exit 1
fi

# 没装就没什么可做的：这不是错误，只是这台电视用不到。
if ! adb -s "$SERIAL" shell pm path moe.shizuku.privileged.api >/dev/null 2>&1; then
    log "电视上没有 Shizuku，跳过"
    exit 2
fi

running() {
    adb -s "$SERIAL" shell "ps -A -o NAME 2>/dev/null | grep -q '^shizuku_server$'" >/dev/null 2>&1
}

# 进程在，不代表它还能用。
#
# 服务端的 service record 会卡死：日志里出现 "Starting process for service record ..."
# 之后再也没有下文，客户端 bind 永远等不到 binder。2026-12-08 在 MiTV-ASSU0 上遇到两次，
# 都是反复 force-stop Aerial 之后。此时 shizuku_server 进程好好地活着，旧判断会认为
# 一切正常并跳过，于是语音一直不可用，只能人工 --force。
#
# 健康不看进程，看它能不能干活：从 shell 起一个一次性的 user service，能起来就说明
# service record 这条链是通的。这一步要十几秒，只在「进程在、客户端却没拿到 binder」时做。
healthy() {
    # 有 voice 进程在跑，说明这条链是通的。
    local procs
    procs=$(adb -s "$SERIAL" shell "ps -A -o NAME | grep -c 'com.ts.launcher:voice'" 2>/dev/null | tr -d '\r')
    case "$procs" in ''|*[!0-9]*) procs=0 ;; esac
    [ "$procs" -gt 0 ] && return 0

    # 没有 voice 进程：可能只是没人用（Aerial 不在跑），也可能卡死了。
    #
    # 判据是 Aerial 自己的日志最后一条说了什么，不数总数：一次卡死之后总有留痕，数总数
    # 会让下一次检查永远判定为坏（实测 binding 32 次、ready 25 次，差的 7 次都是历史）。
    # 最后一条是 "binding the voice service" 且后面再没有 "ready"，才是这条链卡住了。
    local last
    last=$(adb -s "$SERIAL" shell "grep -E 'shizuku: (binding the voice service|ready|binding died|service disconnected)' /sdcard/Android/data/com.ts.launcher/files/aerial-diag.log 2>/dev/null | tail -1" 2>/dev/null | tr -d '\r')
    case "$last" in
        *"binding the voice service"*) return 1 ;;
        *) return 0 ;;
    esac
}

if [ "${1:-}" != "--force" ] && running; then
    if healthy; then
        log "Shizuku 已在运行，跳过"
        exit 0
    fi
    log "Shizuku 进程在但服务链卡住，重启服务端"
fi

# 硬编码路径会在 Shizuku 升级后失效：安装目录带随机后缀，每次更新都会变。从 pm path 取。
# base.apk lives in the app's directory, and lib/ is its sibling: take the dirname of the apk
# itself, not of the directory above it.
STARTER=$(adb -s "$SERIAL" shell 'APK=$(pm path moe.shizuku.privileged.api | sed "s/package://"); echo "$(dirname "$APK")/lib/arm/libshizuku.so"' 2>/dev/null | tr -d '\r')
if [ -z "$STARTER" ]; then
    log "找不到 libshizuku.so"
    exit 1
fi

log "启动 Shizuku: $STARTER"
OUT=$(adb -s "$SERIAL" shell "$STARTER" 2>&1 | tr -d '\r')
echo "$OUT" | while IFS= read -r line; do log "  $line"; done

# starter 只负责拉起，真正的服务是它 fork 出来的 shizuku_server；等它出现。
for _ in $(seq 1 20); do
    if running; then
        PID=$(adb -s "$SERIAL" shell "ps -A -o PID,NAME | grep shizuku_server | awk '{print \$1}'" 2>/dev/null | tr -d '\r')
        log "Shizuku 已启动 (pid $PID)"
        exit 0
    fi
    sleep 1
done

log "启动失败：shizuku_server 没有出现"
exit 1
