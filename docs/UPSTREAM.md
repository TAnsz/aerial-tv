# 跟进上游

这个 fork 要定期合并 [pengchujin/aerial-tv](https://github.com/pengchujin/aerial-tv) 的新版本。这份文档说明怎么合、为什么是这个结构、以及哪里会冲突。

---

## 分支结构

```
upstream/main          上游
  │
  ├─ dd20983  fork: rename the applicationId        ← 包名，一切的基础
  ├─ 06f88ad  fork: updates come from this fork      ← 更新地址
  ├─ 6a3cdfc  voice: the wiring                      ← 构建、manifest、proguard
  ├─ fdd6734  voice: let the assistant drive...      ← 语音功能本体
  └─ e831365  tools, docs and the build              ← 脚本、文档、workflow
        ↑
   feat/ts-launcher
```

**关键点：`merge-base` 永远是 upstream/main 的最新提交。**

这是刻意维持的。只要保持这个形状，以后合并就是普通的三方合并：

```bash
git fetch upstream main
git merge upstream/main        # 大概率零冲突
```

如果哪次出现了「两边无共同祖先」（`refusing to merge unrelated histories`），说明分支历史被重写过（squash、rebase），需要重建 —— 见下面「分支被弄坏了怎么办」。

---

## 日常合并

```bash
cd aerial-tv
git remote add upstream https://github.com/pengchujin/aerial-tv.git   # 只需一次
git fetch upstream main

git checkout feat/ts-launcher
git merge upstream/main
```

### 如果有冲突

按主题看会冲突哪里：

| 文件 | 为什么 | 怎么处理 |
|---|---|---|
| `app/build.gradle.kts` | 我们改 `applicationId`、`minSdk`、`aidl`，上游改版本号和依赖 | 两边都要：保留上游的 versionCode/versionName 和依赖列表，保留我们的 applicationId/minSdk/aidl |
| `app/src/main/java/.../update/Updates.kt` | 我们改更新地址，上游经常改这个文件 | 见下节 |
| `res/xml/revival_account.xml` | 我们改了 accountType | 上游不动这个，出现冲突说明它开始动了 |
| `README.md` | 我们整个重写过 | 直接 `git checkout --ours README.md`，我们的版本是给小爱用户的 |
| `docs/HANDOFF.md` | 上游一直在更新 | `git checkout --theirs docs/HANDOFF.md`，那是上游的内部记录 |

**不会被冲突波及的**（上游没有同名文件或从不修改）：

```
app/src/main/java/app/orchard/tv/shizuku/*        ← 整个目录
app/src/main/java/app/orchard/tv/system/Voice*.kt
app/src/main/aidl/app/orchard/tv/shizuku/*.aidl
tools/voice/*
tools/fallback-shell/*
tools/install-ts.sh
docs/VOICE-PITFALLS.md  docs/AI-AGENT.md  docs/ADB-GUARD.md
.github/workflows/*
```

失败模式只有一处：**上游万一将来加了同名文件**。那时 `git merge` 会报 add/add 冲突，按内容判断。

---

## Updates.kt 怎么合

这是唯一两边都在改的文件，规则固定：

**保留上游的一切**，只把这两处换回我们的：

```kotlin
// 1. 更新源
private const val VERSION_URL = "https://api.github.com/repos/TAnsz/aerial-tv/releases/latest"

// 2. read() 里的 GitHub 处理
c.setRequestProperty("User-Agent", "Aerial")
c.setRequestProperty("Accept", "application/vnd.github+json")
...
return if (url == VERSION_URL && body.trimStart().startsWith("{")) {
    versionFromRelease(body)
} else {
    body
}
```

外加 `versionFromRelease()` 函数和下载源列表里的 fork 地址。

**为什么不能偷懒只取一边**：

- 上游的 `readBounded`（512KB 上限）要留 —— 它是防响应炸弹的
- 我们的 `User-Agent` 要留 —— GitHub 没有它回 403
- `tag_name` 解析必须**限定 URL** —— `NOTES_URL` 也返回 JSON，但不是 release 格式

这个文件有手工备份脚本：`tools/fork-fixes/point-updates-at-fork.py`。合并完跑一次，它会补齐遗漏：

```bash
python3 tools/fork-fixes/point-updates-at-fork.py
```

脚本是**幂等**的，已经打过补丁会打印 `VERSION_URL already points at this fork`。

---

## 自动化的那条路

`.github/workflows/sync-and-build.yml` 是另一条路：它在 Actions 里做合并、重新应用补丁、构建、发 release。

```bash
gh workflow run sync-and-build.yml -f publish=true
```

它做这几件事：

1. `git merge upstream/main`
2. 把 `revival_account.xml` 的 accountType 改成当前 applicationId
3. 跑 `point-updates-at-fork.py`
4. **提交这两个修补并 push** —— 注意这会在合并提交之上再加一个提交
5. 构建、签名、发 release

**用它还是用手动？**

| 情况 | 用哪个 |
|---|---|
| 想先看看冲突再决定 | 手动 |
| 上游改动全在无关文件（大多数时候） | 自动 |
| 上游动了 `Updates.kt` 的结构 | 手动，然后让脚本收尾 |

自动那条路的第 4 步值得注意：它把修补作为独立提交推上去，这和上面的「5 个主题提交」结构不一样，会让历史逐渐变成「合并提交 + 若干 fix 提交」。不是问题，但和手工流程不一致。

---

## 分支被弄坏了怎么办

症状是 `git merge` 报 `refusing to merge unrelated histories`，或者 merge-base 为空。

原因通常是某次 squash / rebase 重写了历史（这个 fork 在 2026-12 就发生过一次）。修法是重建：

```bash
# 1. 先保存当前状态
git branch fork-save HEAD          # 留个后路

# 2. 记下我们对上游改了哪些文件
git diff --name-status upstream/main HEAD

# 3. 基于上游建立新分支
git fetch upstream main
git checkout -b feat/ts-launcher-new upstream/main

# 4. 我们独有的新文件：直接复制
for f in <上面命令里 A 开头的文件>; do
  mkdir -p "$(dirname "$f")"
  git show "fork-save:$f" > "$f"
done

# 5. 我们改过的上游文件：逐个手工重打
#    用 git diff upstream/main fork-save -- <文件> 看差异，逐处应用
```

**不要**用 `git diff > patch` 再 `git apply`。两份代码的上下文已经不同，补丁会到处都是偏移，而且失败时不容易看出漏了什么。

重建之后，为了让下次轻松，**按主题拆成多个提交**（就上面那 5 个），不要一个大提交。拆了之后每个提交只碰少数文件，三方合并才有东西可用。

---

## 合并后的检查清单

```bash
# 1. 结构对不对
git merge-base HEAD upstream/main          # 应该等于 upstream/main
git rev-list --count upstream/main..HEAD   # 应该是 5

# 2. 包名还在
grep -n 'applicationId' app/build.gradle.kts   # 应为 com.ts.launcher

# 3. 更新源还在
grep -n 'TAnsz/aerial-tv' app/src/main/java/app/orchard/tv/update/Updates.kt

# 4. accountType 还在
grep -n 'accountType' app/src/main/res/xml/revival_account.xml   # 应为 com.ts.launcher

# 5. aidl 开关还在
grep -n 'aidl = true' app/build.gradle.kts

# 6. 编译
gh workflow run build-ts-launcher.yml      # 等结果

# 7. 装上去看一眼
adb install -r <下载的 APK>
# 桌面能起来、语音能用
```

**第 6 步别跳**。合并冲突解对了不代表能编译 —— 上游改了函数签名而我们没跟上，是只有编译才会发现的那类错误。

---

## 版本号

跟着上游走，不要自己加。上游发 2.28 我们就是 2.28。

如果要为这个 fork 单独标记，用 tag 而不是 versionCode：`v2.28-fork` 之类。同一个 versionCode 装不上第二个包，用户也分不清。
