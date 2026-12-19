# AutoRead 开发文档

本文档面向想参与开发、适配新机型或新增自动化流程的贡献者。建议先读 [README](../README.md)。

## 1. 项目概览

AutoRead 是一个 Android 上的免 root 自动化工具，核心能力有三块：

1. **Shizuku 提权**：通过 `am instrument` + `adoptShellPermissionIdentity` 让本进程临时获得 shell 权限
2. **虚拟麦克风**：基于 VirtuMic core 的 `AudioPolicy` loopback，把准备好的 PCM 注入系统麦克风
3. **无障碍自动化**：读屏、长按说话、点击翻页/提交

在此之上实现了两条学习通流程：单词跟读、情景对话。

## 2. 目录结构

源码按职责分包。**新增代码请放进对应包，不要堆在根目录。**

```
app/src/main/java/com/autoread/
├── a11y/                    无障碍底座：三条流程共用的定位与手势
│   ├── A11yNodes.kt         定位：跨窗口遍历、屏幕过滤、多条件查询、可见边界
│   ├── A11yGestures.kt      手势：点击/长按/滑动/拖拽/滚动/微拖刷新，串行 + 等回调
│   ├── A11ySession.kt       运行上下文：可中止休眠、waitUntil、重绑无障碍
│   ├── A11yProbe.kt         无障碍自检探针（广播触发）
│   └── A11yTreeDump.kt      无障碍树 dump 到 logcat
│
├── core/                    基础设施
│   ├── LogBus.kt            全局日志总线（300 行环形缓冲）
│   ├── ShellElevation.kt    Shizuku + am instrument 提权封装
│   └── BuildInfo.kt         构建时间戳（主页显示 build HH:mm）
│
├── audio/                   音频与语音合成
│   ├── VirtualMic.kt        虚拟麦克风注入（VirtuMic loopback）
│   ├── WordAudio.kt         单词发音：取音频 → 解码 → 重采样 → 缓存
│   ├── TtsEngine.kt         统一 TTS 出口（8 种 provider）
│   └── MicProbe.kt          麦克风自检探针
│
├── settings/                持久化配置
│   ├── TaskSettings.kt      三条流程共用设置
│   ├── DialogueSettings.kt  情景对话专用
│   └── TtsSettings.kt       TTS + LLM 配置（含旧 key 兼容）
│
├── task/                    自动化流程
│   ├── AutomationTask.kt    流程接口 + 注册表 + 三个实现
│   ├── WordRunner.kt        单词跟读
│   ├── DialogueRunner.kt    情景对话
│   └── ParagraphRunner.kt   段落朗读
│
├── service/                 后台组件
│   ├── AutoAccessibilityService.kt  无障碍服务（只持有 instance）
│   ├── KeepAliveService.kt          前台保活
│   ├── OverlayService.kt            悬浮窗
│   ├── DragHandleView.kt            悬浮窗拖动条
│   └── RunReceiver.kt               调试广播（RUN/STOP/DUMP/A11Y_PROBE…）
│
├── ui/                      界面
│   ├── MainActivity.kt              主页
│   ├── DockActivity.kt              顶层页面基类（关切换动画）
│   ├── DockBar.kt                   底部导航
│   ├── TaskAdapter.kt               流程卡片适配器
│   ├── WordSettingsActivity.kt      单词跟读设置
│   ├── DialogueSettingsActivity.kt  情景对话设置
│   ├── ParagraphSettingsActivity.kt 段落朗读设置
│   ├── TtsSettingsActivity.kt       TTS 设置
│   ├── LlmSettingsActivity.kt       语言模型设置
│   └── AboutActivity.kt             关于
│
└── R 引用的资源在 app/src/main/res/

app/src/main/java/com/indidevs/android/shellom/   vendored 提权库（MIT）
app/src/main/res/                                 布局、主题、图标
docs/                                             截图与开发文档
```

> 改名前后的对应：`Runner` → `WordRunner`、`Elevation` → `ShellElevation`、
> `MicInjector` → `VirtualMic`、`Pronouncer` → `WordAudio`、
> `AppInfo` → `BuildInfo`、`DebugDump` → `A11yTreeDump`、
> `SettingsActivity` → `WordSettingsActivity`。
>
> **logcat tag 保持不变**（`AutoRead.Runner` / `AutoRead.Elevation` / `AutoRead.Mic` …），
> 文档、adb 命令、现成脚本都依赖它们。

## 3. 核心原理

### 3.1 提权链路

```
Shizuku 已授权
   → ShizukuExecutor 执行 am instrument -w --no-restart
   → ShellIdentityElevator 在应用进程内运行
   → instrumentation.getUiAutomation(FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
   → uiAutomation.adoptShellPermissionIdentity(
        MODIFY_AUDIO_ROUTING, CAPTURE_AUDIO_OUTPUT, WRITE_SECURE_SETTINGS)
   → 部署虚拟麦克风
   → 身份**常驻**（instrumentation 一直挂着，直到显式 release）
```

关键点：

- App 必须 `android:debuggable="true"`，否则 `am instrument` 无法附加
- `UiAutomation` 依赖无障碍服务真正绑定，否则会报 `UiAutomation is null`（见 FAQ）
- **`FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES` 是必须的**。无参的
  `instrumentation.uiAutomation` 等价于 flags=0，而 UiAutomation 默认会**解绑所有
  无障碍服务**（实测：提权前 Bound services 4 个 → 提权后 `{}`）。带上这个 flag 之后
  提权与无障碍可以共存，这也是「不再需要 release」的前提。
- 身份**不要提前 release**。注入轨不是建好就一劳永逸：录音方每次新建 session，
  audioserver 都要重新校验注入轨的 `addr=` tag 权限。身份一撤就校验失败，而
  `write()` 仍返回成功 —— 数据被静默丢弃，录进去的是真实环境音
  （表现为「读着读着就失效」，分数突然掉到十几分）。
- `ElevationRelease.await()` **不能加超时**。曾经写死 30 秒，到点自动返回、
  instrumentation 退出、身份失效，正好造成「跑两三个词之后麦克风失效」。

### 3.2 虚拟麦克风

使用 `com.indidevs.android.virtumic:virtumic-core`：

- 以 48k / PCM16 / 单声道部署 `AudioPolicy`
- `AudioMix` 使用 `ROUTE_FLAG_LOOP_BACK` + `MIX_ROLE_INJECTOR`，匹配各 `AudioSource` preset
- `createManualTrack()` 得到注入 `AudioTrack`，后台线程持续写入；空闲写静音

对外接口：`VirtualMic.start(context)` / `playPcm(ShortArray)` / `stop()`。

### 3.3 无障碍自动化

学习通页面是 WebView 横向轮播，**所有单词节点同时在无障碍树里**，因此：

- `readPage()` 只取 `isVisibleToUser` 且完整在屏幕内的节点
- 用页码节点（`x/19`）作为锚点，只保留水平中心在锚点 ±90px 内的节点
- `waitAdvance()` 用 50ms 轮询页码，辅以每 300ms 一次小幅上下拖拽刷新 WebView 树
- 学习通自动翻页后无障碍树会滞后一页（轻点不刷新、拖拽才会重算），因此每轮读页都用
  `readPageFresh()` 先刷新再读，否则会把上一个单词当成当前词朗读
- 等待自动翻页只在学习通处于前台时计时：页面切到后台时 WebView 的定时器会被系统暂停，
  此时暂停计时并提示切回，避免误判「30 秒未翻页」
- 刷新用的拖拽落点必须避开 AutoRead 悬浮窗（`svc.windows` 里属于本包名的窗口）：
  拖拽落在悬浮窗上时 WebView 收不到 scroll 事件，树不会刷新，表现为“读到上一个词 / 检测不到翻页”
- 底部操作条按「最靠下的匹配节点」取：失败时学习通会弹「发音不清晰，请再读一遍」提示，
  文本同样含「再读一遍」，按树顺序取第一个会按到提示条上，导致重读没点到真正的按钮
- 翻页优先点击 `desc='Next slide'` 箭头，失败再滑动；滑过头用 `Previous slide` 修正

### 3.4 日志

所有流程日志都写入 `LogBus`，悬浮窗和主界面日志对话框订阅同一个总线。`logcat` 中同时带 TAG（`AutoRead.Runner` / `AutoRead.Dialogue`）。

## 4. 构建与运行

环境：

- JDK 17+（本机已用 JDK 21 验证）
- Android SDK 36（compileSdk 36，minSdk 29，targetSdk 34；需 `platforms;android-36`、`build-tools;35.0.0`（AGP 8.13.2 默认）与 `platform-tools`）
- Gradle 8.14.4（wrapper）/ AGP 8.13.2 / Kotlin 2.4.21

命令：

```bash
./gradlew :app:assembleDebug      # Windows: gradlew.bat
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

`JAVA_HOME` / `ANDROID_HOME` 都没配置时，在仓库根目录建 `local.properties` 写
`sdk.dir=<SDK 绝对路径>`（该文件已被 `.gitignore` 忽略）。

设备准备（一次性）：

```bash
# Shizuku 授权
adb shell pm grant com.autoread moe.shizuku.manager.permission.API_V23
# 悬浮窗
adb shell appops set com.autoread SYSTEM_ALERT_WINDOW allow
# 无障碍（需要时）
adb shell settings put secure enabled_accessibility_services \
  "com.autoread/com.autoread.AutoAccessibilityService"
adb shell settings put secure accessibility_enabled 1
```

### 4.1 签名与覆盖安装

Android 默认的 debug 签名（`~/.android/debug.keystore`）**每台电脑都不同**，所以别人构建的 APK 无法覆盖安装你手机上的版本，会报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。

为了让所有贡献者构建的 APK 互相兼容，仓库内置了一个开发签名：

```
app/autoread-debug.keystore
alias: autoread
storePassword / keyPassword: autoread
```

`app/build.gradle.kts` 在检测到该文件时会自动用它给 debug 包签名，因此：

- 任何人 clone 后直接 `assembleDebug`，产出的 APK 证书都一致（SHA-256 `f387279d...`）
- 可以互相覆盖安装，不需要每次卸载

注意：

- 这是**公开的开发密钥**，仅用于调试/体验，不要用于商店或正式分发
- 如果你之前装过用旧签名（你自己的 debug key）打的 APK（包括 GitHub v1.0.0 Release），第一次切换到新签名时需要先卸载一次：

```bash
adb uninstall com.autoread
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## 5. 调试命令

```bash
# 启动单词跟读（dry=true 只读不读）
adb shell am broadcast -n com.autoread/.RunReceiver -a com.autoread.RUN --ez dry false --ei max 3

# 停止
adb shell am broadcast -n com.autoread/.RunReceiver -a com.autoread.STOP

# dump 无障碍树（含 text/desc/clickable/bounds）
adb shell am broadcast -n com.autoread/.RunReceiver -a com.autoread.DUMP

# 触发虚拟麦自检（提权 → 部署 → 播 1.5s 测试音，无需点界面）
adb shell am broadcast -n com.autoread/.RunReceiver -a com.autoread.MIC_TEST

# 只测试「结束练习 + 二次确认」
adb shell am broadcast -n com.autoread/.RunReceiver -a com.autoread.END_PRACTICE

# 查看日志
adb logcat -s AutoRead.Runner AutoRead.Dialogue AutoRead.Elevation AutoRead.Mic
```

## 6. 代码地图

### 6.1 单词跟读（task/WordRunner.kt）

```
loop()
 ├─ ensureEngine()      提权 + 部署虚拟麦 + 重绑无障碍
 ├─ readPage()          读当前词/分数/进度/按钮
 ├─ completed?          → 结束（或按设置继续往后读）
 ├─ 已有分数             → 复查 650ms，防串页
 │    ├─ ≥ 阈值 → 翻页
 │    └─ < 阈值 → 重读
└─ 未读 → WordAudio.pcm → 长按说话 → waitScore
      ├─ Advanced      → 学习通已翻页
      ├─ HighScore     → 等 30s 自动翻页
      └─ LowScore      → 重读（最多 3 次）
```

### 6.2 情景对话（task/DialogueRunner.kt）

```
loop()
 ├─ 等待对方回复完成（页面文本稳定 + 长按说话 enabled）
 ├─ readEnglishTexts()  取页面英文
 ├─ requestChat()       POST {baseUrl}/chat/completions
 ├─ TTS                 auto/api/baidu/google
 ├─ 写 WAV → 注入 → 长按说话
 └─ 等新气泡出现，进入下一轮
```

TTS 方案在 `DialogueSettings.ttsProvider`：

- `auto`：先 `/audio/speech`，失败降级百度，再降级 Google
- `api`：只用 OpenAI 兼容的 `/audio/speech`
- `baidu`：`fanyi.baidu.com/gettts`（国内可用、免费）
- `google`：`translate.google.com/translate_tts`（需代理）

## 7. 设置项

`TaskSettings`（单词跟读）：

| key | 含义 | 默认 |
|---|---|---|
| `min_score` | 最低分阈值 | 80 |
| `review_after_complete` | 完成后继续往后读 | false |
| `auto_submit` | 完成后自动提交 | false |

`DialogueSettings`（情景对话）：

| key | 含义 | 默认 |
|---|---|---|
| `base_url` / `api_key` / `model` | OpenAI 兼容接口 | 空（跟随全局，默认 DeepSeek）/ deepseek-flash |
| `prompt` | 系统提示词 | 见代码 |
| `rounds` | 对话轮数 | 3 |
| `tts_provider` / `tts_model` / `voice` | TTS 配置 | auto / tts-1 / alloy |
| `auto_submit` | 完成后自动结束练习 | false |

Key 存在应用私有 SharedPreferences，**不要提交到仓库**。

## 8. 新增自动化流程

1. 实现 `AutomationTask` 接口（`AutomationTask.kt`）：

```kotlin
object MyTask : AutomationTask {
    override val id = "my-task"
    override val title = "我的流程"
    override val description = "……"
    override fun isRunning() = MyRunner.isRunning()
    override fun start(context: Context) = MyRunner.start(context)
    override fun stop() = MyRunner.stop()
    override fun addLogListener(listener: (String) -> Unit) = LogBus.addListener(listener)
    override fun removeLogListener(listener: (String) -> Unit) = LogBus.removeListener(listener)
    override fun recentLogs() = LogBus.recentLines()
}
```

2. 注册：`TaskRegistry.tasks` 加上 `MyTask`
3. 设置页：需要配置项时新增 `*SettingsActivity`，并在 `MainActivity` 的 `onOpen` 里按 `task.id` 路由
4. 日志统一用 `LogBus.emit`，悬浮窗会自动显示
5. 涉及音频时复用 `VirtualMic`，涉及定位/手势时复用 `a11y/A11yNodes` + `A11yGestures`

## 9. 已知限制与机型差异

### 9.1 虚拟麦克风在 Android 16 上的限制（2026-11 实测结论）

- **Android 13/14/15**：`getOutputForAttr` 不校验 `AudioAttributes.tags`，注入轨可直接创建。
- **Android 16 起**，`AudioPolicyService::getOutputForAttr` 新增了针对**带 tag 轨道**的 uid 级权限检查：

```cpp
// frameworks/av/services/audiopolicy/service/AudioPolicyInterfaceImpl.cpp
if (strlen(attr.tags) != 0) {            // 注入轨由 AudioPolicy.createAudioTrackSource 打上 addr= 标签
    const bool ok = audioserver_permissions() ? (
        CHECK_PERM(MODIFY_AUDIO_SETTINGS_PRIVILEGED, attributionSource.uid) ||
        CHECK_PERM(MODIFY_AUDIO_ROUTING, attributionSource.uid) || ...)
        : (modifyAudioSettingsPrivilegedAllowed(...) || modifyAudioRoutingAllowed(...) || ...);
    if (!ok) { ALOGE("%s: permission denied: audio attributes tags not allowed for uid %d pid %d"); }
}
```

该权限是 signature|privileged，普通安装无法由 uid 持有，`pm grant` 会被拒
（`Permission ... is managed by role`）。

- **为什么 VirtuMic 在无 root 的 Android 16 上能用**：它同样走 shellom 提权，但提权完成到
  创建注入轨之间隔了数秒；实测 `adoptShellPermissionIdentity` 对 audioserver 一侧的**生效是
  异步的**（约 20ms 失败、200ms 后成功），建轨过早会被打回。VirtuMic 因为时序宽松而“碰巧”可用。
- **不能靠去掉 tag 绕过**：`MIX_ROLE_INJECTOR` 在框架里等于 `MIX_TYPE_RECORDERS`
  （`AudioMixingRule.java`），`AudioPolicyMix::mixMatch` 对 RECORDERS 只认 `addr=` 标签匹配，
  去掉标签会得到 `no policy mix found for usage AUDIO_USAGE_VIRTUAL_SOURCE`。

**修复（已实现）**：`VirtualMic.start()` 部署 policy 后不直接建轨，而是在 8 秒内每 200ms
重试 `createManualTrack()`，直到 `AudioTrack.state == STATE_INITIALIZED`。
实测第一次尝试在提权后 20ms 内仍被拒，第二次（+200ms）即成功。

> 若将来身份一直不生效（例如提权失败），8 秒后会报“注入轨创建失败（等待 shell 身份生效超时）”。

### 9.1.2 运行中途麦克风失效（「读着读着变成录现实声音」）

**症状**：跑几个词之后分数突然掉到十几分，或者干脆 12 秒不出分；日志里没有任何报错。

**根因**：注入轨不是建好就一劳永逸。录音方每次新建录音 session，audioserver 都要
**重新校验注入轨上的 `addr=` tag 权限**。此时如果进程已经不再持有 shell 身份，
校验会被拒；而 `write()` 依旧返回成功——数据被**静默丢弃**，录音端听到的就是真实
环境音。这是本项目最难查的一类问题，因为它不抛异常、不返回错误码。

身份为什么会提前消失，历史上踩到过两次：

1. 部署完调用 `Elevation.release()`（为了让无障碍能绑回来）——身份随之消失。
2. `ElevationRelease.await` 写死 30 秒超时，到点自动返回、instrumentation 退出——
   表现是「跑了大约两三个词之后失效」。

**修复（已实现）**：

- 用 `getUiAutomation(FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)`，提权与无障碍共存，
  因此**不需要**再 release；三处 `ShellElevation.release()` 已移除。
- `ElevationRelease.await()` 改为无限等待，只在显式 `release()`／`invalidate()` 时交还身份。
- 判活不能只看 `isDeployed`／`track.state`／线程存活——这些在静默丢弃时全都正常。
  `VirtualMic.isHealthy()` 额外检查**播放头是否在前进**（`playbackHeadPosition`），
  这是唯一可靠的判据；并在每个词朗读前后各检一次，失效就重新提权部署。

### 9.1.1 注入轨创建失败（等待 shell 身份生效超时）

`Elevation.isElevated` 只是本地标记，instrumentation 结束后身份即失效，但标记可能残留。
此时再启动不会重新提权，建轨必然超时。`ensureEngine` 现在会在失败时调用
`Elevation.invalidate()` 作废标记、等待 1.5s 后重新提权并重试一次；
若两次都失败才报“虚拟麦启动失败”。

### 9.2 无障碍依赖

`adoptShellPermissionIdentity` 需要 `UiAutomation`，而它依赖无障碍服务真正绑定（`dumpsys accessibility` 的 `Bound services` 非空）。MIUI/HyperOS 上通过 `settings put` 写入后经常不绑定，需要手动在「设置 → 辅助功能 → 已下载的应用」打开，或重启一次。

### 9.3 TTS 依赖第三方

百度/Google 都是非官方接口，可能失效；正式使用建议配置支持 `/audio/speech` 的 OpenAI 兼容服务。

## 10. 发布流程

1. 更新 `app/build.gradle.kts` 的 `versionCode` / `versionName`
2. 构建：`./gradlew :app:assembleDebug`
3. 提交并打 tag：`git tag vX.Y.Z`
4. 建 GitHub Release，上传 `app-debug.apk`（命名为 `AutoRead-vX.Y.Z.apk`）
5. 更新 README 截图与说明（如界面有变化）

> debug 签名是必须的：`am instrument` 提权要求 `debuggable=true`。

## 11. FAQ

**Q: 日志显示 `shizuku permission not granted`**

Shizuku 里没有授权 AutoRead。打开 Shizuku → 应用管理 → AutoRead 打开开关（`pm grant` 不一定够）。

**Q: 日志显示 `UiAutomation is null. ADB required.`**

无障碍没有真正绑定。按 9.2 手动开启一次，或重启手机。

**Q: 日志显示 `Failed to register unified loopback audio policy: -1`**

上一次失败残留的策略导致重复注册。重启手机后重试；若仍失败，参考 9.1。

**Q: 单词跟读读串页/分数对不上**

检查页面是否处于轮播动画中；`readPage` 的锚点逻辑依赖页码节点可见。

**Q: 情景对话长按无效**

对方还在回复时「长按说话」不可点，`DialogueRunner` 会先等页面文本稳定且按钮 enabled，若仍失败检查日志 `等待对方回复完成`。
