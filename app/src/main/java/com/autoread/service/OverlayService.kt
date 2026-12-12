package com.autoread.service

import com.autoread.R
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.animation.ValueAnimator
import android.graphics.Typeface
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import kotlin.math.roundToInt
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.autoread.core.LogBus
import com.autoread.task.AutomationTask
import com.autoread.task.TaskRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
/**
 * 悬浮窗：开始/停止 + 可滚动的日志。
 * 顶部整条为拖动区；需要 SYSTEM_ALERT_WINDOW 权限。
 */
class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private var root: LinearLayout? = null
    private lateinit var panel: LinearLayout
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var statusView: TextView
    private lateinit var taskLabel: TextView
    private lateinit var logView: TextView
    private lateinit var expandedGroup: LinearLayout
    private lateinit var collapsedGroup: LinearLayout
    private lateinit var dragRow: LinearLayout
    private lateinit var ball: View
    private lateinit var toggleBtn: ImageButton
    private var collapsed = false

    /** 用户拖动后的纵向位置；null 表示还没拖过，仍按垂直居中摆放。 */
    private var panelY: Int? = null
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var ballMoved = false
    private val touchSlop by lazy { android.view.ViewConfiguration.get(this).scaledTouchSlop }
    /** 展开态窗口宽度：手机屏幕宽度的 90% */
    private val panelWidth by lazy { (resources.displayMetrics.widthPixels * 0.9f).toInt() }
    private val ballWindow by lazy { dp(50f) + dp(12f) }
    private var settleAnim: ValueAnimator? = null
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
        live = this
        LogBus.addListener(logListener)
        // 主页切换任务后要同步悬浮窗上的任务名
        registerReceiver(
            taskChangedReceiver,
            android.content.IntentFilter(TaskRegistry.ACTION_TASK_CHANGED),
            android.content.Context.RECEIVER_NOT_EXPORTED
        )
    }

    /** 主页选定任务后，同步悬浮窗上的任务名。 */
    private val taskChangedReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            val id = intent?.getStringExtra(TaskRegistry.EXTRA_TASK_ID).orEmpty()
            if (id.isEmpty()) return
            selectedTaskId = id
            updateTaskLabel()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        runCatching { unregisterReceiver(taskChangedReceiver) }
        LogBus.removeListener(logListener)
        root?.let { runCatching { windowManager.removeView(it) } }
        root = null
        if (live === this) live = null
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
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@OverlayService, R.drawable.bg_overlay)
            setPadding(dp(14f), dp(6f), dp(14f), dp(14f))
        }

        params = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (resources.displayMetrics.widthPixels - panelWidth) / 2
            y = dp(150f)
        }

        val dragHandle = DragHandleView(this).apply {
            onDrag = { dx, dy ->
                settleAnim?.cancel()
                params.x += dx.toInt()
                params.y += dy.toInt()
                runCatching { windowManager.updateViewLayout(panel, params) }
            }
            // 松手后只把横向拉回屏幕居中，纵向停在用户拖到的位置
            onDragEnd = { moved ->
                if (moved) {
                    val h = if (panel.height > 0) panel.height else dp(240f)
                    panelY = params.y.coerceIn(0, (screenH() - h).coerceAtLeast(0))
                    animateTo((screenW() - panelWidth) / 2, panelY ?: params.y)
                }
            }
        }

        // 左上角箭头：默认朝上表示已展开，点击收起
        toggleBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_chevron_up)
            background = null
            imageAlpha = 170
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
            setOnClickListener { setCollapsed(!collapsed) }
        }

        dragRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dragRow.addView(toggleBtn, LinearLayout.LayoutParams(dp(26f), dp(26f)))
        dragRow.addView(
            dragHandle,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        )
        panel.addView(
            dragRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(30f))
        )

        val body = FrameLayout(this)

        expandedGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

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
            setOnClickListener { startSelected() }
        }

        val stopBtn = Button(this).apply {
            text = "■  停止"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            background = ContextCompat.getDrawable(this@OverlayService, R.drawable.bg_btn_stop)
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            stateListAnimator = null
            setOnClickListener { stopAll() }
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
        }

        expandedGroup.addView(titleRow)
        expandedGroup.addView(taskLabel)
        expandedGroup.addView(buttonRow)
        updateTaskLabel()
        expandedGroup.addView(
            logScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(132f)
            )
        )

        // 收起态：只有一颗悬浮球，颜色表示运行情况；点球还原窗口，拖动球可移动位置
        ball = View(this).apply {
            background = ContextCompat.getDrawable(this@OverlayService, R.drawable.bg_ball_idle)
            setOnTouchListener { _, event -> handleBallTouch(event) }
        }
        collapsedGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            addView(ball, LinearLayout.LayoutParams(dp(50f), dp(50f)))
        }

        body.addView(expandedGroup)
        body.addView(collapsedGroup)
        panel.addView(body)

        try {
            windowManager.addView(panel, params)
            root = panel
            // 首次布局完成后固定居中
            afterPanelLayout { snapToCenter() }
        } catch (e: Exception) {
            android.util.Log.e("AutoRead.Overlay", "addView failed", e)
            stopSelf()
        }
    }

    private fun afterPanelLayout(action: () -> Unit) {
        panel.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
            ) {
                panel.removeOnLayoutChangeListener(this)
                action()
            }
        })
    }

    private fun screenW(): Int = resources.displayMetrics.widthPixels

    private fun screenH(): Int = resources.displayMetrics.heightPixels

    /**
     * 展开态锚点：横向始终屏幕居中，纵向用 [panelY]（用户拖到哪就停在哪），
     * 没拖过时默认垂直居中。
     */
    private fun centerAnchor(): Pair<Int, Int> {
        val h = if (panel.height > 0) panel.height else dp(240f)
        val centeredY = (screenH() - h) / 2
        val y = (panelY ?: centeredY).coerceIn(0, (screenH() - h).coerceAtLeast(0))
        return (screenW() - panelWidth) / 2 to y
    }

    /** 收起态锚点：贴最近一侧边缘，左右各留 5% 屏宽，上下不超出 5%~95% 屏高 */
    private fun ballAnchor(): Pair<Int, Int> {
        val size = ballWindow
        val marginX = (screenW() * 0.05f).toInt()
        val marginY = (screenH() * 0.05f).toInt()
        val centerX = params.x + size / 2
        val x = if (centerX <= screenW() / 2) marginX else screenW() - marginX - size
        val y = params.y.coerceIn(marginY, (screenH() - marginY - size).coerceAtLeast(marginY))
        return x to y
    }

    private fun snapToCenter() {
        val (x, y) = centerAnchor()
        params.x = x
        params.y = y
        runCatching { windowManager.updateViewLayout(panel, params) }
    }

    /** 带弹性阻尼的回正动画 */
    private fun animateTo(targetX: Int, targetY: Int) {
        val fromX = params.x
        val fromY = params.y
        if (fromX == targetX && fromY == targetY) return
        settleAnim?.cancel()
        settleAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420L
            interpolator = OvershootInterpolator(1.6f)
            addUpdateListener { animator ->
                val f = animator.animatedValue as Float
                params.x = (fromX + (targetX - fromX) * f).roundToInt()
                params.y = (fromY + (targetY - fromY) * f).roundToInt()
                runCatching { windowManager.updateViewLayout(panel, params) }
            }
            start()
        }
    }

    /**
     * 展开/收起：直接切换，无过渡动画。球停在窗口原位置（不移动窗口坐标）。
     */
    private fun setCollapsed(value: Boolean) {
        if (value == collapsed || !this::expandedGroup.isInitialized) return
        settleAnim?.cancel()
        collapsed = value

        if (value) {
            params.width = ballWindow
            dragRow.visibility = View.GONE
            panel.background = null
            panel.setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
            expandedGroup.visibility = View.GONE
            collapsedGroup.visibility = View.VISIBLE
            runCatching { windowManager.updateViewLayout(panel, params) }
            // 球吸附到最近的左右边缘
            val (x, y) = ballAnchor()
            animateTo(x, y)
        } else {
            params.width = panelWidth
            dragRow.visibility = View.VISIBLE
            panel.background =
                ContextCompat.getDrawable(this@OverlayService, R.drawable.bg_overlay)
            panel.setPadding(dp(14f), dp(6f), dp(14f), dp(14f))
            expandedGroup.visibility = View.VISIBLE
            collapsedGroup.visibility = View.GONE
            runCatching { windowManager.updateViewLayout(panel, params) }
            // 布局完成后：横向回正居中，纵向沿用当前窗口位置（球在哪展开就在哪）
            afterPanelLayout {
                panelY = params.y
                val (x, y) = centerAnchor()
                animateTo(x, y)
                // 收起期间日志照常追加但不布局，展开后要立刻显示最新一行
                scrollLogToBottom()
            }
        }
    }

    /**
     * 悬浮球：拖动移动窗口，轻点还原窗口。
     */
    private fun handleBallTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                settleAnim?.cancel()
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = event.rawX
                lastRawY = event.rawY
                ballMoved = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!ballMoved &&
                    (kotlin.math.abs(event.rawX - downRawX) > touchSlop ||
                        kotlin.math.abs(event.rawY - downRawY) > touchSlop)
                ) {
                    ballMoved = true
                }
                if (ballMoved) {
                    params.x = (params.x + (event.rawX - lastRawX)).toInt()
                        .coerceIn(0, (screenW() - ballWindow).coerceAtLeast(0))
                    params.y = (params.y + (event.rawY - lastRawY)).toInt()
                        .coerceIn(0, (screenH() - ballWindow).coerceAtLeast(0))
                    runCatching { windowManager.updateViewLayout(panel, params) }
                }
                lastRawX = event.rawX
                lastRawY = event.rawY
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (ballMoved) {
                    // 松手后吸附回最近边缘
                    val (x, y) = ballAnchor()
                    animateTo(x, y)
                } else {
                    setCollapsed(false)
                }
                return true
            }
        }
        return false
    }

    private fun startSelected() {
        val task = selectedTask()
        setStatus(true)
        appendLog("开始：${task.title}")
        task.start(applicationContext)
        // 开始后自动收起成悬浮球，避免挡住学习通页面
        setCollapsed(true)
    }

    private fun stopAll() {
        TaskRegistry.tasks.forEach { runCatching { it.stop() } }
        setStatus(false)
    }

    /**
     * 把展开态面板挪开，别盖住 (x,y)。
     *
     * 为什么必须挪：手势与 `shell input` 都按屏幕坐标投递，最上层窗口先收到 ——
     * 落点在本应用面板上就被面板吃掉，学习通那边永远收不到点击，而且没有任何报错。
     * 实测「确认提交」的按钮正好被展开的面板盖住：自动化点不中，用户手点还会误触
     * 面板上的「停止」。
     *
     * 先尝试整体上移/下移一个面板高度（日志仍然看得见），挪不开才收起成小球。
     *
     * @return "moved" / "collapsed" / "none"（没挡着）。
     */
    fun moveAwayFrom(x: Int, y: Int): String {
        val latch = CountDownLatch(1)
        var result = "none"
        main.post {
            result = runCatching { doMoveAway(x, y) }.getOrDefault("none")
            latch.countDown()
        }
        // 自动化线程在等，最多 1.5 秒；超时就当没挪，调用方会自己判失效
        runCatching { latch.await(1500, TimeUnit.MILLISECONDS) }
        return result
    }

    /** 主线程执行；返回 "moved" / "collapsed" / "none"。 */
    private fun doMoveAway(x: Int, y: Int): String {
        if (!this::panel.isInitialized || !this::params.isInitialized) return "none"
        val h = if (panel.height > 0) panel.height else dp(240f)
        val w = if (panel.width > 0) panel.width else panelWidth
        fun covers(top: Int): Boolean =
            x >= params.x && x <= params.x + w && y >= top && y <= top + h

        if (!covers(params.y)) return "none"
        if (collapsed) return "none"   // 收起态只是一颗小球，挡不住按钮，不必动

        val margin = dp(12f)
        val limit = (screenH() - h).coerceAtLeast(0)
        val candidates = listOf(params.y - h - margin, params.y + h + margin, 0, limit)
        for (raw in candidates) {
            val top = raw.coerceIn(0, limit)
            if (!covers(top)) {
                params.y = top
                panelY = top
                runCatching { windowManager.updateViewLayout(panel, params) }
                return "moved"
            }
        }
        // 面板比屏幕还高（或目标正好在中间）：只能收起
        setCollapsed(true)
        return "collapsed"
    }

    private fun selectedTask(): AutomationTask =
        TaskRegistry.tasks.firstOrNull { it.id == selectedTaskId } ?: TaskRegistry.tasks[0]

    private fun anyTaskRunning(): Boolean =
        TaskRegistry.tasks.any { runCatching { it.isRunning() }.getOrDefault(false) }


    private fun updateTaskLabel() {
        taskLabel.text = "任务：${selectedTask().title}（在主页点卡片选用）"
    }

    private fun setStatus(running: Boolean) {
        val text = if (running) "运行中" else "已停止"
        statusView.text = text
        statusView.setBackgroundResource(
            if (running) R.drawable.bg_pill_running else R.drawable.bg_pill_idle
        )
        if (this::ball.isInitialized) {
            ball.setBackgroundResource(
                if (running) R.drawable.bg_ball_running else R.drawable.bg_ball_idle
            )
        }
    }

    private fun appendLog(line: String) {
        lines.addLast(line)
        while (lines.size > 100) lines.removeFirst()
        logView.text = lines.joinToString("\n")
        setStatus(anyTaskRunning())
        scrollLogToBottom()
    }

    /** 滚到最新一行（底部）。 */
    private fun scrollLogToBottom() {
        logScroll?.post { logScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    companion object {
        @Volatile
        private var live: OverlayService? = null

        /** 供自动化调用：点坐标前把面板挪开。返回 "moved" / "collapsed" / "none"。 */
        fun stepAside(x: Int, y: Int): String = live?.moveAwayFrom(x, y) ?: "none"
    }
}
