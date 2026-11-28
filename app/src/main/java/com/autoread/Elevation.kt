package com.autoread

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.indidevs.android.shellom.InstrumentationShellProvider
import com.indidevs.android.shellom.integrations.shizuku.ShizukuExecutor
import kotlinx.coroutines.CoroutineScope
import rikka.shizuku.Shizuku

/**
 * 通过 Shizuku + am instrument + UiAutomation 让本进程 adopt shell 权限。
 *
 * 原理与 VirtuMic 相同：
 *  1. Shizuku 以 shell 身份执行 `am instrument --no-restart`
 *  2. 仪器在本进程内运行 ShellIdentityElevator，调用 adoptShellPermissionIdentity
 *  3. 本进程获得 MODIFY_AUDIO_ROUTING / CAPTURE_AUDIO_OUTPUT 的权限检查身份
 */
object Elevation {
    private const val TAG = "AutoRead.Elevation"

    private val REQUIRED_PERMISSIONS = listOf(
        "android.permission.MODIFY_AUDIO_ROUTING",
        "android.permission.CAPTURE_AUDIO_OUTPUT",
        "android.permission.WRITE_SECURE_SETTINGS"
    )

    @Volatile
    var isElevated: Boolean = false
        private set

    /** 引擎部署完成后调用：结束 instrumentation，让无障碍服务可以重新绑定。 */
    fun release() {
        com.indidevs.android.shellom.instrumentation.ElevationRelease.release()
    }

    fun shizukuAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun shizukuPermitted(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    suspend fun elevate(context: Context, scope: CoroutineScope): Boolean {
        if (isElevated) return true
        if (!shizukuPermitted()) {
            Log.w(TAG, "shizuku permission not granted")
            return false
        }
        return runCatching {
            val provider = InstrumentationShellProvider(
                context,
                scope,
                ShizukuExecutor(autoRequestPermission = true),
                REQUIRED_PERMISSIONS
            )
            provider.awaitContext()
            isElevated = true
            val routing = context.checkSelfPermission("android.permission.MODIFY_AUDIO_ROUTING")
            val capture = context.checkSelfPermission("android.permission.CAPTURE_AUDIO_OUTPUT")
            Log.i(TAG, "shell identity adopted: MODIFY_AUDIO_ROUTING=$routing, CAPTURE_AUDIO_OUTPUT=$capture")
            true
        }.getOrElse {
            Log.e(TAG, "elevation failed", it)
            false
        }
    }
}
