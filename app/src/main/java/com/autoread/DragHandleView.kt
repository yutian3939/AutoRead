package com.autoread

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/**
 * 悬浮窗顶部的拖动条：自己处理触摸（叶子 View，事件不会被容器吞掉），
 * 并把位移回调给悬浮窗去更新 WindowManager.LayoutParams。
 */
class DragHandleView(context: Context) : View(context) {

    var onDrag: ((dx: Float, dy: Float) -> Unit)? = null

    private var lastX = 0f
    private var lastY = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x80FFFFFF.toInt()
    }
    private val rect = RectF()

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.rawX
                lastY = event.rawY
                isPressed = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                onDrag?.invoke(event.rawX - lastX, event.rawY - lastY)
                lastX = event.rawX
                lastY = event.rawY
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = dp(40f)
        val h = dp(4f)
        val left = (width - w) / 2f
        val top = (height - h) / 2f
        rect.set(left, top, left + w, top + h)
        canvas.drawRoundRect(rect, h / 2f, h / 2f, paint)
    }

    private fun dp(v: Float): Float =
        v * resources.displayMetrics.density
}
