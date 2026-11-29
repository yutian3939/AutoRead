# AutoRead 开发文档

本文档面向想参与开发、适配新机型或新增自动化流程的贡献者。建议先读 [README](../README.md)。

## 1. 项目概览

AutoRead 是一个 Android 上的免 root 自动化工具，核心能力有三块：

1. **Shizuku 提权**：通过 `am instrument` + `adoptShellPermissionIdentity` 让本进程临时获得 shell 权限
2. **虚拟麦克风**：基于 VirtuMic core 的 `AudioPolicy` loopback，把准备好的 PCM 注入系统麦克风
3. **无障碍自动化**：读屏、长按说话、点击翻页/提交

在此之上实现了两条学习通流程：单词跟读、情景对话。

## 2. 目录结构

```
app/src/main/java/com/autoread/
├── MainActivity.kt            主界面：运行环境状态 + 流程列表
├── TaskAdapter.kt             流程卡片适配器
├── AutomationTask.kt          流程抽象、注册表、两个流程的实现
├── SettingsActivity.kt        单词跟读设置页
├── DialogueSettingsActivity.kt 情景对话设置页
├── TaskSettings.kt            单词跟读持久化设置
├── DialogueSettings.kt        情景对话持久化设置
├── Runner.kt                  单词跟读流程（读屏/打分/翻页）
├── DialogueRunner.kt          情景对话流程（LLM + TTS + 注入）
├── OverlayService.kt          悬浮窗（任务切换/开始停止/日志）
├── Elevation.kt               Shizuku 提权封装
├── MicInjector.kt             虚拟麦克风注入
├── Pronouncer.kt              有道发音下载 + MP3 解码 + 重采样
├── LogBus.kt                  全局日志总线
├── AutoAccessibilityService.kt 无障碍服务
├── RunReceiver.kt             调试广播（RUN/STOP/DUMP/END_PRACTICE）
├── DebugDump.kt               无障碍树 dump
├── KeepAliveService.kt        前台保活
├── DragHandleView.kt          悬浮窗拖动条
└── AppInfo.kt                 构建时间戳

app/src/main/java/com/indidevs/android/shellom/   vendored 提权库（MIT）
app/src/main/res/                                 布局、主题、图标
docs/                                             截图与开发文档
```

## 3. 核心原理

### 3.1 提权链路

```
Shizuku 已授权
   → ShizukuExecutor 执行 am instrument -w --no-restart
   → ShellIdentityElevator 在应用进程内运行
   → instrument.uiAutomation.adoptShellPermissionIdentity(
        MODIFY_AUDIO_ROUTING, CAPTURE_AUDIO_OUTPUT, WRITE_SECURE_SETTINGS)
   → 部署虚拟麦克风
   → Elevation.release() 结束 instrumentation
   → 通过 Shizuku 重新绑定无障碍服务
```

关键点：

- App 必须 `android:debuggable="true"`，否则 `am instrument` 无法附加
- `UiAutomation` 依赖无障碍服务真正绑定，否则会报 `UiAutomation is null`（见 FAQ）
- instrumentation 运行期间无障碍会被解绑，所以部署完麦克风要 `Elevation.release()` 再重绑

### 3.2 虚拟麦克风

使用 `com.indidevs.android.virtumic:virtumic-core`：

- 以 48k / PCM16 / 单声道部署 `AudioPolicy`
- `AudioMix` 使用 `ROUTE_FLAG_LOOP_BACK` + `MIX_ROLE_INJECTOR`，匹配各 `AudioSource` preset
- `createManualTrack()` 得到注入 `AudioTrack`，后台线程持续写入；空闲写静音

对外接口：`MicInjector.start(context)` / `playPcm(ShortArray)` / `stop()`。

### 3.3 无障碍自动化

学习通页面是 WebView 横向轮播，**所有单词节点同时在无障碍树里**，因此：

- `readPage()` 只取 `isVisibleToUser` 且完整在屏幕内的节点
- 用页码节点（`x/19`）作为锚点，只保留水平中心在锚点 ±90px 内的节点
- `waitAdvance()` 用 50ms 轮询页码，辅以每 300ms 点击空白处刷新 WebView 树
- 翻页优先点击 `desc='Next slide'` 箭头，失败再滑动；滑过头用 `Previous slide` 修正

### 3.4 日志

所有流程日志都写入 `LogBus`，悬浮窗和主界面日志对话框订阅同一个总线。`logcat` 中同时带 TAG（`AutoRead.Runner` / `AutoRead.Dialogue`）。

## 4. 构建与运行

环境：

- JDK 17
- Android SDK 36（compileSdk 36，minSdk 29，targetSdk 34）
- Gradle 8.14.3 / AGP 8.13.2 / Kotlin 2.4

命令：

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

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

## 5. 调试命令

```bash
# 启动单词跟读（dry=true 只读不读）
adb shell am broadcast -n com.autoread/.RunReceiver -a com.autoread.RUN --ez dry false --ei max 3

# 停止
adb shell am broadcast -n com.autoread/.RunReceiver -a com.autoread.STOP

# dump 无障碍树（含 text/desc/clickable/bounds）
adb shell am broadcast -n com.autoread/.RunReceiver -a com.autoread.DUMP

# 只测试「结束练习 + 二次确认」
adb shell am broadcast -n com.autoread/.RunReceiver -a com.autoread.END_PRACTICE

# 查看日志
adb logcat -s AutoRead.Runner AutoRead.Dialogue AutoRead.Elevation AutoRead.Mic
```

## 6. 代码地图

### 6.1 单词跟读（Runner.kt）

```
loop()
 ├─ ensureEngine()      提权 + 部署虚拟麦 + 重绑无障碍
 ├─ readPage()          读当前词/分数/进度/按钮
 ├─ completed?          → 结束（或按设置继续往后读）
 ├─ 已有分数             → 复查 650ms，防串页
 │    ├─ ≥ 阈值 → 翻页
 │    └─ < 阈值 → 重读
 └─ 未读 → Pronouncer.pcm → 长按说话 → waitScore
      ├─ Advanced      → 学习通已翻页
      ├─ HighScore     → 等 30s 自动翻页
      └─ LowScore      → 重读（最多 3 次）
```

### 6.2 情景对话（DialogueRunner.kt）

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
| `base_url` / `api_key` / `model` | OpenAI 兼容接口 | 空 / gpt-4o-mini |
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
5. 涉及音频时复用 `MicInjector`，涉及读屏时复用 `AutoAccessibilityService`

## 9. 已知限制与机型差异

### 9.1 虚拟麦克风的系统限制

- **Android 13（如 Redmi K60）**：应用内 adopt shell 身份即可正常建轨，已验证可用
- **Android 16 / HyperOS（如 Redmi M511CD）**：策略可以注册成功，但创建注入轨道时被原生层拒绝：

```
getOutputForAttr: permission denied: audio attributes tags not allowed for uid <app uid>
```

已排除的因素：声道（mono/stereo）、采样率、preset 列表、`MIX_ROLE_INJECTOR`（逆向 VirtuMic 确认字节码一致）、包名伪装、targetSdk、manifest 声明音频权限。同一台设备上 VirtuMic 可以正常注入，因此该限制与厂商对应用身份的校验有关，应用层无法绕过。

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
