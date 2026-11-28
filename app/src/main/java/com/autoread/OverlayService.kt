package com.autoread

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * 悬浮窗：开始/停止 + 可滚动的日志。
 * 顶部整条为拖动区；需要 SYSTEM_ALERT_WINDOW 权限。
 */
class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private var root: LinearLayout? = null
    private lateinit var statusView: TextView
    private lateinit var taskLabel: TextView
    private lateinit var logView: TextView
    private var selectedTaskId: String = ""
    private var logScroll: ScrollView? = null
    private val main = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>()

    private val logListener: (String) -> Unit = { line -> main.post { appendLog(line) } }

    override fun onCreate() {
        super.onCreate()
        startForeground(2, buildNotification())
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        selectedTaskId = getSharedPreferences("autoread_overlay", MODE_PRIVATE)
            .getString("task_id", "") ?: ""
        buildOverlay()
        LogBus.addListener(logListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        LogBus.removeListener(logListener)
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
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("AutoRead 悬浮窗")
            .setContentText("控制自动读单词")
            .setOngoing(true)
            .build()
    }

    private fun buildOverlay() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@OverlayService, R.drawable.bg_overlay)
            setPadding(dp(14f), dp(6f), dp(14f), dp(14f))
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12f)
            y = dp(150f)
        }

        val dragHandle = DragHandleView(this).apply {
            onDrag = { dx, dy ->
                params.x += dx.toInt()
                params.y += dy.toInt()
                runCatching { windowManager.updateViewLayout(panel, params) }
            }
        }
        panel.addView(
            dragHandle,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(30f))
        )

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val title = TextView(this).apply {
            text = "AutoRead"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
        }

        statusView = TextView(this).apply {
            text = "已停止"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setPadding(dp(9f), dp(3f), dp(9f), dp(3f))
            background = ContextCompat.getDrawable(this@OverlayService, R.drawable.bg_pill_idle)
        }

        val close = ImageButton(this).apply {
            setImageResource(R.drawable.ic_close)
            background = null
            imageAlpha = 170
            setOnClickListener { stopSelf() }
        }

        titleRow.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        titleRow.addView(statusView)
        titleRow.addView(
            close,
            LinearLayout.LayoutParams(dp(34f), dp(34f)).apply { marginStart = dp(6f) }
        )

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10f), 0, dp(10f))
        }

        val startBtn = Button(this).apply {
            text = "▶  开始"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            background = ContextCompat.getDrawable(this@OverlayService, R.drawable.bg_btn_start)
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            stateListAnimator = null
            setOnClickListener {
                val task = selectedTask()
                setStatus(true)
                appendLog("开始：${task.title}")
                task.start(applicationContext)
            }
        }

        val stopBtn = Button(this).apply {
            text = "■  停止"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            background = ContextCompat.getDrawable(this@OverlayService, R.drawable.bg_btn_stop)
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            stateListAnimator = null
            setOnClickListener {
                TaskRegistry.tasks.forEach { runCatching { it.stop() } }
                setStatus(false)
            }
        }

        buttonRow.addView(
            startBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        buttonRow.addView(
            stopBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8f)
            }
        )

        logView = TextView(this).apply {
            setTextColor(Color.parseColor("#CDE7D3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            setLineSpacing(dp(2f).toFloat(), 1f)
            setTextIsSelectable(true)
        }

        logScroll = ScrollView(this).apply {
            background = ContextCompat.getDrawable(this@OverlayService, R.drawable.bg_log)
            isFillViewport = true
            addView(logView)
        }

        taskLabel = TextView(this).apply {
            setTextColor(Color.parseColor("#B9D8C4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(0, dp(6f), 0, dp(2f))
            setOnClickListener { cycleTask() }
        }

        panel.addView(titleRow)
        panel.addView(taskLabel)
        panel.addView(buttonRow)
        updateTaskLabel()
        panel.addView(
            logScroll,
            LinearLayout.LayoutParams(dp(300f), dp(132f))
        )

        try {
            windowManager.addView(panel, params)
            root = panel
        } catch (e: Exception) {
            android.util.Log.e("AutoRead.Overlay", "addView failed", e)
            stopSelf()
        }
    }

    private fun selectedTask(): AutomationTask =
        TaskRegistry.tasks.firstOrNull { it.id == selectedTaskId } ?: TaskRegistry.tasks[0]

    private fun anyTaskRunning(): Boolean =
        TaskRegistry.tasks.any { runCatching { it.isRunning() }.getOrDefault(false) }

    private fun cycleTask() {
        val tasks = TaskRegistry.tasks
        if (tasks.isEmpty()) return
        val idx = tasks.indexOfFirst { it.id == selectedTaskId }.coerceAtLeast(0)
        val next = tasks[(idx + 1) % tasks.size]
        selectedTaskId = next.id
        getSharedPreferences("autoread_overlay", MODE_PRIVATE)
            .edit().putString("task_id", next.id).apply()
        updateTaskLabel()
    }

    private fun updateTaskLabel() {
        taskLabel.text = "任务：${selectedTask().title}（点切换）"
    }

    private fun setStatus(running: Boolean) {
        statusView.text = if (running) "运行中" else "已停止"
        statusView.setBackgroundResource(
            if (running) R.drawable.bg_pill_running else R.drawable.bg_pill_idle
        )
    }

    private fun appendLog(line: String) {
        lines.addLast(line)
        while (lines.size > 100) lines.removeFirst()
        logView.text = lines.joinToString("\n")
        setStatus(anyTaskRunning())
        logScroll?.post { logScroll?.fullScroll(View.FOCUS_DOWN) }
    }
}
