package com.autoread

import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 自动读单词：读屏取词 → 取发音 → 长按"长按说话" → 等自动翻页 → 必要时手势翻页兜底。
 */
object Runner {
    private const val TAG = "AutoRead.Runner"
    private const val TARGET_PKG = "com.chaoxing.mobile"

    @Volatile
    private var running = false

    @Volatile
    var dryRun: Boolean = true

    @Volatile
    var maxWords: Int = 0

    private var thread: Thread? = null

    @Volatile
    var logger: ((String) -> Unit)? = null

    fun isRunning(): Boolean = running

    fun start(context: Context, dryRun: Boolean, maxWords: Int = 0) {
        if (running) return
        this.dryRun = dryRun
        this.maxWords = maxWords
        running = true
        thread = Thread({ loop(context.applicationContext) }, "word-runner").apply { start() }
    }

    fun stop() {
        running = false
        log("已停止")
    }

    private data class Page(
        val word: String?,
        val index: Int,
        val total: Int,
        val button: Rect?,
        val texts: List<String>
    )

    private fun loop(ctx: Context) {
        runCatching { ctx.startForegroundService(Intent(ctx, KeepAliveService::class.java)) }
        log("启动（${if (dryRun) "空跑" else "正式"}模式）。请把学习通跟读页切到前台。")
        var lastWord: String? = null
        var unchanged = 0
        var submitted = 0

        if (!dryRun) {
            if (!Elevation.isElevated) {
                log("未提权，尝试 Shizuku 提权…")
                val ok = kotlinx.coroutines.runBlocking {
                    Elevation.elevate(
                        ctx,
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
                    )
                }
                if (!ok) {
                    log("提权失败（检查 Shizuku），停止")
                    running = false
                    return
                }
            }
            if (!MicInjector.isDeployed) {
                val r = MicInjector.start(ctx)
                if (r.isFailure) {
                    log("虚拟麦启动失败: ${r.exceptionOrNull()?.message}")
                    running = false
                    return
                }
            }
        }

        while (running) {
            val svc = AutoAccessibilityService.instance
            if (svc == null) {
                if (Elevation.isElevated) ensureAccessibility(ctx)
                log("无障碍服务未连接")
                sleep(1000)
                continue
            }

            val page = readPage(svc)
            if (page.word == null) {
                sleep(700)
                continue
            }

            if (page.word == lastWord) {
                unchanged++
            } else {
                unchanged = 0
            }
            lastWord = page.word

            log("单词=${page.word} 进度=${page.index}/${page.total} 按钮=${page.button?.let { "${it.centerX()},${it.centerY()}" } ?: "未找到(用兜底坐标)"}")

            if (dryRun) {
                sleep(2500)
                if (unchanged > 3) {
                    log("空跑：页面未变化，结束")
                    break
                }
                continue
            }

            if (unchanged > 6) {
                log("连续多次未识别到新词，停止")
                break
            }

            val pcm = Pronouncer.pcm(ctx, page.word)
            if (pcm == null || pcm.isEmpty()) {
                log("发音获取失败：${page.word}")
                turnPage(svc, page)
                sleep(1200)
                continue
            }

            val holdMs = ((pcm.size * 1000L) / MicInjector.SAMPLE_RATE + 700L).coerceIn(2500L, 5000L)
            val width = svc.resources.displayMetrics.widthPixels
            val height = svc.resources.displayMetrics.heightPixels
            val x = page.button?.centerX() ?: (width / 2)
            val y = page.button?.centerY() ?: (height * 79 / 100)

            log("播放发音 ${pcm.size} 采样，长按 ${holdMs}ms @($x,$y)")
            MicInjector.playPcm(pcm)
            sleep(50)
            longPress(svc, x, y, holdMs)
            sleep(holdMs + 400)

            val advanced = waitAdvance(svc, page.word, 5000)
            if (advanced) {
                log("已自动翻页")
            } else {
                log("未自动翻页（可能 <80），手势翻页")
                turnPage(svc, page)
            }
            submitted++
            if (maxWords > 0 && submitted >= maxWords) {
                log("已处理 $submitted 个词，结束")
                break
            }
            sleep(900)
        }

        running = false
        log("运行结束")
    }

    private fun readPage(svc: AutoAccessibilityService): Page {
        val root = svc.rootInActiveWindow
        val entries = ArrayList<Pair<String, Rect>>()
        collect(root, entries)

        val texts = entries.map { it.first }
        val progress = texts.firstNotNullOfOrNull { t ->
            Regex("(\\d{1,3})\\s*/\\s*(\\d{1,3})").find(t)?.let {
                it.groupValues[1].toInt() to it.groupValues[2].toInt()
            }
        } ?: (0 to 0)

        val wordCandidates = entries.filter { (t, _) ->
            t.length in 2..40 &&
                t.matches(Regex("[A-Za-z][A-Za-z'’\\- ]{0,39}")) &&
                !t.contains("\\d".toRegex()) &&
                t.none { it in CJK } &&
                t.none { it in IPA }
        }.sortedByDescending { it.second.width() }

        val button = entries.firstOrNull { it.first.contains("长按说话") || it.first == "按住说话" }?.second

        return Page(
            word = if (progress.second > 0) wordCandidates.firstOrNull()?.first else null,
            index = progress.first,
            total = progress.second,
            button = button,
            texts = texts
        )
    }

    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<Pair<String, Rect>>) {
        if (node == null) return
        val t = node.text?.toString()?.trim()
        if (!t.isNullOrEmpty()) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0 && r.bottom > 0) out.add(t to r)
        }
        for (i in 0 until node.childCount) {
            collect(node.getChild(i), out)
        }
    }

    private fun longPress(svc: AutoAccessibilityService, x: Int, y: Int, durationMs: Long) {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        svc.dispatchGesture(gesture, null, null)
    }

    private fun turnPage(svc: AutoAccessibilityService, page: Page) {
        val mx = svc.resources.displayMetrics.widthPixels
        val my = svc.resources.displayMetrics.heightPixels
        val path = Path().apply {
            moveTo(mx * 0.85f, my * 0.45f)
            lineTo(mx * 0.15f, my * 0.45f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 260)
        svc.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun waitAdvance(svc: AutoAccessibilityService, oldWord: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && running) {
            sleep(250)
            val p = readPage(svc)
            if (p.word != null && p.word != oldWord) return true
        }
        return false
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    @Volatile
    private var lastEnsureA11y = 0L

    /** 提权后可用 WRITE_SECURE_SETTINGS 把无障碍服务重新写回系统列表。 */
    private fun ensureAccessibility(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastEnsureA11y < 3000) return
        lastEnsureA11y = now

        val expected = ctx.packageName + "/" + AutoAccessibilityService::class.java.name
        val cr = ctx.contentResolver
        val current = Settings.Secure.getString(
            cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: ""
        if (current.split(':').any { it == expected }) {
            log("无障碍在系统列表中，等待绑定")
            return
        }
        val next = if (current.isBlank()) expected else "$current:$expected"
        val a = runCatching {
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next)
        }.isSuccess
        val b = runCatching {
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        }.isSuccess
        log("已重新启用无障碍服务 putString=$a putInt=$b")
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        logger?.invoke(msg)
    }

    private val CJK = "的一是了我不人在他有这个上们来到时大地为子中你说生国年着就那和要她出也得里后自以会家可下而过天去能对小多然于心学么之都好看起发当没成只如事把还用第样道想作种开美总从无情己面最女但现前些所同日手又行意动方期它头经长儿回位分爱老因很给名法间斯知世什两次使身者被高已亲其进此话常与活正感".toSet()
    private val IPA = "ˈˌəɪʊɛɔæɑɒʌɜθðʃʒŋɹɾʌː".toSet()
}
