package com.autoread.core
import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 运行中版本标记：显示 APK 的安装时间，用来确认当前跑的是哪一次构建。 */
object BuildInfo {
    fun installStamp(context: Context): String = runCatching {
        val t = context.packageManager
            .getPackageInfo(context.packageName, 0)
            .lastUpdateTime
        SimpleDateFormat("HH:mm", Locale.US).format(Date(t))
    }.getOrDefault("?")

    fun buildTag(context: Context): String = "build ${installStamp(context)}"
}
