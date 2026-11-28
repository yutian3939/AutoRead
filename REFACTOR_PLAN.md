# AutoRead 重构计划（复用集中化 + 缺陷修复）

- 分支：`dlx_dev_dev`（基于 `dlx_dev`）
- 建立日期：2026-11-29
- 范围：`app/src/main/java/com/autoread/`，共 20 个文件约 2400 行 Kotlin。
  `com.indidevs.android.shellom` / `com.indidevs.virtumic` 是外部依赖源码，不在范围内。
- 代码内标记：本文每一项在对应源码位置都有 `// TODO(REF-x)` 或 `// FIXME(FIX-x)` 注释，
  括号内的 ID 与本表一一对应，可直接全局搜索定位。
- 行号以 2026-11-29 当前工作区为准；后续改动代码后需同步更新本文和代码内标记。

## 0. 约定

| 前缀 | 含义 |
|------|------|
| `REF-x` | 复用逻辑集中化（**纯等价替换**，不改变运行时行为） |
| `FIX-x` | 已确认的缺陷 / 死代码 / 状态漂移（**会改变行为**，需单独验证） |

原则：

1. `REF` 类改动只搬代码、不换逻辑，必须构建通过 + 空跑日志一致才算完成。
2. `FIX` 类改动每项单独一次提交，真机验证后再继续。
3. 不引入新依赖，不新增抽象层（除下表明确列出的 4 个工具对象）。
4. 不动 `OverlayService` 的 UI 构建代码（纯视觉风险，与复用无关）。

---

## 1. REF 类：复用集中化

### REF-1 无障碍树递归遍历（9 份 → 1 份）

| 位置 | 函数 | 语义 |
|------|------|------|
| `Runner.kt:631` | `collect` | 收集 text + Rect |
| `Runner.kt:381` | `findTextNode` | text 包含匹配，返回节点 |
| `Runner.kt:729` | `findArrowNode` | `contentDescription` 全等匹配 |
| `Runner.kt:558` | `findProgressIn` | 正则匹配 `x/y` |
| `DialogueRunner.kt:328` | `collect` | 收集英文文本 |
| `DialogueRunner.kt:230` | `findNodeIn` | text 包含匹配 |
| `DialogueRunner.kt:398` | `findButtonNodeIn` | `trim() == label` 匹配 |
| `DialogueRunner.kt:422` | `findButtonIn` | text 包含匹配，返回 Rect |
| `DebugDump.kt:27` | `walk` | 打印全部 |

共同骨架完全一致：`node.text` → `getBoundsInScreen` → 可见性/屏幕内过滤 → `for (i in 0 until childCount)` 递归。
约 150 行同构代码，且「屏幕内过滤」的边界条件（`r.width() > 0`、`r.left >= 0`、`r.right <= width`）在 9 份里各写一遍，
任何一处调整都要改 9 次 —— 这是当前最大的漂移风险来源。

**计划**：新增 `A11y.kt`

```kotlin
object A11y {
    data class Entry(val text: String, val desc: String, val rect: Rect, val node: AccessibilityNodeInfo)
    fun entries(root: AccessibilityNodeInfo?, width: Int): List<Entry>   // 一次遍历，全部信息
    fun find(root: AccessibilityNodeInfo?, width: Int, p: (Entry) -> Boolean): AccessibilityNodeInfo?
    fun click(node: AccessibilityNodeInfo): Boolean                        // 见 REF-8
}
```

**原因**：9 处重复的边界条件必须单一事实来源；后续新增流程（其它平台）不该再复制一遍递归。
**风险**：低。遍历结果集合等价，唯一注意点是 `entries` 需保持原深度优先顺序（`readPage` 依赖首元素判定页码）。
**验证**：`assembleDebug` + `adb shell am broadcast -a com.autoread.DUMP` 输出与改造前逐行一致 + `RUN --ez dry true` 日志一致。

### REF-2 手势注入（4 份 → 1 份）

| 位置 | 函数 |
|------|------|
| `Runner.kt:661` | `longPress` |
| `Runner.kt:768` | `nudgeRefresh`（左侧空白轻点，刷新 WebView 无障碍树） |
| `Runner.kt:776` | `swipe` |
| `DialogueRunner.kt:672` | `longPress` |

`longPress` 两份逐字相同；`nudgeRefresh`/`swipe` 是同一套 `Path` + `StrokeDescription` + `dispatchGesture` 样板。

**计划**：新增 `Gesture.kt`：`longPress(svc,x,y,ms)` / `tap(svc,x,y)` / `swipe(svc,x1,y1,x2,y2,ms)`。
**原因**：手势是跨流程基础能力，且 `dispatchGesture` 返回值当前被忽略，集中后便于统一加失败重试。
**风险**：低。
**验证**：空跑模式日志中的坐标/时长与改造前一致。

### REF-3 日志（2 份 → 1 份）

`Runner.kt:832` 与 `DialogueRunner.kt:685` 逐字相同：`Log.i(TAG, msg)` + `LogBus.emit(msg)`，只有 TAG 不同。

**计划**：`LogBus.i(tag, msg)`，两个 Runner 各留一行 `private fun log(m: String) = LogBus.i(TAG, m)`。
**原因**：日志是全局关注点，`LogBus` 已经是唯一出口，`Log.i` 不该在业务文件里再各写一份。
**风险**：无。

### REF-4 `sleep`（2 份 → 1 份）

`Runner.kt:793` 与 `DialogueRunner.kt:678` 逐字相同（含吞 `InterruptedException`）。

**计划**：并入 `Gesture.kt` 所在的公共 util（`Threads.sleep(ms)`）。
**原因**：两处各写一遍 `try/catch`，且都静默吞中断 —— 集中后才能统一处理（当前保持现状语义不变）。
**风险**：无。

### REF-5 引擎准备：提权 + 虚拟麦 + 无障碍重绑（2+2 份 → 1 份）

| 位置 | 函数 |
|------|------|
| `Runner.kt:243` | `ensureEngine` |
| `DialogueRunner.kt:256` | `ensureEngine` |
| `Runner.kt:803` | `ensureAccessibility` |
| `DialogueRunner.kt:287` | `rebindAccessibility` |

`ensureEngine` 两份逐行近似（连「未提权，尝试 Shizuku 提权…」「虚拟麦启动失败」文案都一样），
差异仅在无障碍等待的位置：`Runner` 放在主循环、`DialogueRunner` 放在 `ensureEngine` 末尾。

两处重绑无障碍更是逐行重复：同样拼 `expected = "$packageName/${AutoAccessibilityService::class.java.name}"`、
同样拆 `settings put secure enabled_accessibility_services` 两段、同样 `sleep(300)`，**且 Runner 版多一个 `ok` 返回值**。

**计划**：新增 `Engine.kt`

```kotlin
object Engine {
    fun ensure(ctx: Context, scope: CoroutineScope): Boolean      // 提权 + 部署虚拟麦
    fun rebindAccessibility(ctx: Context): Boolean                 // 当前 Runner 版（带 ok 结果）
    suspend fun awaitAccessibility(timeoutMs: Long): Boolean
}
```

**原因**：这是「让工具能跑起来」的唯一前置条件，任何新流程都必须走它。两份实现漂移后会出现
「单词流程能跑、对话流程提权失败」这类只能在真机复现的问题。
**风险**：中。涉及 Shizuku 与 instrumentation，`Elevation.release()` 的时序（部署完立即释放以恢复无障碍）不能变。
**验证**：真机分别跑一次单词正式模式与情景对话 1 轮，确认提权日志、麦克风部署、无障碍重绑三者都成功。

### REF-6 HTTP 请求样板（5 份 → 1 份）

| 位置 | 函数 | 类型 |
|------|------|------|
| `DialogueRunner.kt:462` | `requestChat` | POST JSON → JSON |
| `DialogueRunner.kt:506` | `requestTts` | POST JSON → bytes |
| `DialogueRunner.kt:577` | `baiduTts` | GET → bytes |
| `DialogueRunner.kt:614` | `googleTts` | GET → bytes |
| `Pronouncer.kt:48` | `download` | GET → 文件 |

样板：`(url.openConnection() as HttpURLConnection).apply { connectTimeout/readTimeout/requestMethod/doOutput/setRequestProperty }`
→ `responseCode !in 200..299` 分支 + errorStream 取错误体。超时值散落（4000/5000、10000/20000、15000/30000）。

**计划**：新增 `Http.kt`：`postJson(url, headers, body): String?` / `getBytes(url, headers, timeout): ByteArray?`。
**原因**：超时与错误处理不统一（`Pronouncer` 4 秒，`DialogueRunner` 15 秒），集中后可显式传参而不是隐式继承。
**风险**：低-中。注意 `requestTts` 成功分支是读原始字节流而非文本，不能共用文本读取路径。
**验证**：情景对话真机跑 1 轮，三种 TTS 方案各命中一次。

### REF-7 TTS 后处理：URL → mp3 → PCM（3 份 → 1 份）

| 位置 | 内容 |
|------|------|
| `DialogueRunner.kt:536` | 临时文件 → `decodeFileToPcm48k` → 删 |
| `DialogueRunner.kt:593` | 同上 |
| `DialogueRunner.kt:630` | 同上 |

`baiduTts` 与 `googleTts` 除 URL 与日志前缀外**一字不差**（各 40 行）。三处都有同样的
「写临时文件 → 解码 → `runCatching { file.delete() }`」。
另外 `ShortArray` 拼接（`sumOf` + `System.arraycopy` 循环）在 `DialogueRunner.kt:600`、`:637`、
`Pronouncer.kt:146` 各写一遍。

**计划**：`Pronouncer.decodeUrl(url, headers): ShortArray?` + `fun List<ShortArray>.concat(): ShortArray`。
`baiduTts` / `googleTts` 收敛为 `ttsByUrl(cfg)` 一处，配置只留 URL 模板与 UA。
**原因**：40 行 × 2 的完全重复；临时文件用 `java.io.tmpdir` 且删失败被静默，集中后才能统一清理策略。
**风险**：低。
**验证**：三种 TTS 方案各跑一次，输出 PCM 采样数与改造前同量级。

### REF-8 点击节点失败则上溯父节点（2 份，且深度不一致）

| 位置 | 深度 |
|------|------|
| `Runner.kt:356` `clickText` | 3 |
| `DialogueRunner.kt:203` `clickNodeOrParent` | **4** |

**计划**：`A11y.click(node, maxDepth = 4)` 统一。
**原因**：不只是重复，是**行为不一致**：同一个按钮在单词流程点不中、在对话流程可能点中。
统一深度需要显式决策（建议取 4，覆盖面更大）。
**风险**：中-低。深度从 3 提到 4 理论上可能点到不该点的父节点，需真机确认「查看总结评价」不会被误点。
**验证**：`END_PRACTICE` 广播跑一次结束练习流程。

### REF-9 SharedPreferences getter/setter 样板

`DialogueSettings.kt` 92 行中约 55 行是 `getString(k, d) ?: d` + 一行 `edit().putXxx().apply()`，共 9 组；
`TaskSettings.kt` 3 组同构。

**计划**：`SharedPrefs.kt` 提供 `by stringPref(key, default)` / `by floatPref` / `by intPref` / `by boolPref` 委托。
**原因**：新增一个配置项现在是「两个函数 + 一个常量」三处样板，容易漏写 setter。
**风险**：低。委托需按 `Context` 惰性取 `SharedPreferences`（object 无 Context，需传 `Context` 参数或用应用级 context 注入）。
**验证**：设置页读写往返（改滑块/开关 → 退出重进值保留）。

### REF-10 魔法常量集中

| 常量 | 重复位置 |
|------|----------|
| `CJK` 汉字表 | `Runner.kt:837`、`DialogueRunner.kt:690`（**完整重复**） |
| `"你已完成全部练习"` | `Runner.kt:152/163/617/674` |
| `"长按说话"` | `Runner.kt:611`、`DialogueRunner.kt:139/363` |
| `"Next slide"` / `"Previous slide"` | `Runner.kt:715/718` |
| 兜底按钮坐标 `height * 94 / 100` | `Runner.kt:298`、`DialogueRunner.kt:141` |
| `"autoread_overlay"` | `OverlayService.kt:79`（prefs）、`:100`（channel id）、`:475` |
| `"com.chaoxing.mobile"` | `DialogueRunner.kt:347` |
| 正则 `(\d{1,3})\s*/\s*(\d{1,3})` | `Runner.kt:562`、`:586` |

**计划**：新增 `ChaoxingUi.kt`，集中文案、包名、进度正则、兜底坐标；`CJK` 表只留一份。
**原因**：`CJK` 表是**复制粘贴的整张汉字表**，两边一旦不同步，单词/对话流程对「是不是中文」的判断就会分叉。
**风险**：低。
**验证**：构建通过 + 空跑日志一致；注意 `autoread_overlay` 同时被用作 prefs 名与 channel id，拆分时 channel id 改名会导致通知渠道重建。

### REF-11 长按时长计算（2 份）

| 位置 | 公式 |
|------|------|
| `Runner.kt:281` | `(pcm.size*1000/SAMPLE_RATE + 1000).coerceIn(3000, 6000)` |
| `DialogueRunner.kt:144` | `(audioMs + 800).coerceIn(2500, 30000)` |

**计划**：`MicInjector.holdMsFor(pcm, padMs, minMs, maxMs)`。
**原因**：同一个「音频时长换算 + 补偿」公式写两遍且参数不同，属于隐式约定，集中后参数显式化。
**风险**：低（保留各自当前参数）。
**验证**：日志中「长按 xxx ms」与改造前一致。

---

## 2. FIX 类：已确认的缺陷与漂移

### FIX-1 `Runner.awaitRegistration` 是死代码

`Runner.kt:474`，全项目零调用（`waitScore` 承担了同等职责）。
**处置**：删除。**原因**：无效代码会误导后续维护者以为注册检测有两套策略。

### FIX-2 `Runner.reviewLowWords` 是死代码，「完成后回读」功能未接线

`Runner.kt:401` 定义，**全项目零调用**。

这导致设置项 `reviewAfterComplete` 的实际行为与 UI 文案不符：
`SettingsActivity.kt:62` 显示「完成后继续往后读」，`Runner.kt:161` 也确实会忽略完成横幅继续往后，
但**「回读低于阈值的单词」这一半功能完全没跑**——`reviewLowWords` 从未被调用。

**处置**：二选一，需你先确认产品意图：
- (a) 在 `loop` 的完成分支里接线调用，恢复功能；
- (b) 删除函数并把设置项文案改成只有「完成后继续往后读」的含义。
**原因**：这是功能缺失，不是风格问题。
**风险**：(a) 会引入真机行为变化（自动往前翻页 + 重读），必须单独验证。

### FIX-3 `Runner.handleOutcome` 6 个分支里 5 个不可达

`Runner.kt:434`。唯一调用点是 `Runner.kt:318` 的 `is Outcome.HighScore ->` 分支，
所以 `Advanced` / `LowScore` / `Unclear` / `NotRegistered` / `Timeout` 五个分支都不会进入
（`LowScore` 处理逻辑在 `readWord` 的 `when` 里已重复实现了一份）。

**处置**：把 `handleOutcome` 收窄为 `waitForAutoAdvance(svc, page, outcome)`，只保留 `HighScore` 语义。
**原因**：`LowScore` 在两处各写一遍且行为不同（`readWord` 里只打日志继续重试，`handleOutcome` 里会 `turnPage`），
一旦调用点变化就会走到不同的翻页策略。
**风险**：低（删的是不可达分支）。

### FIX-4 `AutomationTask.kt` 注释错位

`AutomationTask.kt:37-38`：
```
/** 学习通「单词跟读」流程，底层复用现有的 Runner。 */
/** 学习通「情景对话」流程：AI 生成英文回复，TTS 注入麦克风。 */
object ChaoxingDialogueTask : AutomationTask {
```
前一条 KDoc 描述的是单词流程，却挂在对话流程的 object 上（中间还夹了个空 KDoc）。
**处置**：把第一条注释移到 `ChaoxingWordTask`（`:62`）上方，删掉空 KDoc。

### FIX-5 `Runner` 缺少「是否在学习通」校验

`DialogueRunner.isChaoxing`（`:345`）会校验 `rootInActiveWindow.packageName == "com.chaoxing.mobile"`，
并在不在目标页时停止（`:108`）。`Runner` 完全没有这层校验，只要页面里能解析出 `x/y` 进度，
就会在**任意 App** 上开始长按屏幕并注入音频。

**处置**：在 `Runner.loop` 读页前加同样的包名校验（与 REF-10 的常量一起抽）。
**原因**：这是安全性/可用性缺陷——用户在别的 App 前台时误触会怼着第三方界面长按。
**风险**：中。若学习通有多个包名/WebView 容器，硬编码包名会误杀，需真机确认当前包名。

### FIX-6 `Runner.dryRun` / `maxWords` 是公开可写 `var`

`Runner.kt:58-61`，而同项目其它状态位（`running` / `threshold` / `reviewAfterComplete` / `autoSubmit`）
都是 `private` 或 `private set`。`setMaxWords` 语义也不清晰（`maxWords` 只在 `start()` 时被赋值）。
**处置**：改为 `var ... private set`（`Runner.start` 内部已赋值，外部仅 `RunReceiver`/`LogBus` 读取）。

### FIX-7 `MicInjector.playPcm` 覆盖写，无队列

`MicInjector.kt:116` 只是 `pending = pcm`。`Runner.kt:302` 调用后仅 `sleep(60)` 就长按说话，
若上一段 PCM 尚未被 feeder 消费完，`pending` 会被直接覆盖丢弃，导致注入音频被截断/静音。
**处置**：改为 `ArrayDeque<ShortArray>`，feeder 顺序消费；或 `playPcm` 返回是否入队成功供调用方判断。
**风险**：中。改动涉及音频线程模型，必须真机听/看录音结果。

### FIX-8 `OverlayService` 存在两套独立的运行态刷新

`OverlayService.kt:501` 每条日志都 `setStatus(anyTaskRunning())`（遍历全部 task），
`MainActivity.kt:45-51` 又每 1.2 秒 `refreshStatus()` + `adapter.refresh()`（`notifyDataSetChanged()` 全量重绑）。
**处置**：引入统一的状态回调（或复用 `LogBus` 的订阅），去掉 1.2 秒轮询。
**原因**：两处状态可能短暂不一致；`notifyDataSetChanged` 每 1.2s 全量重绑也在丢点击焦点。
**风险**：低-中（UI 刷新时机）。

### FIX-9 `OverlayService.onDestroy` 未清理主线程回调

`OverlayService.kt:89-94` 移除了 `LogBus` 监听，但没有 `main.removeCallbacksAndMessages(null)`。
`logListener:73` 里 `main.post { appendLog(line) }` 已入队的任务可能在 `windowManager.removeView` 之后执行，
对已移除的 View 操作。
**处置**：`onDestroy` 中 `main.removeCallbacksAndMessages(null)`。
**风险**：低。

### FIX-10 `TaskSettings` 命名与职责不符

`TaskSettings.kt` 是通用名，实际只服务单词跟读（`minScore` / `reviewAfterComplete` / `autoSubmit`），
而对话流程另有 `DialogueSettings`。两个流程的 `autoSubmit` 存在两套 key。
**处置**：重命名为 `WordTaskSettings`，或按「按 taskId 分区」统一到一个 `TaskSettings`。
**原因**：命名误导后续新增流程的落点。
**风险**：低，但重命名会触碰 3 个文件。

---

## 3. 执行阶段

| 阶段 | 内容 | 涉及文件 | 验证 |
|------|------|----------|------|
| P1 | REF-1/2/3/4（新建 `A11y.kt` `Gesture.kt`） | 新增 2，改 3 | `assembleDebug` + `DUMP` 输出一致 + `RUN --ez dry true` 日志一致 |
| P2 | REF-5（新建 `Engine.kt`） | 新增 1，改 2 | 真机：单词正式模式 1 次 + 情景对话 1 轮 |
| P3 | REF-6/7/11（新建 `Http.kt`，扩 `Pronouncer`） | 新增 1，改 3 | 真机：TTS 三方案各命中 1 次 |
| P4 | REF-8/9/10（`A11y.click` `SharedPrefs.kt` `ChaoxingUi.kt`） | 新增 2，改 6 | 设置页读写往返 + `END_PRACTICE` |
| P5 | FIX-1/3/4/6/9（死代码与低风险修复） | 改 4 | `assembleDebug` + 空跑 |
| P6 | FIX-2/5/7/8/10（需产品决策或真机验证） | 改 5 | 逐项真机确认 |

P1 是纯等价替换，风险最低；P6 每项都需要你先确认意图后再动。

## 4. 明确不做的

- **不抽 `AutomationLoop` 基类**合并 `Runner` / `DialogueRunner`。两者状态机差异过大
  （单词流程有翻页、超翻修正、分数阈值、完成横幅；对话流程是固定轮次 + HTTP 往返），
  硬抽只会得到空壳模板方法，违反「简洁优先」。
- **不改 `OverlayService` 的 UI 构建方式**（496 行代码堆 UI、40+ 处 `dp()` 魔法值）。
  纯视觉风险，与复用集中化无关。
- **不动 `com.indidevs.*`**。
