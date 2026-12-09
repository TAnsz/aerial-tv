#!/usr/bin/env bash
# voicebar.sh — 查看小爱浮窗的状态。
#
# 为什么只有"看"而没有"关"：试过了，关不掉。小爱的浮窗是 APPLICATION_OVERLAY 类型、标了
# NOT_TOUCHABLE 的窗口，只有它自己的进程能收起它。2026-12-08 在 MiTV-ASSU0 上逐一实测：
#
#   HIDE_SEARCH_WINDOW                      收到，浮窗不动
#   EXIT_FULL_DUPLEX                        收到，浮窗不动
#   com.xiaomi.voicecontrol.floatui 广播    被签名权限 XIAO_AI_BROADCAST 拦住，terminalCount=0
#   EXTERNAL_TEXT_STOP                      收到，浮窗不动
#   KEYCODE_BACK                            NOT_TOUCHABLE，窗口收不到按键
#
# 它自己会消失：从出现到不可见是 5 秒（实测两次，22:04:05 和 22:04:10）。所以不需要处理。
#
# 用法:
#   ./voicebar.sh            # 看状态
#   ./voicebar.sh watch      # 每秒打印一次，直到浮窗出现再消失
#   TV=192.168.31.212 ./voicebar.sh

set -uo pipefail
TV="${TV:-192.168.31.212}"
case "$TV" in *:*) SERIAL="$TV" ;; *) SERIAL="$TV:5555" ;; esac

adb -s "$SERIAL" get-state >/dev/null 2>&1 || adb connect "$SERIAL" >/dev/null 2>&1
if [ "$(adb -s "$SERIAL" get-state 2>/dev/null)" != "device" ]; then
  echo "连不上 $SERIAL"
  exit 1
fi

# 小爱有两个 APPLICATION_OVERLAY 窗口，id 固定但编号会变，所以按包名找，再看各自的可见性。
# mViewVisibility: 0x0 = 显示中, 0x4 = INVISIBLE, 0x8 = GONE。
state() {
  adb -s "$SERIAL" shell "dumpsys window windows 2>/dev/null" 2>/dev/null \
    | tr -d '\r' \
    | sed -n '/Window{[0-9a-f]* u0 com\.xiaomi\.voicecontrol}/,/mViewVisibility/p' \
    | grep -E 'Window\{|mViewVisibility'
}

visible() {
  state | grep -c 'mViewVisibility=0x0'
}

case "${1:-state}" in
  state)
    echo "--- 小爱浮窗 ---"
    if [ "$(visible)" -gt 0 ]; then
      echo "  显示中（会自己消失，约 5 秒）"
    else
      echo "  已隐藏"
    fi
    state | sed 's/^/  /'
    ;;
  watch)
    # 用来量"浮窗到底显示多久"。出现那一刻开始计，到不可见为止。
    echo "等待浮窗出现（Ctrl-C 退出）..."
    shown=0
    while :; do
      if [ "$(visible)" -gt 0 ]; then
        if [ "$shown" = 0 ]; then
          shown=1
          start=$(date +%s.%N)
          echo "$(date '+%H:%M:%S') 出现"
        fi
      else
        if [ "$shown" = 1 ]; then
          end=$(date +%s.%N)
          echo "$(date '+%H:%M:%S') 消失，显示时长 $(echo "$end - $start" | bc) 秒"
          shown=0
        fi
      fi
      sleep 0.3
    done
    ;;
  *) sed -n '2,25p' "${BASH_SOURCE[0]}"; exit 2 ;;
esac
