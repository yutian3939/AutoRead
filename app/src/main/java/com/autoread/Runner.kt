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
 * 自动读单词。
 *
 * 规则（按用户定义）：
 *  - 页面出现「你已完成全部练习」= 全部完成，停止，绝不点击「查看总结评价」（那是提交）
 *  - 当前单词已有分数且 >= 80：直接翻页跳过
 *  - 当前单词未读：长按朗读，出分后 <80 则翻页；>=80 等学习通自己翻页
 *  - 录音没有登记（页面仍显示未读）时立即重试，不长时间空等
 */
object Runner {
    private const val TAG = "AutoRead.Runner"
    private const val CHAOXING_PACKAGE = "com.chaoxing.mobile"
    private const val DEFAULT_MIN_SCORE = 80.0

    @Volatile
    private var running = false

    @Volatile
    private var threshold: Double = DEFAULT_MIN_SCORE

    @Volatile
    private var reviewAfterComplete: Boolean = false

    @Volatile
    private var autoSubmit: Boolean = false

    @Volatile
    var dryRun: Boolean = true

    @Volatile
    var maxWords: Int = 0

    private var thread: Thread? = null

    fun recentLogLines(): List<String> = LogBus.recentLines()

    fun addLogListener(listener: (String) -> Unit) = LogBus.addListener(listener)

    fun removeLogListener(listener: (String) -> Unit) = LogBus.removeListener(listener)

    fun isRunning(): Boolean = running

    fun start(context: Context, dryRun: Boolean, maxWords: Int = 0) {
        if (running) return
        this.dryRun = dryRun
        this.maxWords = maxWords
        this.threshold = TaskSettings.minScore(context)
        this.reviewAfterComplete = TaskSettings.reviewAfterComplete(context)
        this.autoSubmit = TaskSettings.autoSubmit(context)
        log("设置：最低分 ${threshold.toInt()}，回读=${reviewAfterComplete}，自动提交=$autoSubmit")
        running = true
        thread = Thread({ loop(context.applicationContext) }, "word-runner").apply { start() }
    }

    fun stop() {
        running = false
        log("已停止")
    }

    // ---------------------------------------------------------------- data

    private data class Page(
        val word: String?,
        val index: Int,
        val total: Int,
        val button: Rect?,
        val texts: List<String>,
        val score: Double?,
        val attempt: Int?,
        val completed: Boolean
    ) {
        val registered: Boolean get() = attempt != null || score != null
    }

    private sealed class Outcome {
        data object Advanced : Outcome()
        data object Unclear : Outcome()
        data object NotRegistered : Outcome()
        data class LowScore(val score: Double) : Outcome()
        data class HighScore(val score: Double) : Outcome()
        data object Timeout : Outcome()
    }

    // ---------------------------------------------------------------- main

    private fun loop(ctx: Context) {
        runCatching { ctx.startForegroundService(Intent(ctx, KeepAliveService::class.java)) }
        log("启动（${if (dryRun) "空跑" else "正式"}模式）。请把学习通跟读页切到前台。")

        var submitted = 0
        var continuedLogged = false
        var lastWordSeen: String? = null

        if (!dryRun) {
            if (!ensureEngine(ctx)) return
        }

        while (running) {
            val svc = AutoAccessibilityService.instance
            if (svc == null) {
                ensureAccessibility(ctx)
                var waited = 0
                while (waited < 6000 && AutoAccessibilityService.instance == null && running) {
                    sleep(400)
                    waited += 400
                }
                if (AutoAccessibilityService.instance == null) {
                    log("无障碍服务未连接")
                    sleep(1000)
                }
                continue
            }

            // 自动翻页后 WebView 无障碍树会滞后一页，先刷新再读，否则会读到上一个单词
            var page = readPageFresh(svc)
            if (page.word == null) {
                sleep(600)
                continue
            }

            if (page.completed) {
                if (!reviewAfterComplete) {
                    log("检测到「你已完成全部练习」")
                    if (!dryRun && autoSubmit) {
                        submitCompletion(svc)
                    } else {
                        log("停止（不自动提交）")
                    }
                    break
                }
                // 开启「完成后继续读」：忽略完成横幅，继续往后读
                if (!continuedLogged) {
                    continuedLogged = true
                    log("检测到「你已完成全部练习」，继续往后读…")
                }
            }

            if (dryRun) {
                log("单词=${page.word} 进度=${page.index}/${page.total} 分数=${page.score} 按钮=${page.button?.let { "${it.centerX()},${it.centerY()}" } ?: "兜底"} completed=${page.completed}")
                sleep(2000)
                continue
            }

            // 已经有分数：先等 650ms 复查，避免读到上一页残留的分数
            if (page.score != null) {
                sleep(650)
                val p2 = readPage(svc)
                if (p2.index != page.index ||
                    (p2.word != null && p2.word != page.word) ||
                    p2.score == null
                ) {
                    // 分数是上一页残留或页面正在切换，忽略这次读数
                    continue
                }
                val score = p2.score
                if (score >= threshold) {
                    log("第 ${p2.index}/${p2.total} 词 ${p2.word} 已有 $score 分 ≥ ${threshold.toInt()}，跳过")
                    turnPage(svc, p2.index)
                    submitted++
                    if (limitReached(submitted)) break
                    if (p2.index >= p2.total) {
                        log("已到最后一词，结束")
                        break
                    }
                    continue
                }
                log("第 ${p2.index}/${p2.total} 词 ${p2.word} 已有 $score 分 < ${threshold.toInt()}，重读")
                page = p2
            }

            // 未读 → 朗读：先取发音（网络/缓存），同时把等待示范读音的时间重叠进去
            val word = page.word!!
            val t0 = System.currentTimeMillis()
            val pcm = Pronouncer.pcm(ctx, word)
            val fetchMs = System.currentTimeMillis() - t0
            if (pcm == null) {
                log("发音获取失败：$word")
                sleep(800)
                continue
            }
            val newWord = word != lastWordSeen
            lastWordSeen = word
            if (newWord) {
                val remain = 1500L - fetchMs
                if (remain > 0) sleep(remain)
                log("新词准备：TTS ${fetchMs}ms，示范等待 ${remain.coerceAtLeast(0)}ms")
            }
            val wasLastWord = page.index >= page.total
            if (readWord(ctx, svc, page, pcm)) {
                submitted++
                if (limitReached(submitted)) break
                if (wasLastWord) {
                    log("已到最后一词，结束")
                    break
                }
            } else {
                log("连续 3 次没读上，停止（不翻页，避免漏读）")
                break
            }
        }

        running = false
        log("运行结束")
    }

    private fun limitReached(submitted: Int): Boolean {
        if (maxWords > 0 && submitted >= maxWords) {
            log("已处理 $submitted 个词，结束")
            return true
        }
        return false
    }

    private fun ensureEngine(ctx: Context): Boolean {
        // 麦克风已经部署过：写 PCM 不需要 shell 身份，不必再跑 instrumentation。
        // 反复提权会解绑无障碍服务，而 MIUI/HyperOS 上重绑经常不生效（表现为“无障碍服务未连接”）。
        if (MicInjector.isDeployed) {
            log("虚拟麦克风已在运行，跳过提权")
            return true
        }
        repeat(2) { attempt ->
            if (!Elevation.isElevated) {
                // 上一次运行的 instrumentation 可能还挂着，会让本次 adopt 静默失败：
                // 先作废旧身份再提权，保证每次都是干净的 adoption。
                Elevation.invalidate()
                sleep(400)
                log(if (attempt == 0) "未提权，尝试 Shizuku 提权…" else "重新提权…")
                val ok = kotlinx.coroutines.runBlocking {
                    Elevation.elevate(
                        ctx,
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
                    )
                }
                if (!ok) {
                    log("提权失败（检查 Shizuku），停止")
                    return false
                }
            }
            if (MicInjector.isDeployed) return true
            val r = MicInjector.start(ctx)
            if (r.isSuccess) {
                // 引擎部署完毕，结束 instrumentation 以恢复无障碍
                Elevation.release()
                sleep(1200)
                return true
            }
            log("虚拟麦启动失败: ${r.exceptionOrNull()?.message}")
            // isElevated 可能是过期的（instrumentation 已结束）：作废后重新提权再试一次
            Elevation.invalidate()
            // 等上一次 instrumentation 完全退出，再重新提权
            sleep(1500)
        }
        log("虚拟麦启动失败：提权未生效，请把 AutoRead 从最近任务划掉后重试")
        return false
    }

    // ---------------------------------------------------------------- read

    private fun readWord(
        ctx: Context,
        svc: AutoAccessibilityService,
        page: Page,
        pcm: ShortArray,
        expectAdvance: Boolean = true
    ): Boolean {
        val word = page.word ?: return false

        val holdMs = ((pcm.size * 1000L) / MicInjector.SAMPLE_RATE + 1000L).coerceIn(3000L, 6000L)

        repeat(3) { i ->
            if (!running) return false
            val cur = readPage(svc)
            // 页面已经翻到别的词了：结束当前词的重复朗读
            if (cur.index != page.index) {
                log("页面已切换到第 ${cur.index} 词，结束当前词")
                return true
            }
            // 开启「完成后继续读」时，页面带着「已完成」横幅也要照常朗读
            if (cur.completed && expectAdvance && !reviewAfterComplete) return true
            if (cur.score != null && cur.score >= threshold) return true

            val width = svc.resources.displayMetrics.widthPixels
            val height = svc.resources.displayMetrics.heightPixels
            val bx = cur.button?.centerX() ?: (width / 2)
            val by = cur.button?.centerY() ?: (height * 94 / 100)

            val beforeSig = cur.texts.joinToString("|")
            log("第 ${i + 1} 次尝试 ${cur.word}：长按 ${holdMs}ms @($bx,$by)")
            MicInjector.playPcm(pcm)
            sleep(60)
            longPress(svc, bx, by, holdMs)
            sleep(holdMs + 200)

            when (val outcome = waitScore(svc, page, beforeSig, 12_000)) {
                is Outcome.Advanced -> {
                    log("已自动翻页（≥ ${threshold.toInt()}）")
                    return true
                }
                is Outcome.LowScore -> log("得分 ${outcome.score} < ${threshold.toInt()}，重读")
                is Outcome.HighScore -> {
                    if (!expectAdvance) {
                        log("得分 ${outcome.score} ≥ ${threshold.toInt()}，通过")
                        return true
                    }
                    if (handleOutcome(svc, page, outcome)) return true
                }
                is Outcome.Unclear -> log("发音不清晰，重试")
                is Outcome.NotRegistered -> log("录音未登记，立即重试")
                is Outcome.Timeout -> log("12 秒内未出分，重试")
            }
        }
        if (!expectAdvance) {
            log("回读 3 次仍未达到 ${threshold.toInt()} 分，跳过该词")
            return true
        }
        log("3 次后仍未达到 ${threshold.toInt()} 分，翻页")
        turnPage(svc, readPage(svc).index)
        return true
    }

    /** 完成后提交：回到完成页并点击「查看总结评价」。 */
    private fun submitCompletion(svc: AutoAccessibilityService) {
        var guard = 0
        while (guard++ < 40 && running) {
            val p = readPageFresh(svc)
            if (p.completed) break
            if (!clickNextArrow(svc)) break
            sleep(1200)
        }
        sleep(900)
        val clicked = clickText(svc, listOf("查看总结评价", "总结评价"))
        if (!clicked) {
            log("未找到「查看总结评价」入口，未提交")
            return
        }
        log("已点击「查看总结评价」提交")
        sleep(1500)
        if (clickText(svc, listOf("确认提交", "确认", "确定"))) {
            log("已点击确认提交")
        }
    }

    private fun clickText(svc: AutoAccessibilityService, texts: List<String>): Boolean {
        val root = svc.rootInActiveWindow ?: return false
        val screenWidth = svc.resources.displayMetrics.widthPixels
        for (t in texts) {
            val node = findTextNode(root, t, screenWidth) ?: continue
            if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                return true
            }
            var parent = node.parent
            var depth = 0
            while (parent != null && depth < 3) {
                if (parent.isClickable &&
                    runCatching {
                        parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }.getOrDefault(false)
                ) {
                    return true
                }
                parent = parent.parent
                depth++
            }
        }
        return false
    }

    private fun findTextNode(
        node: AccessibilityNodeInfo?,
        text: String,
        screenWidth: Int
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val t = node.text?.toString()
        if (!t.isNullOrEmpty() && t.contains(text) && node.isVisibleToUser) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.left >= 0 && r.right <= screenWidth) return node
        }
        for (i in 0 until node.childCount) {
            val found = findTextNode(node.getChild(i), text, screenWidth)
            if (found != null) return found
        }
        return null
    }

    /** 全部完成后的回读：向前逐页检查，低于阈值的单词重新朗读。 */
    private fun reviewLowWords(ctx: Context, svc: AutoAccessibilityService) {
        log("开始回读低于 ${threshold.toInt()} 分的单词…")
        var guard = 0
        while (running && guard < 80) {
            guard++
            if (!clickPrevArrow(svc)) {
                log("没有上一页箭头，回读结束")
                break
            }
            sleep(1800)
            val p = readPageFresh(svc)
            val s = p.score
            if (s == null || s < threshold) {
                log("回读第 ${p.index} 词 ${p.word}（${s ?: "未读"}）")
                val word = p.word
                if (word != null) {
                    val pcm = Pronouncer.pcm(ctx, word)
                    if (pcm != null) {
                        readWord(ctx, svc, p, pcm, expectAdvance = false)
                    }
                }
                sleep(600)
            } else {
                log("跳过第 ${p.index} 词（$s）")
            }
            if (p.index <= 1) {
                log("已回读到第 1 词，回读结束")
                break
            }
        }
    }

    /** 按结果处理：返回 true 表示该词已处理完（已翻页或已自动前进）。 */
    private fun handleOutcome(svc: AutoAccessibilityService, page: Page, outcome: Outcome): Boolean {
        when (outcome) {
            is Outcome.Advanced -> {
                log("已自动翻页（≥ ${threshold.toInt()}）")
                return true
            }
            is Outcome.LowScore -> {
                log("得分 ${outcome.score} < ${threshold.toInt()}，重读")
                turnPage(svc, page.index)
                return true
            }
            is Outcome.HighScore -> {
                // 按用户要求：≥80 一律等学习通自己翻，绝不手动滑，避免"翻了两次"
                val waitMs = 30000L
                log("得分 ${outcome.score} ≥ ${threshold.toInt()}，等待学习通翻页（最多 ${waitMs / 1000} 秒）…")
                if (waitAdvance(svc, page.index, waitMs)) {
                    log("已自动翻页")
                    return true
                }
                log("30 秒仍未自动翻页：停止（不手动翻，避免重复翻页）")
                running = false
                return true
            }
            is Outcome.Unclear -> {
                log("提示发音不清晰，重试")
                return false
            }
            is Outcome.NotRegistered -> {
                log("录音未登记，重试")
                return false
            }
            is Outcome.Timeout -> {
                log("等待分数超时，重试")
                return false
            }
        }
    }

    // ---------------------------------------------------------------- waits

    private fun awaitRegistration(
        svc: AutoAccessibilityService,
        oldWord: String,
        oldIndex: Int,
        timeoutMs: Long
    ): Outcome {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && running) {
            sleep(300)
            val p = readPage(svc)
            if (p.index != oldIndex) return Outcome.Advanced
            if (p.score != null) return Outcome.HighScore(p.score).takeIf { it.score >= threshold }
                ?: Outcome.LowScore(p.score)
            if (p.attempt != null) return Outcome.Timeout // 占位，交由后续 waitScore
            if (p.completed) return Outcome.Advanced
        }
        return Outcome.NotRegistered
    }

    private fun waitScore(
        svc: AutoAccessibilityService,
        page: Page,
        beforeSig: String,
        timeoutMs: Long
    ): Outcome {
        val start = System.currentTimeMillis()
        val deadline = start + timeoutMs
        var changed = false
        while (System.currentTimeMillis() < deadline && running) {
            sleep(400)
            val p = readPage(svc)
            if (p.index != page.index) return Outcome.Advanced
            if (p.completed && !reviewAfterComplete) return Outcome.Advanced
            val sig = p.texts.joinToString("|")
            if (sig != beforeSig) changed = true
            if (p.texts.any { it.contains("发音不清晰") || it.contains("请再读一遍") }) {
                return Outcome.Unclear
            }
            val s = p.score
            if (s != null) {
                return if (s >= threshold) Outcome.HighScore(s) else Outcome.LowScore(s)
            }
            // 按下后 4 秒页面毫无变化 → 录音没登记，立即重试
            if (!changed && System.currentTimeMillis() - start > 4000) {
                return Outcome.NotRegistered
            }
        }
        return Outcome.Timeout
    }

    private fun waitAdvance(svc: AutoAccessibilityService, oldIndex: Int, timeoutMs: Long): Boolean {
        val start = System.currentTimeMillis()
        var lastNudge = 0L
        var pausedMs = 0L
        var awayLogged = false
        var lastFgCheck = 0L
        var chaoxingVisible = true
        while (running) {
            // 50ms 快轮询，只解析页码；WebView 无障碍树不会自己刷新，
            // 所以每 300ms 在空白处拖拽一下促使它更新
            sleep(50)
            val now = System.currentTimeMillis()
            // 学习通的自动翻页靠 WebView 里的定时器，页面不在前台时会被系统暂停。
            // 此时不计入等待时间，避免“明明没翻页却等到超时”。
            if (now - lastFgCheck > 500) {
                lastFgCheck = now
                // 用窗口列表判断学习通是否还在屏幕上：悬浮窗是 AutoRead 的窗口，
                // 但它不是全屏、也不会让学习通消失，因此不能只看 rootInActiveWindow。
                chaoxingVisible = svc.windows.any { win ->
                    runCatching { win.root?.packageName?.toString() }.getOrNull() == CHAOXING_PACKAGE
                }
            }
            if (!chaoxingVisible) {
                pausedMs += 50
                if (!awayLogged) {
                    awayLogged = true
                    log("学习通不在前台，暂停翻页计时，切回后继续等待")
                }
                continue
            }
            if (awayLogged) {
                awayLogged = false
                log("已回到学习通，继续等待翻页")
            }
            if (now - start - pausedMs > timeoutMs) return false
            if (now - lastNudge > 300) {
                nudgeRefresh(svc)
                lastNudge = now
            }
            val idx = readProgressIndex(svc)
            if (idx > 0 && idx != oldIndex) {
                // 二次确认，避免动画/隐藏节点造成的假页码
                sleep(60)
                val again = readProgressIndex(svc)
                if (again == idx) {
                    log("检测到自动翻页：$oldIndex → $idx（${System.currentTimeMillis() - start}ms）")
                    return true
                }
            }
        }
        val finalIdx = readProgressIndex(svc)
        return finalIdx > 0 && finalIdx != oldIndex
    }

    /** 轻量读取页码：只遍历文本节点找 "x/y"。 */
    private fun readProgressIndex(svc: AutoAccessibilityService): Int {
        val root = svc.rootInActiveWindow ?: return -1
        val screenWidth = svc.resources.displayMetrics.widthPixels
        return findProgressIn(root, screenWidth) ?: -1
    }

    private fun findProgressIn(node: AccessibilityNodeInfo?, screenWidth: Int): Int? {
        if (node == null) return null
        val t = node.text?.toString()
        if (!t.isNullOrEmpty() && node.isVisibleToUser) {
            Regex("(\\d{1,3})\\s*/\\s*(\\d{1,3})").find(t)?.let {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.left >= 0 && rect.right <= screenWidth) {
                    return it.groupValues[1].toIntOrNull()
                }
            }
        }
        for (i in 0 until node.childCount) {
            val r = findProgressIn(node.getChild(i), screenWidth)
            if (r != null) return r
        }
        return null
    }

    // ---------------------------------------------------------------- page

    private fun readPage(svc: AutoAccessibilityService): Page {
        val root = svc.rootInActiveWindow
        val screenWidth = svc.resources.displayMetrics.widthPixels
        val entries = ArrayList<Pair<String, Rect>>()
        collect(root, entries, screenWidth)

        // 先找到当前页的页码节点，用它的水平中心作为“本页锚点”
        val progressRegex = Regex("(\\d{1,3})\\s*/\\s*(\\d{1,3})")
        val progressEntry = entries.firstOrNull { (t, _) -> progressRegex.containsMatchIn(t) }
        val progress = progressEntry?.let { (t, _) ->
            progressRegex.find(t)?.let {
                it.groupValues[1].toInt() to it.groupValues[2].toInt()
            }
        } ?: (0 to 0)
        val anchorX = progressEntry?.second?.centerX() ?: -1

        // 轮播动画期间，上一页的节点也会短暂落在屏幕内；只保留与页码同列的节点
        val near = if (anchorX < 0) entries else entries.filter { (_, r) ->
            kotlin.math.abs(r.centerX() - anchorX) <= 90
        }

        val texts = near.map { it.first }

        val wordCandidates = near.filter { (t, _) ->
            t.length in 2..40 &&
                t.matches(Regex("[A-Za-z][A-Za-z'’\\- ]{0,39}")) &&
                !t.contains("\\d".toRegex()) &&
                t.none { it in CJK } &&
                t.none { it in IPA }
        }.sortedByDescending { it.second.width() }

        // 取屏幕最靠下的那一个。失败时学习通会弹出「发音不清晰，请再读一遍」之类的提示，
        // 文本同样包含「再读一遍」，按树顺序取第一个会按到提示条上（实测 y≈1855），
        // 真正的操作条在底部（y≈2359）。
        val button = entries
            .filter { (t, _) ->
                t.contains("长按说话") || t == "按住说话" || t.contains("再读一遍")
            }
            .maxByOrNull { (_, r) -> r.centerY() }
            ?.second

        val attempt = texts.firstNotNullOfOrNull {
            Regex("第\\s*(\\d+)\\s*遍").find(it)?.groupValues?.get(1)?.toIntOrNull()
        }
        val completed = texts.any { it.contains("你已完成全部练习") }

        return Page(
            word = if (progress.second > 0) wordCandidates.firstOrNull()?.first else null,
            index = progress.first,
            total = progress.second,
            button = button,
            texts = texts,
            score = extractScore(texts),
            attempt = attempt,
            completed = completed
        )
    }

    private fun collect(
        node: AccessibilityNodeInfo?,
        out: MutableList<Pair<String, Rect>>,
        screenWidth: Int
    ) {
        if (node == null) return
        val t = node.text?.toString()?.trim()
        // WebView 是横向轮播：所有词都在树里，只有当前页的节点完整落在屏幕内。
        // 必须同时过滤不可见节点和部分移出屏幕的相邻页，否则会读到上一页的分数。
        if (!t.isNullOrEmpty() && node.isVisibleToUser) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0 && r.left >= 0 && r.right <= screenWidth) {
                out.add(t to r)
            }
        }
        for (i in 0 until node.childCount) {
            collect(node.getChild(i), out, screenWidth)
        }
    }

    private fun extractScore(texts: List<String>): Double? {
        for (t in texts) {
            Regex("(\\d{1,3}(?:\\.\\d+)?)\\s*分").find(t)?.let { return it.groupValues[1].toDoubleOrNull() }
        }
        return null
    }

    // ---------------------------------------------------------------- gesture

    private fun longPress(svc: AutoAccessibilityService, x: Int, y: Int, durationMs: Long) {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        svc.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun turnPage(svc: AutoAccessibilityService, expectedIndex: Int = -1) {
        val beforePage = readPageFresh(svc)
        if (expectedIndex > 0 && beforePage.index != expectedIndex) {
            log("学习通已自动翻页（$expectedIndex→${beforePage.index}），不手动翻")
            return
        }
        if (beforePage.completed && !reviewAfterComplete) {
            log("检测到「你已完成全部练习」，停止（不自动提交）")
            return
        }
        val before = beforePage.index
        var after = before
        var clickedArrow = false

        // 优先点「下一页」箭头（Next slide），比滑动稳定
        for (i in 0 until 3) {
            if (!clickNextArrow(svc)) break
            clickedArrow = true
            sleep(1400)
            after = readPageFresh(svc).index
            if (after != before) break
        }

        if (after == before) {
            log(if (clickedArrow) "箭头未生效，改用滑动" else "未找到下一页箭头，改用滑动")
            swipeLeft(svc, svc.resources.displayMetrics.widthPixels, svc.resources.displayMetrics.heightPixels)
            sleep(1500)
            after = readPageFresh(svc).index
            if (after == before) {
                sleep(1000)
                after = readPageFresh(svc).index
            }
        }

        // 超翻修正：优先点「上一页」箭头
        var guard = 0
        while (after - before > 1 && guard < 2) {
            if (!clickPrevArrow(svc)) {
                swipeRight(svc, svc.resources.displayMetrics.widthPixels, svc.resources.displayMetrics.heightPixels)
            }
            sleep(1400)
            after = readPageFresh(svc).index
            guard++
        }
        log("手动翻页：$before → $after")
    }

    private fun clickNextArrow(svc: AutoAccessibilityService): Boolean =
        clickArrow(svc, "Next slide")

    private fun clickPrevArrow(svc: AutoAccessibilityService): Boolean =
        clickArrow(svc, "Previous slide")

    private fun clickArrow(svc: AutoAccessibilityService, desc: String): Boolean {
        val root = svc.rootInActiveWindow ?: return false
        val screenWidth = svc.resources.displayMetrics.widthPixels
        val node = findArrowNode(root, desc, screenWidth) ?: return false
        return runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
    }

    private fun findArrowNode(
        node: AccessibilityNodeInfo?,
        desc: String,
        screenWidth: Int
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.contentDescription?.toString() == desc) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0 && r.left >= 0 && r.right <= screenWidth) {
                return node
            }
        }
        for (i in 0 until node.childCount) {
            val found = findArrowNode(node.getChild(i), desc, screenWidth)
            if (found != null) return found
        }
        return null
    }

    /** 读页面前先轻点空白处刷新 WebView 无障碍树，再连读两次取后一次。 */
    private fun readPageFresh(svc: AutoAccessibilityService): Page {
        nudgeRefresh(svc)
        sleep(450)
        val p1 = readPage(svc)
        sleep(250)
        val p2 = readPage(svc)
        return if (p2.index != 0) p2 else p1
    }

    private fun swipeLeft(svc: AutoAccessibilityService, mx: Int, my: Int) {
        swipe(svc, mx * 0.83f, my * 0.45f, mx * 0.28f, my * 0.45f)
    }

    private fun swipeRight(svc: AutoAccessibilityService, mx: Int, my: Int) {
        swipe(svc, mx * 0.28f, my * 0.45f, mx * 0.83f, my * 0.45f)
    }

    /**
     * 促使 WebView 重新计算无障碍节点坐标。
     *
     * 学习通用 JS 自动翻页后，画面已经切到下一词，但无障碍树仍停留在上一页的坐标上；
     * 实测轻点不会触发重算，需要一次小幅拖拽。这里上下往返拖拽，净位移为 0。
     */
    private fun nudgeRefresh(svc: AutoAccessibilityService) {
        val (x, y) = freeGesturePoint(svc)
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x, y - 40f)
            lineTo(x, y)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 160)
        svc.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    /**
     * 选一个没有被 AutoRead 悬浮窗盖住的落点。
     *
     * 悬浮窗和 WebView 是不同窗口：拖拽落在悬浮窗上时，WebView 收不到 scroll 事件，
     * 无障碍树就不会刷新，于是既读不到新词，也检测不到自动翻页。
     */
    private fun freeGesturePoint(svc: AutoAccessibilityService): Pair<Float, Float> {
        val w = svc.resources.displayMetrics.widthPixels
        val h = svc.resources.displayMetrics.heightPixels
        val overlays = svc.windows.mapNotNull { win ->
            val pkg = runCatching { win.root?.packageName?.toString() }.getOrNull()
            if (pkg == svc.packageName) {
                android.graphics.Rect().also { win.getBoundsInScreen(it) }
            } else null
        }
        for (fy in floatArrayOf(0.72f, 0.80f, 0.30f, 0.20f)) {
            for (fx in floatArrayOf(0.5f, 0.25f, 0.75f)) {
                val x = w * fx
                val y = h * fy
                if (overlays.none { it.contains(x.toInt(), y.toInt()) }) return x to y
            }
        }
        return w * 0.5f to h * 0.72f
    }

    private fun swipe(
        svc: AutoAccessibilityService,
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float
    ) {
        val path = Path().apply {
            moveTo(fromX, fromY)
            lineTo(toX, toY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 500)
        svc.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    // ---------------------------------------------------------------- misc

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    @Volatile
    private var lastEnsureA11y = 0L

    private fun ensureAccessibility(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastEnsureA11y < 4000) return
        lastEnsureA11y = now

        val expected = ctx.packageName + "/" + AutoAccessibilityService::class.java.name
        val cr = ctx.contentResolver
        val current = Settings.Secure.getString(
            cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: ""
        val others = current.split(':').filter { it.isNotBlank() && it != expected }
        val off = others.joinToString(":")
        val on = if (off.isBlank()) expected else "$off:$expected"

        val exec = com.indidevs.android.shellom.integrations.shizuku.ShizukuExecutor(autoRequestPermission = false)
        val ok = runCatching {
            kotlinx.coroutines.runBlocking {
                exec.execute("settings put secure enabled_accessibility_services '$off'")
            }
            sleep(300)
            kotlinx.coroutines.runBlocking {
                val a = exec.execute("settings put secure enabled_accessibility_services '$on'")
                val b = exec.execute("settings put secure accessibility_enabled 1")
                a.isSuccess && b.isSuccess
            }
        }.getOrElse { false }
        log("通过 Shizuku 重绑无障碍 ok=$ok")
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        LogBus.emit(msg)
    }

    private val CJK = "的一是了我不人在他有这个上们来到时大地为子中你说生国年着就那和要她出也得里后自以会家可下而过天去能对小多然于心学么之都好看起发当没成只如事把还用第样道想作种开美总从无情己面最女但现前些所同日手又行意动方期它头经长儿回位分爱老因很给名法间斯知世什两次使身者被高已亲其进此话常与活正感".toSet()
    private val IPA = "ˈˌəɪʊɛɔæɑɒʌɜθðʃʒŋɹɾʌː".toSet()
}
