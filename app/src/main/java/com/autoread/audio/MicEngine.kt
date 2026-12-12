package com.autoread.audio

import android.content.Context
import com.autoread.core.ShellElevation

/**
 * 虚拟麦克风的「就绪」装配：提权 → 部署轨道 → 判活重试。
 *
 * 这段逻辑原来在三个 Runner 里各有一份（`WordRunner.ensureEngine`、
 * `DialogueRunner.ensureEngine`、以及 `ParagraphRunner` 反向调用前者），
 * 三份已经出现分叉：段落朗读会走到单词跟读的私有实现上，属于分层倒挂。
 *
 * ## 为什么不能「部署过就当好了」
 *
 * `VirtualMic.isDeployed` 只是「曾经部署成功」的标记。进程常驻时旧轨的
 * `playbackHeadPosition` 照样推进（判活看着正常），但**录音端已经被上一次的
 * 录音会话带走** —— 表现是录到真实环境音、或者开头缺一截。杀进程重进（等于
 * 重新 deploy）就正常。所以每个任务开始都用 `force = true` 重建一次。
 *
 * ## 为什么身份要一直持有
 *
 * `VirtualMic.start` 成功后**不 release**：release 会结束 instrumentation，shell
 * 身份随之消失，学习通之后每次新建录音 session 复查注入轨权限都会被拒，
 * `write` 静默失败（“读着读着就失效”）。`UiAutomation` 用
 * `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES` 获取，提权与无障碍可以共存。
 */
object MicEngine {

    /**
     * 确保虚拟麦可用。
     *
     * @param force true 时先销毁旧轨再重建（任务开始时用）。
     * @param log   管道到调用方自己的日志（各流程前缀不同）。
     */
    fun ensure(ctx: Context, force: Boolean = false, log: (String) -> Unit): Boolean {
        if (force && VirtualMic.isDeployed) {
            log("重建虚拟麦克风（不复用上一轮的轨道）")
            VirtualMic.stop()
            pause(300)
        }
        // 麦克风已经部署过：写 PCM 不需要 shell 身份，不必再跑 instrumentation。
        // 反复提权会解绑无障碍服务，而 MIUI/HyperOS 上重绑经常不生效（表现为
        // "无障碍服务未连接"）。这里用 isHealthy() 而不是 isDeployed：后者只是
        // 标记，身份失效后轨道已死但标记仍在，会让我们跳过提权、一路读到静音
        // （分数恒在 10 分上下）。
        if (VirtualMic.isHealthy()) {
            log("虚拟麦克风已在运行，跳过提权")
            return true
        }
        if (VirtualMic.isDeployed) {
            log("虚拟麦克风状态异常（轨道已失效），重新部署")
            VirtualMic.stop()
        }
        repeat(2) { attempt ->
            if (!ShellElevation.isElevated) {
                // 上一次运行的 instrumentation 可能还挂着，会让本次 adopt 静默失败：
                // 先作废旧身份再提权，保证每次都是干净的 adoption。
                ShellElevation.invalidate()
                pause(400)
                log(if (attempt == 0) "未提权，尝试 Shizuku 提权…" else "重新提权…")
                val ok = kotlinx.coroutines.runBlocking {
                    ShellElevation.elevate(
                        ctx,
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
                    )
                }
                if (!ok) {
                    log("提权失败（检查 Shizuku），停止")
                    return false
                }
            }
            if (VirtualMic.isHealthy()) return true
            val r = VirtualMic.start(ctx)
            if (r.isSuccess) {
                pause(600)
                return true
            }
            log("虚拟麦启动失败：${r.exceptionOrNull()?.message}")
            // isElevated 可能是过期的（instrumentation 已结束）：作废后重新提权再试一次
            ShellElevation.invalidate()
            // 等上一次 instrumentation 完全退出，再重新提权
            pause(1500)
        }
        log("虚拟麦启动失败：提权未生效，请把 AutoRead 从最近任务划掉后重试")
        return false
    }

    /**
     * 说话前的轻量自愈：只在轨道真的失效时重新部署。
     *
     * 与 [ensure] 的区别是**每次说话都查**，所以不能有重提权的常态开销 ——
     * 健康时只是一次 `isHealthy()` 判断。为什么要查：麦克风失效后录进去的是
     * 现实环境音，学习通照样出分（只是分数很低），流程看不出异常，白费一次
     * 朗读机会，用户看到的就是「读着读着就坏了」。
     */
    fun ensureBeforeSpeak(ctx: Context, log: (String) -> Unit): Boolean {
        if (VirtualMic.isHealthy()) return true
        log("虚拟麦克风已失效（${VirtualMic.status()}），重新部署…")
        if (VirtualMic.isDeployed) VirtualMic.stop()
        val ok = ensure(ctx, log = log)
        if (ok) log("虚拟麦克风已恢复：${VirtualMic.status()}")
        return ok
    }

    /**
     * 收尾：摘掉注入策略。
     *
     * `AudioPolicy` 是**系统级**的：只要还注册着，任何 App 用被覆盖的录音源都会拿到
     * 我们喂的数据（电话、录像都算）。所以自动化一结束就拆掉，把影响窗口限制在运行期间。
     *
     * 只拆策略、不动 shell 身份 —— 下次运行 [ensure] 会重新部署。
     */
    fun release(log: (String) -> Unit) {
        if (!VirtualMic.isDeployed) return
        runCatching { VirtualMic.stop() }
        log("已摘掉虚拟麦注入策略（系统级影响结束）")
    }

    /**
     * 装配期间的短等待。
     *
     * 不用 `A11ySession.sleep`：这里是**底层装配**，不该依赖业务层的会话对象；
     * 也不能让 `Thread.sleep` 的 InterruptedException 打穿调用方线程（`stop()`
     * 就是靠 interrupt 停流程的）。
     */
    private fun pause(ms: Long) {
        runCatching { Thread.sleep(ms) }
    }
}
