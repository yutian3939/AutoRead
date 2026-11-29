package com.indidevs.android.shellom.instrumentation

import com.indidevs.android.shellom.ElevationOrchestrator

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 进程内信号：引擎部署完成后通知 instrumentation 退出。
 *
 * 提权（UiAutomation/adoptShellPermissionIdentity）期间系统不允许无障碍服务绑定到本进程，
 * 因此需要在部署完虚拟麦、拿到 AudioTrack 后主动结束 instrumentation，再重新绑定无障碍。
 */
object ElevationRelease {
    @Volatile
    private var latch = CountDownLatch(1)

    /** 每次新的提权前复位：否则上一次的 release 会让 instrumentation 立刻退出。 */
    fun reset() {
        latch = CountDownLatch(1)
    }

    fun release() {
        latch.countDown()
        // 身份已结束：同步复位 orchestrator，允许下一次重新提权
        ElevationOrchestrator.resetElevated()
    }

    fun await(timeoutMs: Long = 30_000) {
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }
}
