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
        // instrumentation 结束后 shell 身份随之失效，标记必须同步复位，
        // 否则后续 deployMic 会在“看起来已提权”的状态下建轨并被拒绝。
        isElevated = false
    }

    /** 身份可能已失效（例如 instrumentation 已结束）：作废标记，允许下次重新提权。 */
    fun invalidate() {
        runCatching { com.indidevs.android.shellom.instrumentation.ElevationRelease.release() }
        isElevated = false
        Log.w(TAG, "elevation invalidated")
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
            // 注意：checkSelfPermission 查的是安装包权限，不反映 adoptShellPermissionIdentity 的临时身份，
            // 这里只做记录，不作为判断依据。
            Log.i(TAG, "shell identity adopted (adopted identity is not visible to checkSelfPermission)")
            true
        }.getOrElse {
            Log.e(TAG, "elevation failed", it)
            false
        }
    }
}
