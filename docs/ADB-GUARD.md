# ADB 守护与自动开启

电视重启后 **ADB 会被关掉**，而语音控制依赖的 Shizuku 只能由 `adb shell` 启动。所以「重启后还能用」这件事，本质上取决于能不能把 ADB 重新打开。

这份文档说明：为什么会关、怎么自动打开、以及守护脚本怎么用。

---

## 一、为什么会关

实测（2026-12-05，Redmi A Pro 75 2026 / HyperOS TV / 长辈模式）：

- 重启后 `global adb_enabled` 被清成 `0`，adbd 不再监听 5555
- `persist.adb.tcp.port=5555` 会保留，但它**只决定端口号，不决定开关**
- 也就是说：端口还在配置里，但服务没起来

这是小米固件的行为，不是设置问题。手动开一次能用，下次重启又没了。

**为什么这件事重要**：Shizuku 的服务端必须由 `adb shell` 拉起。没有 ADB 就没有 Shizuku，没有 Shizuku 就没有语音控制。整条链的起点是 ADB。

---

## 二、没 ADB 的时候怎么开 ADB

这是个先有鸡还是先有蛋的问题：要开 ADB 需要 ADB。

**答案是用 6095 端口的 MiTV Assistant**。这个服务始终在线，而且不需要 token：

```bash
# 注入遥控按键
curl "http://192.168.31.212:6095/controller?action=keyevent&keycode=down"

# 按包名启动 App
curl "http://192.168.31.212:6095/controller?action=startapp&type=packagename&packagename=com.xiaomi.mitv.settings"
```

于是可以**模拟人按遥控器**，一路走到设置里把 ADB 打开。

### 6095 只认这些键名

```
up  down  left  right  enter  back  home  menu  power  volumeup  volumedown
```

发 `settings` 之类会返回 `{"status":0,"msg":"error"}`。

### 设置页的导航路径

设置首页左栏 9 项，焦点默认在第 1 项：

| 序号 | 项目 |
|---|---|
| 1 | 网络设置 |
| 2 | 图像设置 |
| 3 | 声音设置 |
| 4 | 通用设置 |
| 5 | 屏保 |
| 6 | 外设与蓝牙 |
| 7 | 信号源设置 |
| 8 | 账号与安全 |
| 9 | 关于 |

**开 ADB 的完整路径**：

```
账号与安全 = down × 7 + enter
ADB调试    = down × 2      （右侧 5 行，焦点进入后在第 1 行）
确认框     = enter 触发后 right 选「确定」再 enter
```

### 踩过的小坑

- **`startapp` 不会重置设置 App 的导航栈** —— 它会恢复到上次停留的页面，所以进设置后必须先 `back` 退到首页
- **屏保固定要 2 次 `back`** 才退出（`com.xiaomi.mitv.hyper.screensaver`）
- **长辈模式的首页**进设置走的是另一条路：`menu` 弹侧边栏，6 行（蓝牙/设置/网络/模式/截屏/屏保），焦点初始在顶部「控制」，「设置」= `down × 2` + `enter`

---

## 三、守护脚本 tv-adb-guard.sh

### 两条路径（先快后稳）

```
【A 快路径】startapp 拉起设置 → 重置到首页 → 按键序列 → 验证 5555
【B 慢路径】纯按键：home → menu 侧边栏 → 设置 → 按键序列 → 验证 5555
```

A 失败（含超时）才走 B，两者都失败才报错。

为什么要两条：`startapp` 在大多数情况下更快也更可靠，但它依赖 6095 的 `startapp` 能力；如果那次调用失败或者设置已经被别的东西占着，退回纯按键更稳。

### 用法

```bash
./tv-adb-guard.sh probe            # 只读：电视在线 / 5555 / adb 状态
./tv-adb-guard.sh connect          # 连接（必要时先开 ADB）
./tv-adb-guard.sh enable           # 开 ADB：先 A 快路径，失败走 B 慢路径
./tv-adb-guard.sh enable-fast      # 只走 A
./tv-adb-guard.sh enable-slow      # 只走 B
./tv-adb-guard.sh calibrate        # 交互式逐个发键，校准序列
./tv-adb-guard.sh watch            # 守护循环
DRY=1 ./tv-adb-guard.sh enable     # 只打印要发的键，不真发
```

`calibrate` 只在固件改版后需要 —— 它让你一个一个发键，确认导航路径有没有变，不用盲改脚本。

### 可调环境变量

| 变量 | 默认 | 说明 |
|---|---|---|
| `TV_IP` | `192.168.31.212` | 电视 IP |
| `ADB_PORT` | `5555` | ADB 端口 |
| `MITV_PORT` | `6095` | MiTV Assistant 端口 |
| `ENABLE_AUTO` | `0` | watch 模式下 5555 关了是否自动开 |
| `KEY_SEQ` | 内置 | 设置页内的按键序列（不含开关确认） |
| `KEY_DELAY` | `0.6` | 每个按键间隔秒 |
| `OPEN_WAIT` | `8` | 开 ADB 后等 5555 出现的秒数 |
| `WATCH_INTERVAL` | `60` | watch 轮询间隔秒 |
| `SHIZUKU_CHECK_EVERY` | `600` | Shizuku 健康检查间隔秒 |
| `TV_NAME` | 空 | 校验设备名，防 IP 变了误操作 |

### 关于 `WATCH_INTERVAL=60`

每轮要 156 ms（curl 到 6095、读 btime、问 adb 状态）。20 秒一轮是常驻 0.8% 单核，60 秒一轮降到约 0.3%。代价是电视重启后最多晚一分钟才发现 —— 没人会注意。

---

## 四、watch 循环做什么

```
每 60 秒:
  ├─ 读 /proc/stat 的 btime
  │    btime 变了 = 重启了（不是待机唤醒）
  │    └─ reboot_seen=1，记下时刻
  │
  ├─ adb 状态是 device?
  │    ├─ 是 且 reboot_seen=1 → ensure_shizuku（起 Shizuku + 补授权）
  │    │                        → reboot_seen=0
  │    └─ 是 且 距上次检查 ≥10 分钟 → ensure_shizuku（周期性健康检查）
  │
  └─ 5555 关了?
       ├─ 在重启宽限期（180 秒）内 → 等，让 Aerial 自己开（更快）
       └─ 过了宽限期 → 自动开 ADB（A 路径，失败走 B）
```

### 为什么用 `btime` 判断重启

只看 6095 是否应答是不够的：**电视待机时这个端口照样应答**。一台整晚待机的电视看上去一直「在线」，重启过后也不会显示任何变化。而重启会把 Shizuku 和所有 adb 起的进程全部带走。

`/proc/stat` 的 `btime` 是内核启动时间戳，重启必然变，待机唤醒必然不变。

### 为什么宽限 180 秒

重启后 **Aerial 自己会写 settings 把 ADB 打开**，比走 6095 按键快得多，也不会把画面切走。

所以重启后先等 —— 宽限期过了还没通，才由守护脚本兜底走按键路径。

---

## 五、挂成常驻服务

```ini
# /etc/systemd/system/tv-adb-guard.service
[Unit]
Description=TV ADB guard
After=network-online.target

[Service]
Type=simple
WorkingDirectory=/home/box/tv-adb
ExecStart=/home/box/tv-adb/tv-adb-guard.sh watch
Environment=ENABLE_AUTO=1
Restart=always

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl enable --now tv-adb-guard
sudo systemctl status tv-adb-guard
tail -f /home/box/tv-adb/guard.log
```

`ENABLE_AUTO=1` 是必须的 —— 没有它，watch 只会检测不会动手。

---

## 六、完整恢复链

一次电视重启之后，这些事要按顺序发生：

```
1. 电视重启
   ↓
2. 守护发现 btime 变了
   ↓
3. 等 Aerial 自己开 ADB（最多 180 秒）
   ├─ 成功 → 进入第 4 步
   └─ 超时 → 守护走 6095 按键路径开 ADB
   ↓
4. ensure_shizuku
   ├─ shizuku-up.sh  启动服务端
   └─ shizuku-grant.sh  pm grant 授权
   ↓
5. Aerial 绑定 Shizuku → shizuku: ready
   ↓
6. 语音控制可用
```

**全程不需要人碰遥控器。**

第 4 步里的 `shizuku-grant.sh` 不能省：Shizuku 的授权表跟着服务端一起重建，重启后不补授权，Aerial 就绑不上。

---

## 七、验证

### 看守护在做什么

```bash
tail -f /home/box/tv-adb/guard.log
```

正常输出：

```
watch 启动: 每 60s 检查（ENABLE_AUTO=1）
已连接: 192.168.31.212:5555
```

重启后应该看到：

```
检测到重启（btime 变了）
等 Aerial 开 ADB（还差 120s）
Shizuku: Shizuku 已启动 (pid 12345)
Shizuku 授权: 已授权，跳过
```

### 只看当前状态

```bash
./tv-adb-guard.sh probe
```

```
TV_IP                 192.168.31.212
6095 (遥控通道)        在线
5555 (adb)            开放
adb state             device
adb_enabled           1
前台                  com.ts.launcher/app.orchard.tv.MainActivity
```

---

## 八、已知限制

| 限制 | 说明 |
|---|---|
| **依赖 6095 端口** | MiTV Assistant 是小米固件带的。别的厂商没有，这个脚本用不了 |
| **按键序列会随固件变** | 设置页布局改了就要重跑 `calibrate` 校准 |
| **需要电视和电脑同一局域网** | 6095 和 5555 都是 TCP |
| **IP 变了要改配置** | 建议在路由器上给电视绑静态 IP，或者用 `TV_NAME` 校验 |
| **守护挂在一台常开的机器上** | 电脑关机就没人守了。树莓派之类更合适 |

---

## 九、一句话总结

**ADB 是整条链的起点。** 小米固件每次重启都会关掉它，6095 端口是唯一能在没有 ADB 时把 ADB 打开的通道，守护脚本就是用这条通道模拟人按遥控器。
