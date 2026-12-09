<div align="center">

<img src="docs/brand/icon.png" width="96" alt="Aerial">

# Aerial · 小爱专版

**让小爱音箱/小爱语音控制第三方播放器。**

对着电视说「暂停」「继续播放」「下一集」「快进十分钟」「第三集」，画面立刻响应 —— 而不是小爱回一句「暂不支持该操作」。

基于 [Aerial](https://github.com/pengchujin/aerial-tv)（Android TV 桌面）修改，只加语音控制，桌面本身没有改动。<br>
已在 **Redmi A Pro 75 2026（MiTV-ASSU0 / Amlogic / Android 14 / HyperOS TV OS3.0.116.0）** 上验证。

**中文** · [踩过的坑](docs/VOICE-PITFALLS.md) · [ADB 守护](docs/ADB-GUARD.md) · [给 AI 的安装说明](docs/AI-AGENT.md) · [跟进上游](docs/UPSTREAM.md)

</div>

---

## 为什么包名是 com.ts.launcher

这个版本**改了 applicationId**，从 `app.orchard.tv` 改成 `com.ts.launcher`。

原因只有一个：**小米固件只把「桌面」这个身份给白名单里的包名**，`com.ts.launcher` 是 Redmi / 小米 HyperOS TV 认的那个（对应上游 issue #901）。不改包名，Aerial 装上去只是个普通应用，按主页键回到的还是 PatchWall，替换不了默认桌面。

**只改了 `applicationId`，代码命名空间保持 `app.orchard.tv` 不变。** 所以：

- 所有类、资源、preference 路径都没变
- 上游代码可以正常合入，不会有冲突
- 只有安装身份和系统看到的包名不同

```kotlin
android {
    namespace = "app.orchard.tv"        // 代码命名空间，不变
    defaultConfig {
        applicationId = "com.ts.launcher"  // 安装身份，改了
    }
}
```

**副作用**：和上游 Aerial 不能共存（包名不同，会装成两个应用），签名也必须和已装的那份一致才能覆盖升级。这个 fork 用自己的签名密钥。

---

## 这个版本解决什么

小米电视自带的小爱，只认自家播放器和少数白名单应用（爱奇艺、腾讯视频等）。用 TVBox、Kodi 或者别的第三方播放器时，你说「暂停」，小爱听得懂，但它找不到能执行的应用，于是：

```
=vc=app=proc=: handleOperate, opt: PAUSE_PLAYING, detail:
=vc=app=proc=: not hit app processor          ← 放弃
```

**它其实已经把你的话翻译成了播放指令**，只是没有应用去执行。这个版本做三件事：

1. **读出那条指令** —— 从系统日志里拿到小爱已经解析好的 `PAUSE_PLAYING` / `NEXT_EPISODE` 等
2. **发给正在播放的应用** —— 通过媒体按键发给当前的 MediaSession，也就是你正在看的那个播放器
3. **抢在小爱开口前切断** —— 小爱的声音会被截断，换成一句短的「已暂停」

实测：从小爱宣布指令到声音被切断 **9–60 ms**，它在第一个字之前就没声了。

---

## 效果

| 说 | 小爱原本的反应 | 这个版本 |
|---|---|---|
| 「暂停」 | 「暂不支持该操作」 | 画面暂停，听到「已暂停」 |
| 「继续播放」 | 追问「请问你想播放什么？」 | 继续播放，听到「继续播放」 |
| 「下一集」 | 无反应 | 下一集，听到「下一集」 |
| 「上一集」 | 无反应 | 上一集，听到「上一集」 |
| 「快进十分钟」 | 无反应 | 快进，听到「已快进」 |
| 「第三集」 | 无反应 | 跳到第 3 集，听到「已切换」 |

小爱的追问也会被切断 —— 它问「请问你想播放什么？」，说到一半就停。

---

## 需要什么

### 1. 一台小米电视（Android 9 以上）

日志格式是小米定制的，其他厂商（TCL、创维、索尼）不做保证。已在 MiTV-ASSU0 验证。

### 2. Shizuku

**必须装。** 没有它这个功能完全不工作。

原因：Android 13 起，**任何普通应用都读不到别的应用的日志**，无论给什么权限。`logd` 会把持有 `READ_LOGS` 的进程交给 `LogcatManagerService`，后者只批准处于 `PROCESS_STATE_TOP` 状态的进程 —— 而 Aerial 在你用 TVBox 时永远不在前台。uid 低于 10000 的进程是例外，Shizuku 起的服务正好是 uid 2000。

从 [Shizuku 官网](https://shizuku.rikka.app/) 或 GitHub Releases 装 APK，然后用下面的脚本启用。

### 3. Android 调试（而且得能一直开着）

电视要开 ADB，并且和你的电脑在同一个局域网。

**这里有个问题**：小米固件**每次重启都会关掉 ADB** —— 重启后 `global adb_enabled` 被清成 `0`，adbd 不再监听 5555。而 Shizuku 只能由 `adb shell` 启动。

也就是说：**ADB 是整条链的起点。没有 ADB 就没有 Shizuku，没有 Shizuku 就没有语音控制。** 每次重启都得重新开 ADB，除非用守护脚本自动处理。

详见 [ADB 守护与自动开启](docs/ADB-GUARD.md)。它的原理是用 **6095 端口的 MiTV Assistant**（始终在线、不需要 token）模拟人按遥控器，一路走到设置里把 ADB 打开：

```bash
# 注入遥控按键
curl "http://192.168.31.212:6095/controller?action=keyevent&keycode=down"
```

设置页里的路径是固定的：`账号与安全`（down × 7 + enter）→ `ADB调试`（down × 2）→ 确认框（right + enter）。

守护脚本 `tv-adb-guard.sh watch` 会：

- 用 `/proc/stat` 的 `btime` 判断电视是否重启（待机唤醒不会误判）
- 重启后先等 180 秒，让 Aerial 自己开 ADB（比按键快，也不切画面）
- 超时才兜底走 6095 按键路径
- ADB 通了之后启动 Shizuku、补授权

**全程不需要人碰遥控器。**

### 4. 一个支持 MediaSession 的播放器

TVBox 已验证（这个版本同时改了 TVBox，加了「第三集」的选集支持）。播放器需要正确上报 `PlaybackState`，并声明它支持哪些动作 —— TVBox 声明的是 `STOP|PAUSE|PLAY|REWIND|FAST_FORWARD|SKIP_PREV|SKIP_NEXT|SKIP_TO_PREV|SKIP_TO_NEXT`。

---

## 安装

### 从源码构建

这个 fork 的构建在 GitHub Actions 上跑，有两种模式：

```bash
# 测试：只出一个包（默认）
gh workflow run build-ts-launcher.yml -f mode=test -f variant=standard

# 发包：所有 flavor 都出（standard + guard）
gh workflow run build-ts-launcher.yml -f mode=release
```

`test` 是干活时用的——装上去听听切断落没落对，改一行再来。多构建一个 flavor 要多一分钟，而那个包没人会装。

`release` 一次出全，不会因为忘了按第二次而漏掉一个 flavor。签名改成直接调 `apksigner` 循环处理每个包，因为原来的 action 只报一个 `signedReleaseFile`，release 模式下会悄悄漏掉一个。

产物：`test` 模式是 `aerial-ts-launcher-standard`（或 `-guard`），`release` 模式是 `aerial-ts-launcher-all`，里面两个 APK：

| 文件 | 包名 | 版本 | 说明 |
|---|---|---|---|
| `app-standard-release.apk` | `com.ts.launcher` | 2.24 | 带桌面身份，替换 PatchWall |
| `app-guard-release.apk` | `com.ts.launcher` | 2.24-guard | 守护版，详见 `docs/HANDOFF.md` |

`lite` 模块不在里面：那是 Android 4.x 用的独立应用（`app.orchard.tv.lite`），不属于这个 fork。

### 快速安装

```bash
git clone https://github.com/TAnsz/aerial-tv
cd aerial-tv

TV=192.168.31.212 ./tools/install.sh        # 装 Aerial
TV=192.168.31.212 ./tools/voice/shizuku-up.sh    # 起 Shizuku 服务端
TV=192.168.31.212 ./tools/voice/shizuku-grant.sh # 授权
```

然后在 TVBox 里放一个视频，说「暂停」试试。

### 分步说明

<details>
<summary><b>1. 装 Aerial</b></summary>

从 [Releases](https://github.com/TAnsz/aerial-tv/releases) 下载最新的 APK，或者本地编译：

```bash
./gradlew assembleStandardRelease
adb install -r app/build/outputs/apk/standard/release/app-standard-release.apk
```

</details>

<details>
<summary><b>2. 启用 Shizuku</b></summary>

Shizuku 的服务端只能由 `adb shell` 启动，**每次电视重启都要重新启动** —— 它没有开机自启的能力，那是 root 才有的。

```bash
./tools/voice/shizuku-up.sh
# 输出: Shizuku 已启动 (pid 12345)
```

装完 Shizuku APK 后第一次运行，可能需要在 Shizuku 应用里点一次「通过 ADB 启动」，或者直接跑上面的脚本。

</details>

<details>
<summary><b>3. 授权给 Aerial</b></summary>

```bash
./tools/voice/shizuku-grant.sh
```

这一步用的是普通的 `pm grant`，**不是 Shizuku 的授权弹窗**：

```bash
adb shell pm grant com.ts.launcher moe.shizuku.manager.permission.API_V23
```

为什么：Shizuku 读的就是这个同名的 Android 权限。弹窗（`RequestPermissionActivity`）只在 Shizuku 自己认为需要问的时候才出现，被拒绝过就不再弹；而这台电视没有触摸屏，点它要注入坐标，位置一变就点空。

**顺序很重要** —— 必须先 `shizuku-up.sh` 再 `shizuku-grant.sh`。服务端没有 binder 时授权不会生效。

</details>

<details>
<summary><b>4. 确认工作</b></summary>

```bash
adb shell "grep -E 'shizuku' /sdcard/Android/data/com.ts.launcher/files/aerial-diag.log | tail -3"
```

应该看到：

```
shizuku: binding the voice service
shizuku: binder received
shizuku: ready
```

有 `ready` 就说明通了。然后放个视频，说「暂停」。

</details>

---

## 重启之后

电视重启会带走两样东西，而且**顺序不能乱**：

```
重启
 ├─ 1. ADB 被关掉          ← 小米固件行为，每次都这样
 ├─ 2. Shizuku 没了         ← 它靠 adb shell 启动
 └─ 3. 授权也没了           ← 授权表跟着 Shizuku 服务端一起重建
```

所以恢复也是三步，缺一步都不行：

```bash
# 1. 开 ADB（如果守护脚本没在跑）
./tv-adb-guard.sh enable

# 2. 启动 Shizuku 服务端
./tools/voice/shizuku-up.sh

# 3. 补授权（顺序不能和 2 对调）
./tools/voice/shizuku-grant.sh
```

**为什么顺序重要**：第 3 步的 `pm grant` 需要 Shizuku 服务端已经有 binder。先授权后启动，授权不会生效，而且没有任何报错。

### 自动处理

把 `tv-adb-guard.sh` 挂成常驻服务（配置见 [ADB 守护](docs/ADB-GUARD.md)），三步全自动：

| 它做什么 | 怎么判断的 |
|---|---|
| 检测电视重启 | `/proc/stat` 的 `btime` 变了（待机唤醒不会变） |
| 开 ADB | 先等 Aerial 自己开 180 秒，超时才走 6095 按键路径 |
| 起 Shizuku | `shizuku-up.sh`，含健康检查 |
| 补授权 | `shizuku-grant.sh` |
| 每 10 分钟再查一次 | 服务进程在，不代表它还能用 |

---

## 调参

三个参数可以在线调，不用重新打包：

```bash
# 切断小爱后，等多久再说「已暂停」（默认 250 ms）
adb shell am broadcast -a app.orchard.tv.CONFIG -n com.ts.launcher/app.orchard.tv.guard.ConfigReceiver --ei voice_reply_delay 250

# 轮询日志的间隔（默认 50 ms）
adb shell am broadcast -a app.orchard.tv.CONFIG -n com.ts.launcher/app.orchard.tv.guard.ConfigReceiver --ei voice_poll_ms 50

# 用哪一行触发切断：0 = 指令行（默认，稳妥），1 = 中文原文（早 84 ms）
adb shell am broadcast -a app.orchard.tv.CONFIG -n com.ts.launcher/app.orchard.tv.guard.ConfigReceiver --ei voice_trigger 1
```

`voice_reply_delay` 不能太小：小爱的主播流要先结束并释放音频，另一个声音才进得来。测过 3 ms 会完全没声，250 ms 稳定。

### voice_trigger 怎么选

一句话在小爱的日志里会写三行，实测 24 句对话的间隔（以第一行为 0）：

| 日志行 | 相对时间 | 内容 |
|---|---|---|
| `startCollect, query:暂停` | **+0 ms** | 中文原文 |
| `receive nlp instruction PlaybackController.Pause` | +84 ms（47–228） | 小爱解析出的指令 |
| `handleOperate, opt: PAUSE_PLAYING` | +138 ms | 开始执行 |
| 小爱开口说话 | +172 ms | —— |

**`voice_trigger 0`（默认）** 等指令行。慢的时候指令行要 228 ms 才到，那时小爱已经开口了，能漏出半个字。但它**不会切错**——小爱已经帮你解析好了。

**`voice_trigger 1`** 自己读中文，早 84 ms，最坏情况也能压住。代价是要自己解析，说「暂停一下我想想」这种话会被误切，然后什么都不做。

两者都**只影响「什么时候切断」**，不影响「做什么」——按键永远由指令行决定，所以不会出现一次说话发两个键。

先试 0，觉得漏字再换 1。

---

## 已知限制

| 限制 | 原因 | 能不能解 |
|---|---|---|
| **语音条会留 5 秒** | 小爱的浮窗是 `APPLICATION_OVERLAY` + `NOT_TOUCHABLE`，只有它自己的进程能收起 | ❌ 从外部关不掉，5 秒自己消失 |
| **「继续播放」小爱会追问** | 它认为没东西可继续（`CONDITION_NOT_SATISFIED`），会开新一轮对话 | ⚠️ 追问已被切断，但追问本身会发生 |
| **其他厂商电视未验证** | 日志格式是小米定制的 | ❌ 需要各自适配 |
| **播放器要支持 MediaSession** | 按键走 MediaSession 路由 | ❌ 不支持的应用收不到 |

---

## 目录

| 路径 | 内容 |
|---|---|
| `app/src/main/java/app/orchard/tv/system/VoiceRemote.kt` | 读指令、发按键、切断小爱 |
| `app/src/main/java/app/orchard/tv/shizuku/VoiceShell.kt` | 以 shell 身份跑的服务，读日志 + 发按键 + 切断 |
| `app/src/main/java/app/orchard/tv/shizuku/ShizukuChannel.kt` | 绑定 Shizuku 服务，处理授权 |
| `app/src/main/aidl/.../IVoiceShell.aidl` | 上面两者的接口 |
| `tools/voice/shizuku-up.sh` | 启动 Shizuku 服务端（带健康检查） |
| `tools/voice/shizuku-grant.sh` | `pm grant` 授权 |
| `tools/voice/voicebar.sh` | 看小爱浮窗状态 |
| `tools/fallback-shell/` | 不用 Shizuku 的备用方案（纯脚本） |
| `docs/VOICE-PITFALLS.md` | 踩过的坑和弯路 |
| `docs/ADB-GUARD.md` | ADB 守护、重启后自动恢复 |
| `docs/UPSTREAM.md` | 怎么合并上游新版本 |
| `docs/AI-AGENT.md` | 给 AI agent 的安装说明 |

---

## 许可证

MIT，和上游 Aerial 一致。
