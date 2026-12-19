# AGENTS.md

本仓库是 AutoRead：基于 Shizuku + 无障碍 + VirtuMic 的 Android 自动化工具。源码为 Kotlin，构建产物是单个 APK。

## 开发环境约定（重要）

- 构建走仓库自带的 Gradle wrapper（`gradlew` / `gradlew.bat`），分发包固定 8.14.4，**不要用系统 Gradle**（本机未装）。
- 工具链用本机全局安装：JDK 17+（本机 `JAVA_HOME` = `C:\Users\Acer\.jdks\jdk-21`，JDK 21）、Android SDK（本机 `ANDROID_HOME` = `C:\Users\Acer\AppData\Local\Android\Sdk`）。旧的 `.dev_env/` 内置工具链已不再使用。
- 本机 SDK 已装组件：`platforms;android-35`、`android-36`、`android-37.2`，`build-tools;35.0.0`、`36.0.0`、`37.0.0`，`platform-tools` 37.0.3，`cmdline-tools;latest`，`ndk;28.2.13676358`，`cmake;3.22.1`。本项目构建实际只用 `platforms;android-36` + `build-tools;35.0.0`（AGP 8.13.2 默认，无需另行指定）+ `platform-tools`，多装的平台/工具链不影响构建。
- 查询/安装 SDK 组件用 `cmdline-tools/latest/bin/android`（新 CLI，`android sdk ...`）；`sdkmanager` 已废弃，仍可用但会打警告。
- 若 `JAVA_HOME` / `ANDROID_HOME` 未设置，在仓库根目录建 `local.properties` 写 `sdk.dir=<SDK 绝对路径>`（已被 `.gitignore` 忽略，**不要提交**）。
- 依赖缓存在全局 `~/.gradle`；依赖拉全后可加 `--offline` 离线构建。
- 下载或安装大文件优先给出命令让用户本机执行；不要自行尝试镜像或代理。

## 常用命令

在仓库根目录执行：

```powershell
# 构建 Debug APK
.\gradlew.bat --no-daemon :app:assembleDebug       # Linux/macOS 用 ./gradlew

# 装到手机（adb 来自 Android SDK platform-tools，已在 PATH）
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb shell am start -n com.autoread/.MainActivity
```

## 调试入口

- 空跑单词流程（不注入音频）：`adb shell am broadcast -a com.autoread.RUN --ez dry true --ei max 3`
- 停止：`adb shell am broadcast -a com.autoread.STOP`
- 打印无障碍树：`adb shell am broadcast -a com.autoread.DUMP`，日志 tag `AutoRead.Dump`
- 测试结束练习：`adb shell am broadcast -a com.autoread.END_PRACTICE`
- logcat 常用 tag：`AutoRead.Runner`、`AutoRead.Dialogue`、`AutoRead.Mic`、`AutoRead.Elevation`、`AutoRead.A11y`、`AutoRead.Dump`、`AutoRead.RunReceiver`

## 注意事项

- 应用依赖 Shizuku、无障碍服务、悬浮窗权限；首次安装后需要用户在手机上手动授权。
- 若 `adb install` 报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，说明手机上已有不同签名的同包名应用。卸载会清除其数据，必须先询问用户。
- 用户偏好分阶段交付：一次只实现一个能力，完成后先自测并给出验证结果，等用户人工确认再继续。
- 不要擅自升级 Kotlin / AGP / Gradle 版本。首次构建出现 Gradle 版本废弃警告但未失败时不需要处理；只有真的报出兼容性错误才按报错调整。
- `.codebuddy/` 是项目数据目录，不是临时缓存，不要删除。
- Skill 按通用约定放在仓库根目录 `.agents/skills/`；`code-review/` 只放说明、许可证和安装脚本。两者都可随仓库上传给同事，不要把本地工具链内容或任何 API Key 放进去。
