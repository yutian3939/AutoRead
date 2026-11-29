# AGENTS.md

本仓库是 AutoRead：基于 Shizuku + 无障碍 + VirtuMic 的 Android 自动化工具。源码为 Kotlin，构建产物是单个 APK。

## 开发环境约定（重要）

- 所有工具链都在项目根目录的 `.dev_env/`，该目录已被 `.gitignore` 忽略，**不要提交其中的任何文件**。
- 不要假设本机装有全局 JDK / Gradle / Android SDK / Kotlin 插件；构建一律使用 `.dev_env/build.ps1`。
- 脚本位置：`.dev_env/build.ps1`。它从脚本所在目录推导 `jdk/`、`sdk/`、`gradle/`、`gradle-home/`，不要在脚本里写死 `C:\Users\...` 之类的路径。
- 已安装组件：JDK 17、Gradle 8.13、Android SDK `platform-tools`、`platforms;android-36`、`build-tools;35.0.0`。
- 首次联网构建后，依赖缓存在 `.dev_env/gradle-home/`；后续可加 `--offline` 离线构建。
- 下载或安装大文件优先给出命令让用户本机执行；不要自行尝试镜像或代理。

## 常用命令

在仓库根目录执行：

```powershell
# 构建 Debug APK
.\.dev_env\build.ps1 --no-daemon :app:assembleDebug

# 使用项目内的 adb，不用全局 adb
.\.dev_env\sdk\platform-tools\adb.exe devices
.\.dev_env\sdk\platform-tools\adb.exe install -r app\build\outputs\apk\debug\app-debug.apk
.\.dev_env\sdk\platform-tools\adb.exe shell am start -n com.autoread/.MainActivity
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
- Skill 按通用约定放在仓库根目录 `.agents/skills/`；`code-review/` 只放说明、许可证和安装脚本。两者都可随仓库上传给同事，不要把 `.dev_env/` 内容或任何 API Key 放进去。
