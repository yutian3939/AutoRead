package com.indidevs.android.shellom.instrumentation

import com.indidevs.android.shellom.ElevationOrchestrator

import java.util.concurrent.CountDownLatch

/**
 * 进程内信号：让 instrumentation 一直挂着，从而**常驻持有** shell 身份。
 *
 * 历史演变（这段注释很重要，别再退回旧行为）：
 *
 * - 早期版本认为「提权期间无障碍绑不上」，所以部署完虚拟麦就 `release()` 结束
 *   instrumentation，让无障碍能绑回来。代价是身份随之消失。
 * - 但注入轨不是建好就一劳永逸：学习通每次新建录音 session，audioserver 都要
 *   重新校验注入轨的 `addr=` tag 权限。身份没了就校验失败，而 `write()` 仍返回
 *   成功——数据被**静默丢弃**，录进去的是真实环境音。症状就是「读着读着就失效」。
 * - 实际情况是：用 `getUiAutomation(FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)`
 *   拿 UiAutomation，**提权与无障碍可以共存**（已实测：提权前后 Bound services 不变）。
 *   那个「不能共存」的结论只对无参的 `instrumentation.uiAutomation` 成立。
 *
 * 所以现在的策略是：**身份常驻，只有显式 release 才交出**。
 * 对应地，[await] 不能再有超时——之前写死 30 秒，到点自动返回、instrumentation
 * 退出、身份失效，正好造成「跑两三个词之后麦克风失效」。
 */
object ElevationRelease {
    @Volatile
    private var latch = CountDownLatch(1)

    /** 每次新的提权前复位：否则上一次的 release 会让 instrumentation 立刻退出。 */
    fun reset() {
        latch = CountDownLatch(1)
    }

    /** 显式结束 instrumentation（目前只有「用户停止/应用退出」这类场景才需要）。 */
    fun release() {
        latch.countDown()
        // 身份已结束：同步复位 orchestrator，允许下一次重新提权
        ElevationOrchestrator.resetElevated()
    }

    /**
     * 一直等到 [release] 被调用。
     *
     * **不要给超时**：超时返回等于悄悄交出 shell 身份，麦克风会在运行中途静默失效，
     * 而且日志上什么都看不出来（这是本项目最难查的一个 bug）。
     *
     * 用循环而非单次 `await()`：`latch` 在 [reset] 时会被换掉，循环能保证拿到最新的
     * latch；同时也能正确处理虚假唤醒。
     */
    fun await() {
        while (true) {
            val current = latch
            try {
                current.await()
                // 只有 release() 才会走到这里，且 release 后不应再等下去
                if (current === latch) return
            } catch (_: InterruptedException) {
                // 被中断不代表要放弃身份：继续等。
                // 注意**不要**在这里 Thread.currentThread().interrupt()：
                // 中断标记一旦重新置上，下一轮 await() 会立刻再抛 InterruptedException，
                // 变成忙等空转。InterruptedException 抛出时标记已被清除，这里保持清除即可。
                // 交还身份的时机由 release() 决定，不由线程中断决定。
                if (current === latch) return
            }
        }
    }
}
