#!/usr/bin/env bash
# 给 Aerial 授予 Shizuku 权限。重启后要做一次，因为 Shizuku 服务端会跟着重启。
#
# 用 `pm grant`，不用它的对话框。理由：那个对话框只在 Shizuku 自己认为需要问的时候才弹，
# 被拒绝过一次之后就不再出现，而电视上没有触摸屏，点它还得靠注入坐标，位置一变就点空。
# pm grant 写的是 Android 侧的同名权限，Shizuku 的 checkSelfPermission 读的就是它 ——
# 前提是先有 binder 连接（shizuku-up.sh 已经做过），否则调用会退回到「服务端没准备好」。
#
# 走不到弹窗也不影响功能：没有授权时 Aerial 退回读文件那条路，能工作，只是打断晚 200ms。

set -uo pipefail
TV="${TV:-192.168.31.212}"
case "$TV" in *:*) SERIAL="$TV" ;; *) SERIAL="$TV:5555" ;; esac
PKG="${PKG:-com.ts.launcher}"
PERM=moe.shizuku.manager.permission.API_V23

log() { printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*"; }

adb -s "$SERIAL" get-state >/dev/null 2>&1 || adb connect "$SERIAL" >/dev/null 2>&1
[ "$(adb -s "$SERIAL" get-state 2>/dev/null)" = device ] || { log "连不上 $SERIAL"; exit 1; }

granted() {
    adb -s "$SERIAL" shell "dumpsys package $PKG 2>/dev/null | grep '$PERM.*granted=true'" 2>/dev/null | grep -q granted=true
}

if granted; then
    log "已授权，跳过"
    exit 0
fi

# Shizuku 的服务端要先在跑，否则授权写进去也没人读。
if ! adb -s "$SERIAL" shell "ps -A -o NAME 2>/dev/null | grep -q shizuku_server" >/dev/null 2>&1; then
    log "Shizuku 服务端没在跑，先跑 shizuku-up.sh"
    exit 1
fi

adb -s "$SERIAL" shell pm grant "$PKG" "$PERM" 2>/dev/null
sleep 1

if granted; then
    log "已授权"
    exit 0
fi

# 写不进去说明包没装或权限名不对，值得说出来。
log "授权失败（$PKG 是否已装？权限 $PERM 是否存在？）"
exit 1
