package com.autoread.service
import android.util.Log
class AutoAccessibilityService : android.accessibilityservice.AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "accessibility service connected")
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {
        // 后续由 WordRunner 使用
    }

    override fun onInterrupt() {
        Log.w(TAG, "accessibility service interrupted")
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AutoRead.A11y"

        @Volatile
        var instance: AutoAccessibilityService? = null
            private set
    }
}
