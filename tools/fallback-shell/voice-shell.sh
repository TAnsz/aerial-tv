#!/bin/sh
# Voice control for Xiaomi's assistant, done entirely by this script -- no app involved.
#
# This is the FALLBACK. Aerial's own path is Shizuku, which binds a service running as shell and
# therefore gets the same identity with a binder call instead of a process start (about 1 ms
# against 120-200 ms). Use this when Shizuku is not on the TV, or when you want voice control
# without depending on Aerial being installed at all.
#
# What it does on its own: follows the assistant's log, sends the media key, cuts the assistant
# off, answers in its voice, and hands episode numbers to TVBox.
#
# Why it has to run as shell (uid 2000): Android 13+ sends every logd client that holds READ_LOGS
# to LogcatManagerService (logd/LogReader.cpp, the AddPendingThread branch), and that service
# approves only a client whose process state is TOP. An app is never TOP while the viewer is
# watching TVBox, so `logcat` from an app returns nothing however it is granted. A uid below
# AID_APP_START (10000) is exempt instead, and adb's shell is 2000.
#
# The assistant resolves the sentence and logs the instruction it picked, already parsed -- there
# is no Chinese to interpret here:
#
#   handleOperate, opt: PAUSE_PLAYING, detail:
#   handleOperate, opt: NEXT_EPISODE, detail:
#   handleOperate, opt: SEEK_TO_RELATIVE_POS, detail: |relativePostionInMillis|20000
#   handleOperate, opt: INDEX, detail: |index|3
#
# Verified on a Redmi A Pro 75 2026 (MiTV-ASSU0, Android 14, HyperOS TV).
#
# Install:  ./install.sh          (see this directory)
# Stop:     adb shell "kill -9 \$(pgrep -f voice-shell.sh)"
#
# OUT is kept because the file also serves as a readable trace of what was heard and done; this
# script no longer needs anything to read it back.

OUT=/data/local/tmp/voice-shell.log
TAG=voice-shell.sh
PKG_TVBOX=com.github.tvbox.osc.jun
ASSISTANT=com.xiaomi.voicecontrol
VOICE_SERVICE=$ASSISTANT/.VoiceControlService
TTS_SERVICE=$ASSISTANT/.fullduplex.FullDuplexDebugService

# One reader at a time. pgrep rather than a pid file: setsid detaches these, so a stale pid is
# easy to write and hard to trust.
if pgrep -f "$TAG" > /dev/null 2>&1; then
    MINE=$$
    for p in $(pgrep -f "$TAG" 2>/dev/null); do
        [ "$p" != "$MINE" ] && { echo "already running (pid $p)"; exit 0; }
    done
fi

: > "$OUT"
chmod 666 "$OUT" 2>/dev/null

# One sentence can produce the same instruction twice in the same millisecond; two sentences said
# back to back are seconds apart, so anything inside this window with the same instruction is the
# same sentence. Without it one "下一集" would skip two episodes.
LAST_ACTION=""
LAST_AT=0
NOW_MS=0

now_ms() {
    # uptime's second field is hundredths of a second since boot.
    awk '{ printf "%d", $2 * 100 }' /proc/uptime
}

# Whether a player is actually showing: a paused player counts (the viewer is mid-film), a
# player that has gone away does not.
player_active() {
    dumpsys media_session 2>/dev/null | awk '
        /^ *package=/ { p = $0; sub(/.*package=/, "", p) }
        /PlaybackState \{state=/ {
            if (p == "'"$PKG_TVBOX"'" &&
                ($0 ~ /PLAYING\(/ || $0 ~ /PAUSED\(/ || $0 ~ /BUFFERING\(/)) found = 1
        }
        END { exit(found ? 0 : 1) }'
}

key_for() {
    case "$1" in
        PAUSE_PLAYING|STOP_PLAYING)        echo KEYCODE_MEDIA_PAUSE ;;
        RESUME_PLAYING)                    echo KEYCODE_MEDIA_PLAY ;;
        NEXT_EPISODE)                      echo KEYCODE_MEDIA_NEXT ;;
        PREVIOUS_EPISODE)                  echo KEYCODE_MEDIA_PREVIOUS ;;
        SEEK_TO_RELATIVE_POS|FAST_FORWARD|SEEK_TO_POSITION) echo KEYCODE_MEDIA_FAST_FORWARD ;;
        REWIND)                            echo KEYCODE_MEDIA_REWIND ;;
        *)                                 echo "" ;;
    esac
}


# Each `am` call is a shell wrapper round app_process and costs 120-150 ms to start on this TV
# (measured), so it is the number of calls, not the sleeps, that decides how fast the cut lands.
# Three STOPSPEAKING calls in a row took the better part of a second -- long enough for the
# assistant to finish the sentence it had already begun ("这次快说完才打断"). So there is one,
# it goes first, and the other two are started together behind it rather than queued: HIDE only
# takes the card down and can be late without hurting anything, and the reply only has to land
# before the assistant picks its sentence back up.
answer() {
    # The reply is picked inside the case rather than through a $(...) call: a subshell forked
    # just to read a word costs 40 ms here, and the cut has to land before the assistant's
    # sentence gets going.
    case "$1" in
        PAUSE_PLAYING)   reply="已暂停" ;;
        RESUME_PLAYING)  reply="继续播放" ;;
        NEXT_EPISODE)    reply="下一集" ;;
        PREVIOUS_EPISODE) reply="上一集" ;;
        SEEK_TO_RELATIVE_POS|FAST_FORWARD|SEEK_TO_POSITION) reply="已快进" ;;
        REWIND)          reply="已快退" ;;
        STOP_PLAYING)    reply="已停止" ;;
        INDEX)           reply="已切换" ;;
        *)               return 0 ;;
    esac
    # The stop first, then the other two together behind it: on this TV the parallel version was
    # measured to cut one syllable earlier than running them one after another, so they are not
    # racing for the audio stream as much as a serial order costs.
    am startservice -n "$VOICE_SERVICE" -a com.xiaomi.mitv.voice.STOPSPEAKING > /dev/null 2>&1
    am startservice -n "$TTS_SERVICE" -a com.xiaomi.voicecontrol.PLAY_TTS --es text "$reply" > /dev/null 2>&1 &
    am startservice -n "$VOICE_SERVICE" -a com.xiaomi.mitv.voice.HIDE_SEARCH_WINDOW > /dev/null 2>&1 &
}


# "第三集" resolves to opt: INDEX, a row to pick in a list rather than a playback command, so no
# media key can carry it. TVBox owns the list, so it is handed the number and decides.
select_episode() {
    am broadcast -a "$PKG_TVBOX.action.SELECT_EPISODE" -p "$PKG_TVBOX" --ei index "$1" > /dev/null 2>&1
}

handle() {
    line="$1"
    action=$(echo "$line" | sed -n 's/.*opt: \([A-Z_]*\).*/\1/p')
    [ -n "$action" ] || return 0

    now=$(now_ms)
    if [ "$action" = "$LAST_ACTION" ] && [ $((now - LAST_AT)) -lt 1500 ]; then
        return 0
    fi
    LAST_ACTION="$action"
    LAST_AT=$now

    if [ "$action" = "INDEX" ]; then
        index=$(echo "$line" | sed -n 's/.*|index|\([0-9]*\).*/\1/p')
        [ -n "$index" ] || return 0
        echo "$(date '+%H:%M:%S') INDEX $index -> TVBox" >> "$OUT.log"
        select_episode "$index"
        answer INDEX
        return 0
    fi

    key=$(key_for "$action")
    [ -n "$key" ] || return 0

    # Order matters, and it is the opposite of the obvious one. Each step here is a separate
    # process that costs 120-160 ms to start on this TV (measured: `am` 150, `input` 160, and a
    # `dumpsys` for the playing check rather more), while the assistant begins its sentence
    # 130 ms after it writes this line. So the cut goes first and the playing check comes after
    # it: the viewer hears the interruption stop early, and a key that turns out to have no
    # player to act on is the cheaper mistake of the two.
    answer "$action"

    if player_active; then
        input keyevent "$key"
        echo "$(date '+%H:%M:%S') $action -> $key" >> "$OUT.log"
    else
        echo "$(date '+%H:%M:%S') $action, nothing playing; no key" >> "$OUT.log"
    fi
}

# -T 1 starts at the newest line, so a backlog is never replayed. -s needs the tags exactly as
# logcat prints them, trailing '=' included, one per argument.
MAXLINES=400

while true; do
    /system/bin/logcat -T 1 -v time \
        -s '=vc=app=proc=:D' '=vc=nlp=stats=util=:D' '*:S' 2>/dev/null |
    while IFS= read -r line; do
        case "$line" in
            *"opt:"*) handle "$line" ;;
            *"query="*)
                # The answer was already spoken at the instruction, so this line only records
                # what the viewer actually said. It carries the words; the instruction line
                # does not.
                if echo "$line" | grep -q "statistics | report"; then
                    said=$(echo "$line" | sed -n 's/.*query=\([^,}]*\).*/\1/p')
                    [ -n "$said" ] && echo "$(date '+%H:%M:%S') heard ($said)" >> "$OUT.log"
                fi
                ;;
        esac
        echo "$line" >> "$OUT"
    done

    # logcat ended (logd restart, buffer reset): bring it back, and keep the file bounded.
    LINES=$(wc -l < "$OUT" 2>/dev/null || echo 0)
    if [ "$LINES" -gt "$MAXLINES" ]; then
        tail -n $((MAXLINES / 2)) "$OUT" > "$OUT.trim" 2>/dev/null &&
            chmod 666 "$OUT.trim" && mv "$OUT.trim" "$OUT"
    fi
    sleep 1
done
