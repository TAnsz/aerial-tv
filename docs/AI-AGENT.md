# 给 AI agent 的说明

你被要求在一台小米电视上启用「小爱语音控制第三方播放器」。这份文档告诉你**做什么、按什么顺序、怎么判断成功**，以及**哪些方向是死的、不要重试**。

阅读顺序：本文 → `docs/VOICE-PITFALLS.md`（为什么某些路走不通）→ `README.md`（用户视角）。

---

## 先确认三件事

在动手之前必须确认，否则后面全部白做：

**前提：ADB 必须已经通。** 没通的话先看 [ADB-GUARD.md](ADB-GUARD.md) —— 小米固件每次重启都会关掉 ADB，这是整条链的起点。

```bash
# 0. ADB 通了吗
adb devices
# 期望: 192.168.31.212:5555  device
# 没有 → 看 docs/ADB-GUARD.md，用 6095 端口模拟按键开 ADB

# 1. 电视型号（决定日志格式是否匹配）
adb shell getprop ro.product.model
# 期望: MiTV-ASSU0 或其它小米机型
# 如果不是小米，停止 —— 日志格式不匹配，需要重新分析

# 2. Android 版本（决定是走 Shizuku 还是 shell 备用方案）
adb shell getprop ro.build.version.sdk
# >= 33 → 必须用 Shizuku（Android 13 起应用读不到日志）
# <= 32 → 可以用 tools/fallback-shell 的纯脚本方案

# 3. 播放器包名（决定是否支持 MediaSession）
adb shell dumpsys media_session | grep -E "packageName|state=PlaybackState"
```

第三条要看的是：有没有一个 session 处于 `PLAYING` 或 `PAUSED`，以及它声明的 `actions` 位掩码。TVBox 是 `895`，解出来是 `STOP|PAUSE|PLAY|REWIND|FAST_FORWARD|SKIP_PREV|SKIP_NEXT|SKIP_TO_PREV|SKIP_TO_NEXT`。

如果目标播放器没有 session，或者 session 的 `state` 永远是 `NONE`，**这个方案对它无效** —— 按键没有地方可去。先告诉用户这一点，不要继续。

---

## 安装步骤

### 步骤 1：装 Aerial

从 Releases 下载，或者自己构建。构建在 GitHub Actions 上，两种模式：

```bash
# 测试：只出一个包
gh workflow run build-ts-launcher.yml -f mode=test -f variant=standard

# 发包：standard + guard 都出
gh workflow run build-ts-launcher.yml -f mode=release
```

下载构建产物：

```bash
RUN=$(gh run list --limit 1 --json databaseId --jq '.[0].databaseId')
gh run download "$RUN" -D apk
adb install -r apk/app-standard-release.apk
```

本地编译只在需要调试 Gradle 配置时用，日常构建走 Actions —— 这台机器的内存不够，而且会拖慢电视的测试循环：

```bash
./gradlew assembleStandardRelease
adb install -r app/build/outputs/apk/standard/release/app-standard-release.apk
```

验证：

```bash
adb shell dumpsys package com.ts.launcher | grep versionName
```

**包名是 `com.ts.launcher`，不是 `app.orchard.tv`。** 这不是笔误 —— 小米固件只把「默认桌面」身份给它白名单里的包名，改 `applicationId` 才能替换 PatchWall。代码命名空间仍然是 `app.orchard.tv`。

如果你在代码里看到这两个名字并存，是对的。但**不要**把 `ComponentName` 之类的地方硬编码成 `app.orchard.tv` —— Shizuku 会因此抛 `SecurityException`，错误看起来像「Shizuku 不接受这个应用」，实际上是包名对不上。用 `context.packageName`。

### 步骤 2：装 Shizuku

Shizuku 是一个**单独的 APK**，用户需要自己从 [shizuku.rikka.app](https://shizuku.rikka.app/) 或 GitHub Releases 安装。

```bash
adb shell pm path moe.shizuku.privileged.api
# 没有输出 → 用户还没装，停下来让他们装
```

**不要尝试自动下载安装 Shizuku。** 这个项目的原则是只装 Aerial 自己。

### 步骤 3：启动 Shizuku 服务端

```bash
./tools/voice/shizuku-up.sh
```

这个脚本做的事：

1. 从 `pm path` 找到 APK 路径，取 `lib/arm/libshizuku.so`
2. 用 `adb shell` 执行它
3. 等 `shizuku_server` 进程出现

**为什么不能跳过**：Shizuku 的服务端需要 shell 权限才能启动，它自己做不到。每次电视重启都会丢。

验证：

```bash
adb shell "ps -A -o NAME | grep shizuku_server"
```

### 步骤 4：授权

```bash
./tools/voice/shizuku-grant.sh
```

本质是：

```bash
adb shell pm grant com.ts.launcher moe.shizuku.manager.permission.API_V23
```

**关键点**：

- 这是普通的 Android 权限，不需要 UI 交互
- **必须在步骤 3 之后** —— 服务端没有 binder 时授权不生效
- 不要尝试用授权弹窗。弹窗被拒绝过就不会再出现，而且电视没有触摸屏

验证：

```bash
adb shell dumpsys package com.ts.launcher | grep "API_V23: granted"
# 期望: moe.shizuku.manager.permission.API_V23: granted=true
```

### 步骤 5：重启 Aerial 让它绑定

```bash
adb shell am force-stop com.ts.launcher
adb shell am start -n com.ts.launcher/app.orchard.tv.MainActivity
```

**注意**：`force-stop` 会让 Shizuku 里的旧服务变成孤儿进程。偶尔（不是每次）会让 service record 卡死，见「故障处理」第 2 条。

### 步骤 6：验证服务已绑定

先确保诊断日志开着（**必须在进程启动前开**，否则启动日志会丢）：

```bash
adb shell am broadcast -a app.orchard.tv.CONFIG \
  -n com.ts.launcher/app.orchard.tv.guard.ConfigReceiver --ez diag true
adb shell am force-stop com.ts.launcher
adb shell am start -n com.ts.launcher/app.orchard.tv.MainActivity
```

等 10 秒，然后：

```bash
adb shell "grep shizuku /sdcard/Android/data/com.ts.launcher/files/aerial-diag.log | tail -5"
```

期望看到**最后一条是** `shizuku: ready`：

```
shizuku: binding the voice service
shizuku: binder received
shizuku: ready
```

如果是 `binding` 开头而没有 `ready`，见「故障处理」第 2 条。

### 步骤 7：端到端验证

**不要用真实语音测**（无法量化）。注入日志行：

```bash
adb shell 'log -t "=vc=cp=nlp=" "FAR_FIELD_callback | receive nlp instruction PlaybackController.Pause, multiIntention false"'
sleep 3
adb shell "grep -E 'cut at|through shizuku' /sdcard/Android/data/com.ts.launcher/files/aerial-diag.log | tail -3"
```

期望：

```
voice: cut at +9 ms
voice: PAUSE_PLAYING -> key 127 through shizuku (+XX ms)
```

**如果看到 `needs a playing session; nothing to drive`** —— 这是正确的：当前没有视频在播，所以不发键。先在播放器里放一个视频再测。

**判据**：

| 日志 | 含义 |
|---|---|
| `cut at +N ms`，N < 100 | ✅ 切断正常 |
| `-> key 127 through shizuku` | ✅ 按键发出 |
| `needs a playing session` | ✅ 会话检查生效（先播视频） |
| `needs Shizuku` | ❌ 步骤 3/4 没做对 |
| `poll failed` | ❌ 服务看不见日志，见故障处理第 1 条 |
| 什么都没有 | ❌ 服务没绑定，见第 2 条 |

---

## 故障处理

### 1. 服务活着但「瞎了」

**症状**：`shizuku: ready` 有过，但现在说什么都没反应；`/proc/<pid>/task` 里没有 `AerialVoiceRead` 线程，或者没有 `logcat` 子进程。

**诊断**：

```bash
V=$(adb shell "ps -A -o PID,NAME | grep 'ts.launcher:voice'" | awk '{print $1}' | head -1)
adb shell "ls /proc/$V/task | wc -l"        # 正常 14-16
adb shell "ps -A -o PID,PPID,NAME" | grep logcat
```

**这是本次修改已经修掉的问题**（`supervise()` 会重启 logcat）。如果还发生，说明装的是旧版本：

```bash
adb shell dumpsys package com.ts.launcher | grep lastUpdateTime
```

### 2. service record 卡死

**症状**：`logcat` 里 `Starting process for service record ...` 之后**没有任何后续**，voice 进程不存在，但 `shizuku_server` 好好活着。

**关键**：这是 `shizuku_server` 内部状态坏了，**不是**授权问题，也**不是** Aerial 问题。重装 Aerial、重新授权都没用。

**修法**：

```bash
./tools/voice/shizuku-up.sh --force    # 重启服务端
./tools/voice/shizuku-grant.sh         # 授权表跟着服务端重建，要重新授权
adb shell am force-stop com.ts.launcher
adb shell am start -n com.ts.launcher/app.orchard.tv.MainActivity
```

**`--force` 之外别无他法。** 不要试图 kill voice 进程、不要反复 force-stop Aerial（会加重）。

### 3. ADB 又没了（重启后）

**症状**：`adb devices` 空，或者连不上 5555。

**原因**：小米固件每次重启都关 ADB，这是设计如此，不是故障。

**修法**：

```bash
./tv-adb-guard.sh probe     # 确认 6095 在线
./tv-adb-guard.sh enable    # 走按键路径开 ADB
```

`enable` 会先试快路径（`startapp` 拉起设置），失败再走慢路径（纯按键）。两条都失败的话跑 `calibrate` 校准 —— 固件更新可能改了设置页的导航顺序。

**长期解法**：把 `tv-adb-guard.sh watch` 挂成 systemd 服务，之后重启全自动。

### 4. 一次语音发两个键 / 播报两次

**症状**：说一句「下一集」跳两集，或者听到两次「已暂停」。

**原因**（已修）：统计行 `statistics | report` 的 JSON 里引用了之前的日志行，同时匹配多个模式。

**确认**：

```bash
adb shell "grep -E 'cut at|through shizuku' /sdcard/Android/data/com.ts.launcher/files/aerial-diag.log | tail -6"
```

同一秒出现两条 `cut at` 就是这个问题。

### 5. 说完话跳回桌面

**原因**：按键在没有 MediaSession 的情况下发出。

**确认**：日志应该有 `voice: PAUSE_PLAYING -> com.github.tvbox.osc.jun`（带着目标包名）。如果只有 `-> key 127` 而没有包名，是旧版本。

### 6. 权限都对了，但什么都没发生

先确认最底层：**ADB 还通吗。**

```bash
# 0. ADB 通吗（重启后小米固件会关掉它，见 3.ADB 恢复）
adb devices
adb shell "settings get global adb_enabled"
# 期望: 1
```

`adb devices` 为空或者 `adb_enabled=0` → **整条链从起点就断了**，后面的检查都没有意义。去跑 `tv-adb-guard.sh enable`，看 [ADB-GUARD.md](ADB-GUARD.md)。

ADB 正常的话，按顺序查：

```bash
# a. 服务端在吗
adb shell "ps -A -o NAME | grep shizuku_server"

# b. 授权还在吗（重启后会丢）
adb shell dumpsys package com.ts.launcher | grep "API_V23: granted"

# c. Aerial 绑定成功了吗
adb shell "grep -E 'shizuku: (ready|binding)' /sdcard/Android/data/com.ts.launcher/files/aerial-diag.log | tail -2"

# d. 小爱的日志行还在吗（系统更新可能改了格式）
adb shell 'log -t "=vc=cp=nlp=" "FAR_FIELD_callback | receive nlp instruction PlaybackController.Pause, multiIntention false"'
sleep 1
adb shell "logcat -d -s '=vc=cp=nlp=' | tail -1"
```

**d 失败说明日志格式变了**，需要重新分析小爱的输出，改 `VoiceRemote.kt` 里的 `EARLY` 正则。

---

## 绝对不要做的事

这些方向都试过，是死的。重试只会浪费时间：

### ❌ 不要试图让 Aerial 自己读日志

Android 13+ 的 `LogcatManagerService` 只批准 `PROCESS_STATE_TOP`。Aerial 在看视频时不是 TOP。**给什么权限都没用。**

### ❌ 不要试图用授权弹窗

`RequestPermissionActivity` 只在 Shizuku 自己决定询问时出现，拒绝过就不再弹。电视没有触摸屏，注入坐标会在不同固件上失效。**用 `pm grant`。**

### ❌ 不要试图监听小爱的浮窗广播

`com.xiaomi.voicecontrol.floatui` 和 `ttsState` 都需要签名级权限 `XIAO_AI_BROADCAST`。应用拿不到除非同签名。

### ❌ 不要试图从外部关闭小爱的语音条

试过 `HIDE_SEARCH_WINDOW`、`EXIT_FULL_DUPLEX`、`EXTERNAL_TEXT_STOP`、`floatui` 广播、`KEYCODE_BACK`，**全部无效**。它是 `APPLICATION_OVERLAY`，只有小爱进程自己能收起。它 5 秒自己消失，不要管。

### ❌ 不要试图把小爱加进白名单

那条路（`aivse_allowed_*_app_list.json` 之类）走不通，不要找。

### ❌ 不要在主线程做 binder 调用

实测 +976 ms 加 ANR。这条路径上所有操作都该在 worker 线程。

### ❌ 不要相信「进程在 = 服务好」

见故障处理第 1、2 条。要验证的是**它还能不能干活**。

### ❌ 不要用 `logcat -t` 加 `-s`

这个组合在这台电视上返回 0 行。用 `-d` 全量或 `-T 1` 跟随。

---

## 代码结构（要改什么的时候）

```
VoiceRemote.kt          指令识别、去重、切断、发键、会话检查
  ├── EARLY 正则        小爱的指令行  "receive nlp instruction PlaybackController.Xxx"
  ├── OPT 正则          执行行        "handleOperate, opt: XXX"
  ├── actionFor()       指令名 → 内部动作名
  ├── keyFor()          动作名 → KeyCode
  ├── replyFor()        动作名 → 播报文字
  ├── target()          MediaSession 检查（别删它的调用！）
  └── cutFollowUp()     切断追问

VoiceShell.kt           以 shell 身份跑的服务
  ├── supervise()       logcat 死了就重启
  ├── follow()          跟随日志，只留有用的行
  ├── linesSince()      轮询接口（binder，~1ms）
  ├── stopSpeech()      切断（binder 到 ActivityManager，18ms）
  ├── mediaKey()        发键（binder 到 InputManager）
  ├── answer()          等 250ms 后播报
  └── reap()            10 分钟没人用就退出

ShizukuChannel.kt       绑定 + 授权 + 重绑
```

**改指令词表**：改 `EARLY` 和 `actionFor()`。前者是小爱的原话，后者映射到内部名。

**改播报内容**：改 `replyFor()`。

**改延迟**：`VoiceTuning`，可以 adb 在线改，不用重编。

**改触发时机**：`voice_trigger 0|1`。0 等小爱解析好的指令行（默认，不会切错）；1 自己读中文原文，早 84 ms。两者只影响「何时切断」，不影响「做什么」——按键永远由指令行发出，所以切换开关不会导致一次说话发两个键。

用户报告「偶尔漏出半个字」时，先让他们试 `voice_trigger 1`，别急着改代码。24 句样本里指令行的延迟范围是 47–228 ms，慢的那些就是漏字的原因。

---

## 模型相关的注意事项

- 这个电视是 **armeabi-v7a**，不是 arm64
- `minSdk = 24`（Shizuku 库要求的，不是随便定的）
- AIDL 需要 `buildFeatures { aidl = true }`（AGP 8 默认关闭）
- `VoiceShell` 和 `IVoiceShell` 必须有 keep 规则，Shizuku 用反射加载
- 改了 AIDL 之后**必须**改 `ShizukuChannel.SERVICE_VERSION`，否则旧进程的事务号会对不上

---

## 最后

如果用户报告「暂停失效了」，第一件事不是看代码，是看日志：

```bash
adb shell "grep -E 'shizuku|voice:' /sdcard/Android/data/com.ts.launcher/files/aerial-diag.log | tail -20"
```

**日志里没有 `cut at`，问题在服务绑定；有 `cut at` 但没有 `through shizuku`，问题在发键；两者都有但电视没反应，问题在播放器的 MediaSession。**

这三层的分界比任何猜测都快。
