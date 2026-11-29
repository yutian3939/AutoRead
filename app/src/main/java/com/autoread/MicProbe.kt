package com.autoread

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 调试探针：不依赖界面，用广播跑完「提权 → 部署虚拟麦 → 播放测试音」。
 * 主要用于回归 Android 16 上「注入轨创建早于 shell 身份生效」的问题。
 *
 *     adb shell am broadcast -n com.autoread/.RunReceiver -a com.autoread.MIC_TEST
 *
 * 成功后虚拟麦会保持部署状态（持续写静音），可在主界面点「停止」或重启 App 清理。
 */
object MicProbe {
    private const val TAG = "AutoRead.MicProbe"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun start(ctx: Context) {
        scope.launch {
            val startedAt = System.currentTimeMillis()
            val elevated = runCatching { Elevation.elevate(ctx, scope) }
                .onFailure { Log.e(TAG, "elevate threw", it) }
                .getOrDefault(false)
            Log.i(TAG, "elevate=$elevated (${System.currentTimeMillis() - startedAt}ms)")
            if (!elevated) {
                Log.e(TAG, "aborted: shell identity unavailable")
                return@launch
            }

            val result = MicInjector.start(ctx)
            Log.i(TAG, "MicInjector.start=$result deployed=${MicInjector.isDeployed}")
            if (result.isSuccess) {
                MicInjector.playTone(440.0, 1.5)
                delay(2_000)
                Log.i(TAG, "tone done (isPlaying=${MicInjector.isPlaying})")
            }
        }
    }
}
