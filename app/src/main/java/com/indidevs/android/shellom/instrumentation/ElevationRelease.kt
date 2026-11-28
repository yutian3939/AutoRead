package com.indidevs.android.shellom.instrumentation

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 进程内信号：引擎部署完成后通知 instrumentation 退出。
 *
 * 提权（UiAutomation/adoptShellPermissionIdentity）期间系统不允许无障碍服务绑定到本进程，
 * 因此需要在部署完虚拟麦、拿到 AudioTrack 后主动结束 instrumentation，再重新绑定无障碍。
 */
object ElevationRelease {
    private val latch = CountDownLatch(1)

    fun release() = latch.countDown()

    fun await(timeoutMs: Long = 30_000) {
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }
}
