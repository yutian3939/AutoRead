# AutoRead

Android 上的**免 root 自动化工具**：通过 Shizuku 提权 + 无障碍 + 虚拟麦克风注入，
自动完成学习通里的「单词跟读」「情景对话」「段落朗读」练习。

<img src="docs/screenshots/main.png" width="320" />

## 功能

### 运行环境

- **Shizuku 免 root 提权**：通过 `am instrument` + `adoptShellPermissionIdentity` 临时获得 shell 身份
- **虚拟麦克风**：基于 [VirtuMic](https://github.com/IndiTheo/VirtuMic) core 的 loopback 音频策略，
  把准备好的音频注入系统麦克风，任何录音 App 都会"听到"这段音频
- **无障碍自动化**：读屏取词、识别分数、长按说话、点击翻页
- **悬浮窗**：开始/停止、任务切换、可滚动日志
- **Material 3 界面**：运行环境状态卡片、流程列表、每任务独立设置页

### 流程一：学习通 · 单词跟读

- 自动读取当前单词、发音音标与进度
- 有道发音 → 解码成 48k PCM → 注入虚拟麦 → 长按「长按说话」
- 分数 ≥ 阈值：等待学习通自动翻页
- 分数 < 阈值：重读当前单词（最多 3 次）
- 已读且达标：直接翻页跳过
- 完成后可选择「继续往后读」；全部完成可自动点击「查看总结评价」提交
- 阈值、回读、自动提交均可在设置页调整

<img src="docs/screenshots/word-settings.png" width="320" />

### 流程二：学习通 · 情景对话

- 读取页面上的情景说明和对方英文发言
- 调用 **OpenAI 兼容接口**（`/chat/completions`）生成英文回复
- TTS 合成语音（`/audio/speech` / 百度翻译 / Google 翻译，可切换）
- 注入虚拟麦后长按说话，等待对方回复，循环指定轮数
- 完成后可自动点击「结束练习」并处理二次确认

<img src="docs/screenshots/dialogue-settings.png" width="320" />

### 流程三：学习通 · 段落朗读

- 读取整段「跟读文本」→ TTS 合成 → 注入虚拟麦
- 打开录音面板、点红圈开始录音，按音频长度 + 尾部余量自动暂停
- 点「上传」，处理「确认替换」弹窗
- 上传成功后可直接点「提交」并确认弹窗（自动提交，系统自己评分）
- 状态机驱动：面板残留、弹窗、点击没生效都能自愈重试

<img src="docs/screenshots/paragraph-settings.png" width="320" />

### 悬浮窗

<img src="docs/screenshots/overlay.png" width="320" />

- 显示当前选用的任务；在主页点卡片切换
- 开始 / 停止（点「开始」后自动收成悬浮球）
- 可拖动、日志可滚动、可复制

## 环境要求

- Android 13（API 33）及以上
- [Shizuku](https://shizuku.rikka.app/) 已安装并运行
- 目标 App：学习通（`com.chaoxing.mobile`）
- 首次使用需要手动开启无障碍服务、悬浮窗权限、通知权限

## 安装

1. 下载 Release 中的 `AutoRead-v1.5.2.apk` 安装
2. 启动 Shizuku 并授权 AutoRead
3. 在 App 内逐项完成：Shizuku 授权 → 无障碍服务 → 悬浮窗权限 → 电池无限制
4. 打开学习通对应页面，回到 AutoRead 点对应流程的「开始」

> 覆盖安装说明：仓库内置了统一的开发签名（`app/autoread-debug.keystore`），
> 所有贡献者构建的 APK 可以互相覆盖安装。如果你装过旧签名的 v1.0.0 Release，
> 第一次更新时需要先 `adb uninstall com.autoread`。

## 使用说明

### 单词跟读

1. 点「学习通 · 单词跟读」卡片进入设置
2. 设置最低分阈值（默认 80）
3. 可选：完成后继续往后读、完成后自动提交、跳过示范等待
4. 打开学习通跟读页，点卡片「开始」或悬浮窗「开始」

> 「跳过示范等待」开启后进新词立刻开始读，不等示范读音播完。
> 单词多、演示音短时可提速；若出现读不上分，关掉它更稳。

### 情景对话

1. 点「学习通 · 情景对话」卡片进入设置
2. 填写 Base URL（需包含 `/v1`）、API Key、模型、系统提示词、对话轮数
3. 选择 TTS 方案：
   - 自动（接口 → 百度 → Google）
   - 仅接口 `/audio/speech`
   - 百度翻译（国内可用、免费）
   - Google 翻译（需代理）
4. 可选：完成后自动结束练习
5. 打开学习通情景对话页，点「开始」

DeepSeek 等不支持 `/audio/speech` 的服务，建议把 TTS 方案选为「百度翻译」。

### 段落朗读

1. 点「学习通 · 段落朗读」卡片进入设置
2. 选择 TTS 方案（与情景对话相同的几种来源）
3. 设置录音尾部余量（默认 1.5 秒）
4. 可选：自动提交（上传成功后直接点「提交」并确认）
5. 打开学习通段落跟读页，点「开始」

### 选择要运行的流程

主页每张卡片右上角是「设置」，点卡片其它位置即选用该流程（卡片描边加粗表示已选中），
悬浮窗显示的「任务」会跟着变。

## 技术架构

```
app/src/main/java/com/autoread/
├── a11y/      无障碍底座：定位（A11yNodes）+ 手势（A11yGestures）+ 会话（A11ySession）
├── core/      基础设施：LogBus / ShellElevation（提权）/ BuildInfo
├── audio/     音频：VirtualMic（虚拟麦）/ WordAudio（单词发音）/ TtsEngine
├── settings/  持久化：TaskSettings / DialogueSettings / TtsSettings
├── task/      流程：AutomationTask + WordRunner / DialogueRunner / ParagraphRunner
├── service/   后台：AutoAccessibilityService / OverlayService / KeepAliveService / RunReceiver
├── ui/        界面：MainActivity / DockBar / *SettingsActivity / AboutActivity
└── (vendored) com.indidevs.android.shellom —— MIT 提权库
```

- 提权：Shizuku 执行 `am instrument` 让本进程 `adoptShellPermissionIdentity`，
  部署虚拟麦后结束 instrumentation，再通过 Shizuku 重新绑定无障碍
- 虚拟麦：`AudioRecord(REMOTE_SUBMIX)` + `AudioPolicy` loopback 注入
- 页面读取：无障碍树按「页码节点」锚定当前轮播页；定位与手势统一走 `a11y/` 底座，
  详见 [docs/A11Y.md](docs/A11Y.md)

## 构建

用仓库自带的 Gradle wrapper，工具链用本机已安装的 JDK 与 Android SDK：

```powershell
.\gradlew.bat --no-daemon :app:assembleDebug   # Linux/macOS: ./gradlew
```

- JDK 17+（`JAVA_HOME`）、Android SDK 36（`ANDROID_HOME`，需 `platforms;android-36`、`build-tools;35.0.0` 与 `platform-tools`）
- Gradle 8.14.4（wrapper 自动下载分发）、AGP 8.13.2、Kotlin 2.4.21
- `JAVA_HOME` / `ANDROID_HOME` 都没设时，在仓库根目录建 `local.properties`：`sdk.dir=C:/Android/Sdk`（该文件不入库）

产物在 `app/build/outputs/apk/debug/app-debug.apk`。

> 仓库内置共享调试签名 `app/autoread-debug.keystore`，`debug` 构建会自动使用，
> 因此所有贡献者构建出的 APK 签名一致、可互相覆盖安装。该密钥仅供开发调试，
> 不具备保密性，请勿用于正式发布。

依赖缓存在全局 `~/.gradle`，拉全后可加 `--offline` 离线构建。

> 需要 `debuggable=true`：`am instrument` 提权要求目标包可调试。

## 已知限制

- 依赖 Shizuku，重启手机后需要重新启动 Shizuku
- 不同机型/学习通版本页面结构可能不同，需在设置中微调
- TTS 使用第三方免费接口，可能随时失效
- 情景对话的语音评分取决于学习通的识别效果

## 免责声明

本项目仅用于**个人学习、自动化测试与技术研究**。请遵守学习通及所在学校的
使用条款；使用者需自行承担因使用本工具产生的一切后果。

## 开源协议

[MIT](LICENSE)

致谢：

- [VirtuMic](https://github.com/IndiTheo/VirtuMic)（MIT）— 虚拟麦克风引擎
- [shellom](https://gitlab.com/IndiDevs/shellom)（MIT）— Shizuku instrumentation 提权
