package com.autoread.ui
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/**
 * dock 四个顶层页面共用的基类：切换时不要系统默认的滑动/淡入动画，
 * 让底部导航像 tab 一样瞬时切换。
 *
 * 主题里已用 windowAnimationStyle 去掉动画；Android 14+ 起系统改用
 * overrideActivityTransition 控制，所以这里按版本再显式关一次。
 */
open class DockActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun finish() {
        super.finish()
        if (Build.VERSION.SDK_INT < 34) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
