package com.autoread.ui

import com.autoread.R
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.method.ScrollingMovementMethod
import android.util.TypedValue
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import com.autoread.audio.VirtualMic
import com.autoread.core.BuildInfo
import com.autoread.core.ShellElevation
import com.autoread.service.AutoAccessibilityService
import com.autoread.service.OverlayService
import com.autoread.task.AutomationTask
import com.autoread.task.ChaoxingWordTask
import com.autoread.task.DialogueRunner
import com.autoread.task.ParagraphRunner
import com.autoread.task.TaskRegistry
import com.autoread.task.WordRunner
class MainActivity : DockActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var adapter: TaskAdapter
    private var selectedTaskId: String? = null

    private val refreshTask = object : Runnable {
        override fun run() {
            refreshStatus()
            adapter.refresh()
            handler.postDelayed(this, 1200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            subtitle = "自动化工具 · ${BuildInfo.buildTag(this@MainActivity)}"
        }

        adapter = TaskAdapter(
            TaskRegistry.tasks,
            onToggle = { task ->
                if (task.isRunning()) {
                    task.stop()
                } else {
                    task.start(this)
                    toast("已启动：${task.title}\n请切到目标 App 页面")
                }
                handler.postDelayed({ refreshStatus(); adapter.refresh() }, 300)
            },
            onLog = { task -> showLog(task) },
            onSettings = { task ->
                val target = when (task.id) {
                    "chaoxing-dialogue" -> DialogueSettingsActivity::class.java
                    "chaoxing-paragraph" -> ParagraphSettingsActivity::class.java
                    else -> WordSettingsActivity::class.java
                }
                startActivity(Intent(this, target).putExtra("task_id", task.id))
            },
            // 点卡片本身 = 选定这个任务；悬浮窗的「开始」执行它
            onSelect = { task ->
                selectedTaskId = task.id
                getSharedPreferences("autoread_overlay", MODE_PRIVATE)
                    .edit().putString("task_id", task.id).apply()
                adapter.selectedTaskId = task.id
                adapter.refresh()
                // 同步悬浮窗上的任务名
                sendBroadcast(
                    Intent(TaskRegistry.ACTION_TASK_CHANGED)
                        .setPackage(packageName)
                        .putExtra(TaskRegistry.EXTRA_TASK_ID, task.id)
                )
            }
        )
        selectedTaskId = getSharedPreferences("autoread_overlay", MODE_PRIVATE)
            .getString("task_id", null) ?: TaskRegistry.tasks.firstOrNull()?.id
        adapter.selectedTaskId = selectedTaskId

        findViewById<RecyclerView>(R.id.task_list).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
        }

        // 调试入口：am start -n com.autoread/.ui.MainActivity --es autorun dialogue [--ez dry true]
        when (intent?.getStringExtra("autorun")) {
            "word" -> {
                toast("自动启动：单词跟读")
                WordRunner.start(this, dryRun = false)
            }
            "paragraph" -> {
                toast("自动启动：段落朗读")
                ParagraphRunner.start(this)
            }
            "dialogue" -> {
                toast("自动启动：情景对话")
                DialogueRunner.start(this, dryRun = intent.getBooleanExtra("dry", false))
            }
        }

        findViewById<MaterialButton>(R.id.btn_shizuku).setOnClickListener {
            if (ShellElevation.shizukuPermitted()) {
                toast("Shizuku 权限已授予")
            } else if (ShellElevation.shizukuAlive()) {
                runCatching { Shizuku.requestPermission(0) }
                toast("请在弹窗中允许 Shizuku 权限")
            } else {
                toast("Shizuku 未运行，请先启动 Shizuku")
            }
        }

        findViewById<MaterialButton>(R.id.btn_a11y).setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .onFailure { toast("无法打开无障碍设置") }
        }

        findViewById<MaterialButton>(R.id.btn_overlay_perm).setOnClickListener {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }.onFailure { toast("无法打开悬浮窗设置") }
        }

        findViewById<MaterialButton>(R.id.btn_test_mic).apply {
            text = if (VirtualMic.isHealthy()) "停止" else "自检"
            setOnClickListener {
                if (VirtualMic.isHealthy()) {
                    VirtualMic.stop()
                    toast("虚拟麦克风已停止")
                    refreshStatus()
                } else {
                    // 残留的死轨先清掉再自检，否则 start() 会以为已经部署好了
                    if (VirtualMic.isDeployed) VirtualMic.stop()
                    selfTestMic()
                }
            }
        }

        findViewById<MaterialButton>(R.id.btn_overlay).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                toast("请先授予悬浮窗权限")
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                }
                return@setOnClickListener
            }
            startForegroundService(Intent(this, OverlayService::class.java))
            toast("悬浮窗已启动")
        }

        findViewById<DockBar>(R.id.dock).select(DockBar.Tab.HOME)

        findViewById<TextView>(R.id.text_build).text =
            "AutoRead · ${BuildInfo.buildTag(this)}"

        requestBasicPermissions()
        handleIntent(intent)
        handler.post(refreshTask)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra("run", false)) {
            ChaoxingWordTask.start(this)
            toast("已启动学习通单词跟读")
        }
        if (intent.getBooleanExtra("overlay", false)) {
            runCatching { startForegroundService(Intent(this, OverlayService::class.java)) }
        }
    }

    private fun requestBasicPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 100)
        }
    }

    private fun refreshStatus() {
        setDot(
            R.id.dot_shizuku,
            when {
                ShellElevation.shizukuPermitted() -> Status.OK
                ShellElevation.shizukuAlive() -> Status.WARN
                else -> Status.ERROR
            }
        )
        findViewById<TextView>(R.id.text_shizuku).text = when {
            ShellElevation.shizukuPermitted() -> "已授权"
            ShellElevation.shizukuAlive() -> "未授权"
            else -> "未运行"
        }
        findViewById<MaterialButton>(R.id.btn_shizuku).apply {
            if (ShellElevation.shizukuPermitted()) {
                visibility = android.view.View.GONE
            } else {
                visibility = android.view.View.VISIBLE
                text = if (ShellElevation.shizukuAlive()) "授权" else "启动"
            }
        }

        val a11y = AutoAccessibilityService.instance != null
        setDot(R.id.dot_a11y, if (a11y) Status.OK else Status.ERROR)
        findViewById<TextView>(R.id.text_a11y).text = if (a11y) "已连接" else "未开启"

        val overlay = Settings.canDrawOverlays(this)
        setDot(R.id.dot_overlay, if (overlay) Status.OK else Status.ERROR)
        findViewById<TextView>(R.id.text_overlay).text = if (overlay) "已授权" else "未授权"

        // 用健康状态而不是部署标记：身份失效后轨道已死，显示"已启动"会误导
        // （实际跑起来分数恒在 10 分上下，因为喂进去的是静音）。
        val micOk = VirtualMic.isHealthy()
        val micStale = VirtualMic.isDeployed && !micOk
        when {
            micOk -> {
                setDot(R.id.dot_mic, Status.OK)
                findViewById<TextView>(R.id.text_mic).text = "已启动"
            }
            micStale -> {
                setDot(R.id.dot_mic, Status.ERROR)
                findViewById<TextView>(R.id.text_mic).text = "已失效，需重启"
            }
            else -> {
                setDot(R.id.dot_mic, Status.WARN)
                findViewById<TextView>(R.id.text_mic).text = "未启动"
            }
        }
    }

    private enum class Status { OK, WARN, ERROR }

    private fun setDot(viewId: Int, status: Status) {
        val color = when (status) {
            Status.OK -> ContextCompat.getColor(this, R.color.ok_green)
            Status.WARN -> ContextCompat.getColor(this, R.color.warn_amber)
            Status.ERROR -> ContextCompat.getColor(this, R.color.err_red)
        }
        findViewById<android.view.View>(viewId).backgroundTintList =
            ColorStateList.valueOf(color)
    }

    private fun showLog(task: AutomationTask) {
        val textView = TextView(this).apply {
            setPadding(48, 32, 48, 32)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = android.graphics.Typeface.MONOSPACE
            movementMethod = ScrollingMovementMethod()
            setTextIsSelectable(true)
            text = "等待日志…"
        }
        val scroll = ScrollView(this).apply {
            addView(textView)
            layoutParams = android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.density * 340).toInt()
            )
        }
        val buffer = StringBuilder()
        task.recentLogs().forEach { buffer.append(it).append('\n') }
        if (buffer.isNotEmpty()) textView.text = buffer
        val listener: (String) -> Unit = { line ->
            runOnUiThread {
                buffer.append(line).append('\n')
                if (buffer.length > 20000) buffer.delete(0, buffer.length - 20000)
                textView.text = buffer
            }
        }
        task.addLogListener(listener)
        MaterialAlertDialogBuilder(this)
            .setTitle(task.title)
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .setNeutralButton("复制全部") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("AutoRead log", buffer.toString()))
                toast("日志已复制到剪贴板")
            }
            .setOnDismissListener { task.removeLogListener(listener) }
            .show()
    }

    private fun selfTestMic() {
        scope.launch {
            toast("正在准备虚拟麦克风…")
            val ok = ShellElevation.elevate(this@MainActivity, scope)
            if (!ok) {
                toast("提权失败，请检查 Shizuku")
                return@launch
            }
            val result = VirtualMic.start(this@MainActivity)
            if (result.isFailure) {
                // 提权标记可能已过期，作废后下次重新提权
                ShellElevation.invalidate()
                toast("虚拟麦启动失败：${result.exceptionOrNull()?.message}")
                return@launch
            }
            VirtualMic.playTone(440.0, 1.5)
            delay(1800)
            VirtualMic.stop()
            // 不 release：保持身份，避免下次运行还要重新提权、也避免录音时失效。
            refreshStatus()
            toast("自检完成：已播放 1.5 秒测试音")
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        handler.removeCallbacks(refreshTask)
        super.onDestroy()
    }
}
