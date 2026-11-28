package com.autoread

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private val logBuffer = StringBuilder()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }

        status = TextView(this).apply {
            textSize = 15f
            text = "状态：未初始化"
        }
        logView = TextView(this).apply {
            textSize = 12f
            movementMethod = ScrollingMovementMethod()
            setTextIsSelectable(true)
        }

        root.addView(status)
        root.addView(button("① 请求 Shizuku 权限") { requestShizuku() })
        root.addView(button("② 提权并启动虚拟麦") { elevateAndStart() })
        root.addView(button("③ 播放 440Hz 测试音 2s") {
            MicInjector.playTone(440.0, 2.0)
            log("测试音已排入队列")
        })
        root.addView(button("④ 自检录音 1.5s（RMS）") { selfTest() })
        root.addView(button("⑤ 自动读单词 · 空跑（只识别不提交）") {
            Runner.start(this@MainActivity, dryRun = true)
            log("空跑已启动，请切到学习通跟读页")
        })
        root.addView(button("⑥ 自动读单词 · 正式") {
            Runner.start(this@MainActivity, dryRun = false)
            log("正式流程已启动，请切到学习通跟读页")
        })
        root.addView(button("⑦ 停止") { Runner.stop() })
        root.addView(button("⑧ 显示悬浮窗（开始/停止 + 日志）") { showOverlay() })
        root.addView(
            logView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        setContentView(ScrollView(this).apply { addView(root) })
        Runner.addLogListener(uiLogListener)

        if (!hasMicPermission()) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }

        if (intent?.getBooleanExtra("autotest", false) == true) {
            root.post { runAutotest() }
        }
        if (intent?.getBooleanExtra("dryrun", false) == true) {
            root.post { Runner.start(this, dryRun = true) }
        }
        if (intent?.getBooleanExtra("overlay", false) == true) {
            root.post { showOverlay() }
        }
        if (intent?.getBooleanExtra("run", false) == true) {
            val max = intent.getIntExtra("max", 0)
            root.post { Runner.start(this, dryRun = false, maxWords = max) }
        }

        refreshStatus()
        log("app started")
    }

    private val uiLogListener: (String) -> Unit = { line -> log(line) }

    private fun showOverlay() {
        log("showOverlay canDraw=${android.provider.Settings.canDrawOverlays(this)}")
        try {
            startForegroundService(android.content.Intent(this, OverlayService::class.java))
            log("startForegroundService ok")
        } catch (e: Exception) {
            log("startForegroundService 失败: $e")
        }
        if (!android.provider.Settings.canDrawOverlays(this)) {
            runCatching {
                startActivity(
                    android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:$packageName")
                    )
                )
            }
        }
    }

    override fun onDestroy() {
        Runner.removeLogListener(uiLogListener)
        super.onDestroy()
    }

    private fun button(text: String, action: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            setOnClickListener { action() }
        }

    private fun refreshStatus() {
        val shizuku = when {
            !Elevation.shizukuAlive() -> "Shizuku 未运行"
            Elevation.shizukuPermitted() -> "Shizuku 已授权"
            else -> "Shizuku 未授权"
        }
        val a11y = if (AutoAccessibilityService.instance != null) "无障碍已连接" else "无障碍未连接"
        status.text = "状态：$shizuku ｜ $a11y ｜ 提权=${Elevation.isElevated} ｜ 虚拟麦=${MicInjector.isDeployed} ｜ ${AppInfo.buildTag(this)}"
    }

    private fun requestShizuku() {
        if (!Elevation.shizukuAlive()) {
            log("Shizuku 未运行，请先启动 Shizuku")
            return
        }
        if (Elevation.shizukuPermitted()) {
            log("Shizuku 权限已授予")
            return
        }
        runCatching { Shizuku.requestPermission(0) }
            .onSuccess { log("已请求 Shizuku 权限，请在弹窗中允许") }
            .onFailure { log("请求 Shizuku 权限失败: $it") }
    }

    private fun elevateAndStart() {
        scope.launch {
            status.text = "状态：正在提权…"
            log("开始 Shizuku 提权")
            val elevated = Elevation.elevate(this@MainActivity, scope)
            if (!elevated) {
                status.text = "状态：提权失败"
                log("提权失败：检查 Shizuku 是否运行、是否已授权")
                return@launch
            }
            log("提权成功（已 adopt shell 权限）")
            val result = MicInjector.start(this@MainActivity)
            if (result.isSuccess) {
                status.text = "状态：虚拟麦已启动"
                log("虚拟麦已部署：48kHz / 16bit / mono")
            } else {
                status.text = "状态：虚拟麦启动失败"
                log("虚拟麦启动失败: ${result.exceptionOrNull()?.message}")
            }
            refreshStatus()
        }
    }

    private fun selfTest() {
        if (!hasMicPermission()) {
            log("缺少录音权限")
            return
        }
        Thread({
            val minBuf = AudioRecord.getMinBufferSize(
                MicInjector.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val record = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                MicInjector.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, 19200)
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                runOnUiThread { log("AudioRecord 初始化失败") }
                return@Thread
            }
            record.startRecording()
            val buf = ShortArray(4800)
            var total = 0
            var sumSquares = 0.0
            val deadline = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < deadline) {
                val n = record.read(buf, 0, buf.size)
                if (n > 0) {
                    for (i in 0 until n) {
                        val v = buf[i].toDouble()
                        sumSquares += v * v
                    }
                    total += n
                }
            }
            record.stop()
            record.release()
            val rms = if (total > 0) sqrt(sumSquares / total) else 0.0
            runOnUiThread { log("自检录音 RMS=%.0f (samples=%d)".format(rms, total)) }
        }, "self-test").start()
    }

    private fun runAutotest() {
        scope.launch {
            log("autotest: begin")
            if (!Elevation.shizukuPermitted()) {
                runCatching { Shizuku.requestPermission(0) }
                log("autotest: 等待 Shizuku 授权…")
                delay(3000)
            }
            val elevated = Elevation.elevate(this@MainActivity, scope)
            log("autotest: elevate=$elevated")
            if (!elevated) return@launch
            val started = MicInjector.start(this@MainActivity)
            log("autotest: mic=${started.isSuccess} ${started.exceptionOrNull()?.message ?: ""}")
            delay(500)
            MicInjector.playTone(440.0, 5.0)
            log("autotest: tone playing")
            delay(500)
            selfTest()
            delay(2000)
            MicInjector.stop()
            log("autotest: done")
            refreshStatus()
        }
    }

    private fun hasMicPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun log(message: String) {
        val line = "[${timeFormat.format(Date())}] $message"
        android.util.Log.i("AutoRead", line)
        runOnUiThread {
            logBuffer.append(line).append('\n')
            if (logBuffer.length > 20000) {
                logBuffer.delete(0, logBuffer.length - 20000)
            }
            logView.text = logBuffer
        }
    }
}
