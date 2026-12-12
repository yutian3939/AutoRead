package com.autoread.a11y
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.autoread.service.AutoAccessibilityService
/** 调试用：把当前无障碍树的文本/可点击/坐标打印到 logcat。 */
object A11yTreeDump {
    fun dump() {
        val svc = AutoAccessibilityService.instance
        if (svc == null) {
            Log.i("AutoRead.Dump", "accessibility service not connected")
            return
        }
        val root = svc.rootInActiveWindow
        if (root == null) {
            Log.i("AutoRead.Dump", "root is null")
            return
        }
        walk(root, 0)
    }

    private fun walk(node: AccessibilityNodeInfo?, depth: Int) {
        if (node == null) return
        val text = node.text?.toString() ?: ""
        val desc = node.contentDescription?.toString() ?: ""
        if (text.isNotEmpty() || desc.isNotEmpty() || node.isClickable) {
            val r = Rect()
            node.getBoundsInScreen(r)
            Log.i(
                "AutoRead.Dump",
                "${"  ".repeat(depth)}text='$text' desc='$desc' click=${node.isClickable} " +
                    "cls=${node.className} bounds=[${r.left},${r.top}][${r.right},${r.bottom}]"
            )
        }
        for (i in 0 until node.childCount) {
            walk(node.getChild(i), depth + 1)
        }
    }
}
