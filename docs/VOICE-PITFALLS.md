# 踩过的坑

这份文档记的是**弯路**，不是结论。结论在 README，这里是「为什么走了这条路、哪条路是死的、花了多久才认出来」。

写它的原因：这件事里有十七个坑，每一个看上去都像「参数写错了」，实际上底层规则完全不同。不知道这一点就会反复重试同一个方向。

设备：Redmi A Pro 75 2026，`MiTV-ASSU0`，Amlogic，Android 14（SDK 34），HyperOS TV `OS3.0.116.0.USSAATV`。

---

## 一、应用读不到日志 —— 这不是权限问题

**症状**：Aerial 拿到 `READ_LOGS` 权限，`Runtime.exec("logcat")` 能跑，子进程正常退出，输出永远 0 行。

**试过的错方向**（每个都花了几轮）：

| 尝试 | 结果 |
|---|---|
| 给 `READ_LOGS` 权限 | 无效 |
| 用 `su` | 电视没有 root |
| SELinux 相关调整 | 不是原因 |
| `logcat -d` 换 `logcat -t` | 无效 |
| 换 `-s` 过滤参数 | 无效 |
| `-T` 和 `-s` 组合 | **在 Aerial 里** 0 行，在 adb shell 里正常 |

**真实原因**（`logd/LogReader.cpp` 约 253 行）：

Android 13 起，logd 把**所有**持有 `READ_LOGS` 的客户端交给 `LogcatManagerService` 审批。它只批准 `PROCESS_STATE_TOP` 的进程，其余一律拒绝。Aerial 在看 TVBox 时永远不是 TOP。

唯一的例外：**uid 低于 `AID_APP_START`（10000）的进程直接放行**。

- Aerial 是 uid 10081 → 永远读不到
- adb shell 是 uid 2000 → 能读

这就是为什么「在 adb shell 里测什么都正常，写进应用就不行」。这个差异让我在错误方向上花了很久。

**结论**：读日志必须在一个 uid 2000 的进程里做。要么 Shizuku 起的服务，要么 adb 起的脚本。

---

## 二、`logcat -t` 和 `-s` 同时用是坏的

**症状**：`logcat -d -t 200 -s '=vc=app=proc=:D'` 返回 0 行，去掉 `-t` 就正常。

这条坑单独说，因为它看起来完全像是「我的过滤写错了」。实测了两次才确认是组合本身的问题。

**结论**：用 `-d` 全量（2200 ms，慢）或者 `-T 1 -s`（跟随，快）。不要 `-t` + `-s`。

---

## 三、小爱的三个"唤醒广播"，只有一个能用

**症状**：想监听小爱浮窗出现，试了几个广播都收不到。

| 广播 | 结果 |
|---|---|
| `com.xiaomi.voicecontrol.floatui` | ❌ 被 `XIAO_AI_BROADCAST` 签名权限拦住 |
| `com.xiaomi.voicecontrol.ttsState` | ❌ 同上 |
| `com.xiaomi.mitv.player.control` | ✅ **能收到**（无权限） |

前两个的权限是**签名级**的，应用拿不到，除非和小爱同一个签名。这不是配置问题，是设计如此。

第三个能收到，但它**不是命令**。日志显示每句话都会成对出现：

```
operate=pause; cause=voicecontrol     ← 麦克风开
operate=resume; cause=voicecontrol    ← 麦克风关
```

它只是「语音条出现了 / 消失了」的信号，**不携带任何指令**。我曾一度以为 `operate=pause` 就是「暂停」，结果每说一句话电视都会暂停一下。

**结论**：这个广播只用来触发轮询，不能当指令用。

---

## 四、指令在第几行 —— 差了 71 ms

**症状**：切断总是慢半拍，小爱能说出三四个字。

一开始读的是这行：

```
=vc=app=proc=: handleOperate, opt: PAUSE_PLAYING, detail:
```

看似正确。但时序测出来是这样：

```
20:24:14.778  =vc=cp=nlp=   receive nlp instruction PlaybackController.Pause   ← 最早
20:24:14.826  =vc=cp=tts=   onPcmData: 0 94                                   ← 出声
20:24:14.849  =vc=app=proc= handleOperate, opt: PAUSE_PLAYING                  ← 我在读这行
```

`handleOperate` 比出声**晚 23 ms**。50 ms 轮询 + 两个进程启动，永远追不上。

换成 `=vc=cp=nlp=` 那行，它比出声**早 48 ms**。加上 binder 化的操作，切断降到 9–60 ms。

**教训**：这个系统里同一件事有多个日志行，找**最早**的那个。晚的都在另一个之后。

---

## 五、统计行会把旧日志原样引一遍

**症状**：说一次「暂停」，听到两次「已暂停」，第一次没说完就被第二次打断。

**原因**：`statistics | report` 那行的 JSON 里，`msg` 数组**逐字引用**了之前的日志行：

```json
{"msg":["=vc=aam=, opt: PAUSE_PLAYING, detail: ",
        "=vc=app=proc=:handleOperate|top{...}",
        "=vc=audio=proc=:audio state[CONDITION_NOT_SATISFIED]"]}
```

所以它同时匹配 `app=proc=` 和 `opt:` —— 被当成第二条指令处理了一遍。

**去重窗口拦不住**：早行和晚行相差 136 ms（能拦住），统计行相差 1706 ms（超出 1500 ms 窗口）。

**结论**：统计行必须最先匹配，且只取 `query=` 字段，绝不作为指令来源。

---

## 六、主线程做 binder → 976 ms 和 ANR

**症状**：按键延迟跳到 +976 ms，同时 Aerial 出现 ANR。

**原因**：`handler.post { send(action) }` 把整个 `send` 扔到主线程。里面是 binder 调用（`ShizukuChannel.shell()` 还要再一轮），而 `mediaKey` 启动进程。主线程被绘画占着，这些都排不上。

**结论**：这条路径上**没有一个操作**该在主线程。轮询线程读日志，指令交给 worker，切断和按键各一个线程。

---

## 七、Shizuku 的授权：弹窗是死的，`pm grant` 是活的

**症状**：`Shizuku.requestPermission()` 调了，永远没反应，日志里没有任何弹窗记录。

**走过的弯路**：

1. 以为是调用线程不对 → 移到主线程，还是没有
2. 以为要 `addRequestPermissionResultListener` → 加了，还是没有
3. 以为 Shizuku 不接受这个 app → 换 `ComponentName(context.packageName, ...)`（原来是硬编码 `app.orchard.tv`，真实 applicationId 是 `com.ts.launcher`，每次都 `SecurityException`）

**真相**：Shizuku 读的就是一个**普通的 Android 权限**：

```bash
adb shell pm grant com.ts.launcher moe.shizuku.manager.permission.API_V23
```

弹窗（`RequestPermissionActivity`）只在 Shizuku 自己认为需要问时才出现，**被拒绝过就不再弹**。而且这台电视没有触摸屏，点弹窗要注入坐标，位置一变就点空。

**前提**：`shizuku_server` 必须已经在跑。顺序错了授权不生效。

---

## 八、Aerial 自己切断不了小爱

**症状**：Aerial 直接 `startService` 到小爱的服务，返回 null，小爱继续说话。

**A/B 验证**：

| 谁发的 | 结果 |
|---|---|
| shell（uid 2000）| ✅ 有声 |
| Aerial（uid 10081）| ❌ 无声，`startService -> returned null` |

**结论**：这和读日志是同一个根源 —— uid 不够。必须走 Shizuku。

---

## 九、绑定的服务会「活着但瞎了」

**症状**：某天开始，说什么都没反应。日志里只有唤醒广播，一条动作都没有。

**原因**：`VoiceShell` 里的 logcat 线程，`forEachLine` 在流关闭时**正常返回**（不抛异常），线程就结束了。进程还在，binder 还在，`linesSince()` 永远返回空字符串 —— 和「电视很安静」完全无法区分。

在电视上找到 **6 个** 这样的进程，全都没有 logcat 子进程，全都返回空。

**根因**：每次 `bindUserService` 新建一个进程，旧的**不退出**。`daemon(false)` 在这台电视上没生效。

**修法**（三层）：

1. 服务内部用 `supervise()` 循环，logcat 死了就重启
2. `healthy()` 让外部能问「你还看得见吗」
3. 10 分钟没人调用就自己 `exit`，不再累积

---

## 十、Shizuku 的 service record 会卡死

**症状**：`starting service...` 之后再也没有下文，客户端 bind 永远等不到 binder。

**关键**：`shizuku_server` 进程**好好地活着**。旧判断只看进程在不在，于是认为一切正常并跳过。

**触发**：反复 `am force-stop com.ts.launcher` 之后，遇到过两次。**不需要重启也会发生**。

**修法**：

- `shizuku-up.sh` 不再只看进程，改为检查「Aerial 日志最后一条是不是 `binding` 而没有 `ready`」
- `tv-adb-guard.sh` 每 10 分钟查一次，而不是只在重启后查

**判断依据的坑**：一开始想用「binding 计数 > ready 计数」，但历史失败会累积 —— 实测 32 vs 25，差的 7 次全是历史，会导致永远判定为坏。必须看**最后一条**。

---

## 十一、`force-stop` 杀不掉 Shizuku 的服务进程

**症状**：`am force-stop com.ts.launcher` 之后，`com.ts.launcher:voice` 还在，而且**又新建了一个**。

这是第十条的成因。Shizuku 的 user service 是它自己 fork 的，独立的进程生命周期，不受 Aerial 的 force-stop 影响。

---

## 十二、媒体按键没有会话时会把桌面切走

**症状**：装完之后经常「跳回首页」。

**原因**：`target()` 这个函数专门用来判断「有没有正在播放的会话」，但在重构时（把 shell fallback 移除那次）**把它的调用一起删了**，变成死代码。于是每条指令都盲发按键。

没有会话接的按键不会消失，而是被系统处理 —— 在小爱那边看来是「归它管」，于是把屏幕交还给自己的桌面。

**结论**：发键前必须确认有 `MediaSession` 在 `PLAYING`/`PAUSED`，且声明了对应动作。

---

## 十三、`voice-reader.sh` 这条路虽然能用，但很脆

早期版本是 adb 起一个 shell 脚本读日志、写文件，Aerial 读文件。

**能用**，但：

- 每次重启要重新起（没有自启）
- 文件竞态：一边写一边读
- 切断晚 200 ms 左右（命令都是进程启动）
- 清理不干净会同时跑两个，同一句话发两次键

后来 Shizuku 通了就整个移除，留在 `tools/fallback-shell/` 作为备用。

---

## 十四、包名不改，装上去也替换不了桌面

**背景**：Aerial 的代码命名空间是 `app.orchard.tv`，但发行包用的是 `com.ts.launcher`。

**为什么**：小米固件只把「默认桌面」这个身份给它白名单里的包名。`app.orchard.tv` 不在名单上，装上去只是个普通应用 —— 按主页键回到的还是 PatchWall，替换不了默认桌面。`com.ts.launcher` 是 Redmi / 小米 HyperOS TV 认的那个（上游 issue #901）。

**关键是只改 `applicationId`**，`namespace` 保持不变：

```kotlin
android {
    namespace = "app.orchard.tv"          // 代码命名空间，不动
    defaultConfig {
        applicationId = "com.ts.launcher"  // 安装身份，改这个
    }
}
```

这样所有类、资源、preference 路径都不变，上游代码可以正常合入。改的只是「系统看到的包名」。

**副作用**：

- 和上游 Aerial 不能共存（包名不同，会装成两个应用）
- 签名必须和已装的那份一致才能覆盖升级（所以要自己的签名密钥）

**踩过的坑**：Shizuku 的 `UserServiceArgs` 里写的是 `ComponentName(包名, 类名)`。一开始硬编码了 `app.orchard.tv`，但真实 applicationId 是 `com.ts.launcher`，Shizuku 检查「这个类是不是属于调用者」时对不上，**每次绑定都抛 `SecurityException`**。这个错误看起来像是 Shizuku 不接受这个 app，实际上是包名写错了。正确写法：

```kotlin
ComponentName(context.packageName, VoiceShell::class.java.name)
```

---

## 十五、ADB 每次重启都会被关掉

**背景**：整个方案依赖 Shizuku，Shizuku 依赖 `adb shell` 启动。而 ADB 每次重启都会消失。

**实测**（Redmi A Pro 75 2026 / HyperOS TV）：

```
重启后 global adb_enabled = 0
persist.adb.tcp.port = 5555  ← 这个还在，但它只管端口号，不管开关
```

所以配置看起来是对的，服务就是没起来。

**这个坑的严重性**：它是整条链的起点。ADB 没了 → Shizuku 起不来 → 语音完全失效。而且**没有任何报错**，表现就是「昨天还好用，今天不行了」。

**解法**：用 6095 端口的 MiTV Assistant 模拟按键开 ADB。详见 [ADB-GUARD.md](ADB-GUARD.md)。

**踩过的小坑**：

- `startapp` **不会重置**设置 App 的导航栈，会恢复到上次停留的页面 —— 进设置后必须先 `back` 到首页
- 屏保固定要 **2 次 `back`** 才退出
- 长辈模式的首页进设置是另一条路（`menu` 弹侧边栏 → `down × 2` + `enter`），和普通模式不同
- 6095 只认 `up/down/left/right/enter/back/home/menu/power/volumeup/volumedown`，发别的返回 `error`

**判断重启 vs 待机唤醒**：只看 6095 是否应答是不够的 —— **待机时这个端口照样应答**。一台整晚待机的电视看上去一直「在线」，重启也不会显示变化。必须读 `/proc/stat` 的 `btime`（内核启动时间戳）：重启必然变，待机唤醒必然不变。

---

## 十六、英文日志里的中文，比指令还早 84 ms

**背景**：一开始只读小爱**已经解析好的指令**（`PlaybackController.Pause`），理由是「不解析中文更稳」。这个决定是对的，但漏了一件事：中文原文出现得更早。

**实测 24 句真实对话**（以中文行为 0）：

| 日志行 | 相对时间 |
|---|---|
| `startCollect, query:暂停` | **+0 ms** |
| `receive nlp instruction PlaybackController.Pause` | +84 ms（范围 **47–228**） |
| `handleOperate, opt: PAUSE_PLAYING` | +138 ms |
| 小爱开口说话 | +172 ms |

**关键在于那个范围**：47–228 ms。中位数 84 ms 看起来还好，但**慢的那些到 228 ms 才到，那时小爱已经开口了** —— 这就是「偶尔漏出半个字」的来源。

**所以现在两种触发方式可选**（`voice_trigger 0|1`）：

- `0` 等指令行 —— 不会切错，但最坏情况会慢
- `1` 读中文 —— 早 84 ms，但说「暂停一下我想想」会被误切

**绕过的坑**：中文行和统计行共享同一个 tag（`=vc=nlp=stats=util=`）。统计行的匹配条件是 `statistics | report, map:` 加 `query=`，中文行是 `startCollect, query:`（冒号不是等号）—— 两者不冲突，但顺序必须让统计行先匹配，否则又会踩到第五条的坑。

**另一个坑**：`cutAt` 这个时间戳一开始被「词语切断」和「追问切断」共用。但它们是同一句话里的两个不同事件 —— 词语切断会压制追问切断，而那恰恰是值得切的情况。拆成 `wordsCutAt` 和 `followUpCutAt` 两个。

**方法论**：这个 118 ms 的发现不是想出来的，是把 24 条真实日志按时间配对量出来的。如果只凭中位数判断，会以为「已经够快了」。

---

## 十七、关于小爱浮窗 —— 关不掉

想在小爱被切断后把那条「唤醒或按遥控器语音键继续说」也收掉。

**全部试过，全部无效**：

| 手段 | 结果 |
|---|---|
| `HIDE_SEARCH_WINDOW` | 收到，窗口不动 |
| `EXIT_FULL_DUPLEX` | 收到，窗口不动 |
| `EXTERNAL_TEXT_STOP` | 收到，窗口不动 |
| `com.xiaomi.voicecontrol.floatui` 广播 | 被签名权限拦，`terminalCount=0` |
| `KEYCODE_BACK` | 窗口标了 `NOT_TOUCHABLE`，收不到按键 |

**为什么**：它是 `ty=APPLICATION_OVERLAY` 类型的窗口，主人是小爱进程。只有主人能移除。

**好消息**：它自己 **5 秒** 就消失（实测两次，间隔正好 5 秒）。所以不用管。

**试的方法**：写了个监听脚本，0.25 秒探一次窗口可见性，一出现就立刻发命令 —— 结果两个命令都发到了（窗口还在 `0x0`），但都没用。

---

## 几个测量到的事实（省得再测一遍）

| 操作 | 耗时 |
|---|---|
| `logcat -d` 全量 dump | 2200–2350 ms |
| `logcat -T 1 -s` 跟随 | 启动后 0 成本 |
| `am` / `cmd activity` | 120–200 ms |
| `input keyevent` | 70–160 ms |
| `sh -c true` 空跑 | 130–150 ms |
| `sh -c "cmd activity start-service"` | 65 ms |
| 直接 `cmd activity start-service` | 43 ms |
| binder 到 ActivityManager | 18 ms |
| 一次 binder 调用 | ~1 ms |
| 中文行 → 指令行 | 中位 84 ms（47–228） |
| 中文行 → 小爱开口 | 中位 172 ms（90–504） |

---

## 工作方式上的教训

**「在 adb shell 里能跑」不等于「在应用里能跑」。** 这一个是所有坑里代价最高的 —— uid 差异贯穿了日志读取、指令切断、授权三个环节，每次都先怀疑参数、再怀疑权限、最后才发现是身份。

**先量时间，再改代码。** 切断慢了半个字这件事，第一反应是调轮询间隔（50 → 10 ms），但实测毫无变化 —— 瓶颈根本不在轮询，在进程启动。量了才知道。

**死代码比没写更危险。** `target()` 那个坑：函数写着完整的注释解释为什么要检查，但调用在重构时被删了，看起来一切正常，直到桌面开始乱跳。

**别信「进程在 = 服务好」。** 第九条和第十条都是这个假设的受害者。要看的是「它还能不能干活」。
