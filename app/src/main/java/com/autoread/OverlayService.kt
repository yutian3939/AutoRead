package com.autoread

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 悬浮窗：开始/停止 + 最近几条日志。
 * 需要 SYSTEM_ALERT_WINDOW 权限（设置里开启，或 adb appops）。
 */
class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private var root: LinearLayout? = null
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private val main = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>()

    private val logListener: (String) -> Unit = { line -> main.post { appendLog(line) } }

    override fun onCreate() {
        super.onCreate()
        startForeground(2, buildNotification())
        android.util.Log.i("AutoRead.Overlay", "canDrawOverlays=${Settings.canDrawOverlays(this)}")
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        buildOverlay()
        Runner.addLogListener(logListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Runner.removeLogListener(logListener)
        root?.let { runCatching { windowManager.removeView(it) } }
        root = null
        super.onDestroy()
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun buildNotification(): Notification {
        val channelId = "autoread_overlay"
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, "AutoRead 悬浮窗", NotificationManager.IMPORTANCE_MIN)
            )
        }
        return Notification.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("AutoRead 悬浮窗")
            .setContentText("控制自动读单词")
            .setOngoing(true)
            .build()
    }

    private fun buildOverlay() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(215, 18, 18, 18))
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        }

        val title = TextView(this).apply {
            text = "AutoRead · ${AppInfo.installStamp(this@OverlayService)}"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }

        statusView = TextView(this).apply {
            text = if (Runner.isRunning()) "运行中" else "已停止"
            setTextColor(Color.parseColor("#FFBDBDBD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val startBtn = Button(this).apply {
            text = "开始"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setOnClickListener {
                statusView.text = "运行中…"
                appendLog("点击开始")
                Runner.start(applicationContext, dryRun = false)
            }
        }
        val stopBtn = Button(this).apply {
            text = "停止"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setOnClickListener {
                Runner.stop()
                statusView.text = "已停止"
            }
        }
        val closeBtn = Button(this).apply {
            text = "×"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setOnClickListener { stopSelf() }
        }
        row.addView(startBtn)
        row.addView(stopBtn)
        row.addView(closeBtn)

        logView = TextView(this).apply {
            setTextColor(Color.parseColor("#FFAED581"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            maxLines = 6
            text = ""
        }

        panel.addView(title)
        panel.addView(statusView)
        panel.addView(row)
        panel.addView(
            logView,
            LinearLayout.LayoutParams(dp(300f), LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16f)
            y = dp(180f)
        }

        var downX = 0f
        var downY = 0f
        panel.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX - params.x
                    downY = event.rawY - params.y
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (event.rawX - downX).toInt()
                    params.y = (event.rawY - downY).toInt()
                    runCatching { windowManager.updateViewLayout(panel, params) }
                    true
                }
                else -> false
            }
        }

        try {
            windowManager.addView(panel, params)
            root = panel
            android.util.Log.i("AutoRead.Overlay", "overlay added")
        } catch (e: Exception) {
            android.util.Log.e("AutoRead.Overlay", "addView failed", e)
            stopSelf()
        }
    }

    private fun appendLog(line: String) {
        lines.addLast(line)
        while (lines.size > 6) lines.removeFirst()
        logView.text = lines.joinToString("\n")
        statusView.text = if (Runner.isRunning()) "运行中" else "已停止"
    }
}
