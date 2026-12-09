# Voice control without Aerial

Answers Xiaomi's voice assistant for whatever player is on screen, using nothing but a shell
script. No app is involved, and Aerial does not have to be installed.

## When to use this

Aerial's own path goes through **Shizuku**: it binds a service that runs as shell (uid 2000), and
that service follows the assistant's log and sends the media key as binder calls, about a
millisecond each.

This script does the same work by starting `am` and `input` as separate processes instead,
120-200 ms apiece. The assistant begins speaking 130 ms after it writes the instruction, so the
cut lands late and you hear a few syllables of its "暂时不支持" before the reply. It works, and
it needs nothing installed.

Use it when:

- the TV has no Shizuku, or
- you want voice control independent of Aerial.

## Install

```sh
TV=192.168.31.212 ./install.sh          # push and start
TV=192.168.31.212 ./install.sh status   # is it running, and what has it done lately
TV=192.168.31.212 ./install.sh stop     # stop it
```

`install.sh` needs adb and a TV where ADB is on. It pushes one file and starts it with `setsid`,
so it outlives the adb session.

## What it answers

Saying these produces the matching action, whatever player is in front:

| Said | Log line | Done |
|---|---|---|
| 暂停 / 继续播放 | `PAUSE_PLAYING` / `RESUME_PLAYING` | media pause / play |
| 快进 / 快退 | `SEEK_TO_RELATIVE_POS` / `REWIND` | fast forward / rewind |
| 下一集 / 上一集 | `NEXT_EPISODE` / `PREVIOUS_EPISODE` | media next / previous |
| 第三集 | `INDEX, detail: \|index\|3` | broadcast to TVBox to jump to episode 3 |

Each is followed by a short reply spoken in the assistant's own voice, after its refusal has been
cut off: 已暂停, 下一集, 已快进, and so on.

## Why it has to be a shell

Android 13 sends every logd client that holds `READ_LOGS` to `LogcatManagerService`, and that
service approves only a client whose process state is TOP — an app is never TOP while you are
watching TVBox. A uid below `AID_APP_START` (10000) is exempt, and adb's shell is 2000. That is
the whole reason this is a script and not an app.

## It does not survive a reboot

A shell process cannot be started by an app, and that is exactly what lets it read the log. So a
reboot takes it away, and `install.sh` has to be run again. If the TV is only ever put to standby,
it stays.

To automate that, call this from whatever already brings the TV's ADB back after a reboot.
`tools/fallback-shell/install.sh` is idempotent, so calling it unconditionally is fine.

## Where the output goes

`/data/local/tmp/voice-shell.log` is both the stream the script reads and a readable record of
what was heard and done:

```
19:13:54 PAUSE_PLAYING (暂停) -> KEYCODE_MEDIA_PAUSE
19:14:02 INDEX 3 -> TVBox
```

Read it with:

```sh
adb shell cat /data/local/tmp/voice-shell.log
adb shell tail -f /data/local/tmp/voice-shell.log
```
