package com.autoread.audio
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.autoread.core.ShellElevation
/**
 * 调试探针：不依赖界面，用广播跑完「提权 → 部署虚拟麦 → 播放测试音」。
 * 主要用于回归 Android 16 上「注入轨创建早于 shell 身份生效」的问题。
 *
 *     adb shell am broadcast -n com.autoread/.service.RunReceiver -a com.autoread.MIC_TEST
 *     adb shell am broadcast ... -a com.autoread.MIC_TEST --ei watchSeconds 60
 *
 * 成功后虚拟麦会保持部署状态（持续写静音），可在主界面点「停止」或重启 App 清理。
 */
object MicProbe {
    private const val TAG = "AutoRead.MicProbe"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * @param watchSeconds 部署后持续观察多少秒（每秒打一条健康状态）。
     *   用来判断"空闲一段时间后麦克风会不会自己失效"——区分「身份到期」和
     *   「录音时才要求权限」这两种完全不同的成因。
     */
    fun start(ctx: Context, watchSeconds: Int = 0, forceRedeploy: Boolean = false) {
        scope.launch {
            val startedAt = System.currentTimeMillis()
            // 强制重建：先销毁已有轨道，逼下一次 start() 真正走「建轨 + 权限检查」。
            // 这是验证「shell 身份是否仍在」的唯一可靠办法 —— 复用健康轨道不需要权限。
            if (forceRedeploy) {
                Log.i(TAG, "forceRedeploy: 先销毁现有轨道")
                VirtualMic.stop()
                delay(500)
                Log.i(TAG, "forceRedeploy: 已销毁，isDeployed=${VirtualMic.isDeployed}")
            }
            val elevated = runCatching { ShellElevation.elevate(ctx, scope) }
                .onFailure { Log.e(TAG, "elevate threw", it) }
                .getOrDefault(false)
            Log.i(TAG, "elevate=$elevated (${System.currentTimeMillis() - startedAt}ms)")
            if (!elevated) {
                Log.e(TAG, "aborted: shell identity unavailable")
                return@launch
            }

            val result = VirtualMic.start(ctx)
            Log.i(TAG, "VirtualMic.start=$result deployed=${VirtualMic.isDeployed} healthy=${VirtualMic.isHealthy()}")
            if (result.isSuccess) {
                VirtualMic.playTone(440.0, 1.5)
                delay(2_000)
                Log.i(TAG, "tone done (isPlaying=${VirtualMic.isPlaying})")
            }

            if (watchSeconds <= 0) return@launch

            Log.i(TAG, "开始观察 ${watchSeconds}s：每秒打印健康状态")
            var lastHealthy = VirtualMic.isHealthy()
            repeat(watchSeconds) { i ->
                delay(1_000)
                val healthy = VirtualMic.isHealthy()
                val deployed = VirtualMic.isDeployed
                if (healthy != lastHealthy) {
                    Log.w(TAG, "健康状态变化 t=${i + 1}s: $lastHealthy -> $healthy (deployed=$deployed)")
                    lastHealthy = healthy
                } else {
                    Log.i(TAG, "t=${i + 1}s healthy=$healthy deployed=$deployed")
                }
                if (!healthy) {
                    Log.w(TAG, "麦克风已失效，停止观察")
                    return@launch
                }
            }
            Log.i(TAG, "观察结束，全程健康")
        }
    }
}
