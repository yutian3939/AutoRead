package com.autoread

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.provider.Settings
import android.util.Log
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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

    /** 等「长按说话」恢复的上限。实测 1 秒内就会恢复，等太久只会白等。 */
    private const val SPEAK_WAIT_MS = 3_000L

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

    /** 是否跳过「等示范读音播完」。关掉（默认）时才需要等。 */
    @Volatile
    private var skipDemoWait: Boolean = false

    /** 兜底语音：评分低于该分数时临时换渠道重读；null 表示未启用。 */
    @Volatile
    private var fallbackScore: Double? = null

    /** 兜底语音渠道（[TtsEngine.PROVIDER_GLOBAL] 表示没选具体渠道）。 */
    @Volatile
    private var fallbackProvider: String = TtsEngine.PROVIDER_GLOBAL

    private var thread: Thread? = null

    /** 应用 Context，供翻页点击的 Shizuku 回退使用（applicationContext，不会泄漏）。 */
    private var appCtx: Context? = null

    fun recentLogLines(): List<String> = LogBus.recentLines()

    fun addLogListener(listener: (String) -> Unit) = LogBus.addListener(listener)

    fun removeLogListener(listener: (String) -> Unit) = LogBus.removeListener(listener)

    fun isRunning(): Boolean = running

    fun start(context: Context, dryRun: Boolean, maxWords: Int = 0) {
        if (running) return
        this.appCtx = context.applicationContext
        this.dryRun = dryRun
        this.maxWords = maxWords
        this.threshold = TaskSettings.minScore(context)
        this.reviewAfterComplete = TaskSettings.reviewAfterComplete(context)
        this.autoSubmit = TaskSettings.autoSubmit(context)
        this.skipDemoWait = TaskSettings.skipDemoWait(context)
        val fbProvider = TaskSettings.wordFallbackProvider(context)
        val fbScore = TaskSettings.wordFallbackScore(context)
        // 兜底必须真的选了渠道，且分数要低于通过阈值（否则通过判定已经先命中）
        this.fallbackProvider = fbProvider
        this.fallbackScore = fbScore.takeIf {
            TaskSettings.wordFallbackEnabled(context) &&
                fbProvider != TtsEngine.PROVIDER_GLOBAL &&
                it > 0 && it < threshold
        }
        log(
            "设置：最低分 ${threshold.toInt()}，回读=$reviewAfterComplete，" +
                "自动提交=$autoSubmit，跳过示范等待=$skipDemoWait，" +
                "兜底=" + (
                fallbackScore?.let { "${it.toInt()} 分以下改用「${providerLabel(fbProvider)}」" }
                    ?: "关闭"
                )
        )
        running = true
        thread = Thread({ loop(context.applicationContext) }, "word-runner").apply { start() }
    }

    /**
     * 停止：只置标志 + 打断休眠，让线程尽快醒来退出。
     *
     * 之前只置 running=false，线程仍卡在 sleep(12 秒) 里，醒来后还会照常执行
     * 完当前这一步（比如再翻一页）才退出，表现就是「点了停止还在动」。
     * 另外悬浮窗会 stopAll() 把所有任务都停一遍，所以日志要去重。
     */
    fun stop() {
        if (!running) return
        running = false
        thread?.interrupt()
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
                    // 未开启「继续读」：检测到完成就结束，提交统一由收尾逻辑处理
                    log("检测到「你已完成全部练习」")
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
                    submitted++
                    if (limitReached(submitted)) break
                    // 已经是最后一词就直接结束，不要再去翻页
                    if (p2.index >= p2.total) {
                        log("已到最后一词，结束")
                        break
                    }
                    turnPage(svc, p2.index)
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
                if (skipDemoWait) {
                    log("新词准备：TTS ${fetchMs}ms，已跳过示范等待")
                } else {
                    val remain = TaskSettings.WORD_DEMO_WAIT_MS - fetchMs
                    if (remain > 0) sleep(remain)
                    log("新词准备：TTS ${fetchMs}ms，示范等待 ${remain.coerceAtLeast(0)}ms")
                }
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
                // 只有「用户按了停止」才会走到这里；单次读不上不应该终止整个流程
                log("该词没读上，跳到下一个")
                skipWord(svc, "本轮没读上")
            }
        }

        // 统一收尾：读完所有词后检测「已完成」提示，有就提交
        finalizeSubmission(ctx)
        running = false
        log("运行结束")
    }

    /**
     * 收尾提交。规则（用户定义）：
     *  - 未开启「完成后继续往后读」：一旦检测到「你已完成全部练习」就提交；
     *  - 开启「完成后继续往后读」：等最后一词读完，再检测有没有该提示，有才提交。
     * 两种情况最终都汇聚到这里：先看当前页/整棵树有没有完成提示，有且开启了自动提交才提交。
     */
    private fun finalizeSubmission(ctx: Context) {
        if (dryRun) return
        if (!autoSubmit) {
            log("未开启自动提交，跳过")
            return
        }
        val svc = AutoAccessibilityService.instance ?: run {
            log("无障碍未连接，无法提交")
            return
        }
        // 未开启「继续读」：本应已经在中途提交过；这里只做兜底
        if (!hasCompletedHint(svc)) {
            log("页面没有「你已完成全部练习」提示，不提交")
            return
        }
        log("检测到「你已完成全部练习」，开始提交")
        submitCompletion(ctx, svc)
    }

    /** 整棵树里是否有「你已完成全部练习」。 */
    private fun hasCompletedHint(svc: AutoAccessibilityService): Boolean {
        val root = svc.rootInActiveWindow ?: return false
        val width = svc.resources.displayMetrics.widthPixels
        val entries = ArrayList<Pair<String, Rect>>()
        collect(root, entries, width)
        return entries.any { (t, _) -> t.contains("你已完成全部练习") }
    }

    private fun limitReached(submitted: Int): Boolean {
        if (maxWords > 0 && submitted >= maxWords) {
            log("已处理 $submitted 个词，结束")
            return true
        }
        return false
    }

    fun ensureEngine(ctx: Context): Boolean {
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

        // 默认渠道的发音；评分低于兜底线时本体原地换成兜底渠道的发音，
        // 只在本次调用（= 当前这个单词）内生效，下一个词由 loop 重新按默认渠道合成。
        var audio = pcm
        var switched = false
        var attempt = 0
        while (attempt < 3) {
            attempt++
            if (!running) return false
            val cur = readPage(svc)
            // 页面已经翻到别的词了：结束当前词的重复朗读
            // 页码变了、或者单词已换（翻页动画期间旧页页码还在屏幕上）都算已翻页
            if (hasAdvanced(svc, cur, page)) {
                log("页面已切换到第 ${cur.index} 词，结束当前词")
                return true
            }
            // 开启「完成后继续读」时，页面带着「已完成」横幅也要照常朗读
            if (cur.completed && expectAdvance && !reviewAfterComplete) return true
            if (cur.score != null && cur.score >= threshold) return true

            // 操作条按 text=长按说话 定位。
            // 上一轮录音结束后按钮会先消失一小会儿（页面在加载/评分），
            // 必须等它恢复再长按，否则会白白耗掉一次重试机会。
            val bx: Int
            val by: Int
            when (val wait = waitSpeakButton(svc, page, SPEAK_WAIT_MS)) {
                is SpeakWait.Ready -> {
                    bx = wait.rect.centerX()
                    by = wait.rect.centerY()
                }
                // 已翻页 / 已达标 / 用户停止：本词的重复朗读到此为止
                SpeakWait.Done -> return true
                // 按钮始终没回来：跳过这个词继续往后，绝不终止整个流程
                SpeakWait.GiveUp -> {
                    if (!expectAdvance) return true
                    skipWord(svc, "「长按说话」一直没出现")
                    return true
                }
            }

            val beforeSig = cur.texts.joinToString("|")
            val holdMs = ((audio.size * 1000L) / MicInjector.SAMPLE_RATE + 1000L)
                .coerceIn(3000L, 6000L)
            log("第 $attempt 次尝试 ${cur.word}：长按 ${holdMs}ms @($bx,$by)")
            MicInjector.playPcm(audio)
            sleep(60)
            longPress(svc, bx, by, holdMs)
            sleep(holdMs + 200)

            when (val outcome = waitScore(svc, page, beforeSig, 12_000)) {
                is Outcome.Advanced -> {
                    log("已自动翻页（≥ ${threshold.toInt()}）")
                    return true
                }
                is Outcome.LowScore -> {
                    if (!switched && fallbackScore?.let { outcome.score < it } == true) {
                        val t0 = System.currentTimeMillis()
                        val fb = Pronouncer.pcm(ctx, word, fallbackProvider)
                        if (fb != null) {
                            switched = true
                            audio = fb
                            // 换了发音相当于重新开始：再把 3 次机会给满
                            attempt = 0
                            log(
                                "得分 ${outcome.score} < 兜底线 ${fallbackScore!!.toInt()}，" +
                                    "临时改用「${providerLabel(fallbackProvider)}」重读" +
                                    "（合成 ${System.currentTimeMillis() - t0}ms，下一个词恢复默认渠道）"
                            )
                        } else {
                            log("兜底渠道「${providerLabel(fallbackProvider)}」合成失败，继续用默认渠道重读")
                        }
                    } else {
                        log("得分 ${outcome.score} < ${threshold.toInt()}，重读")
                    }
                }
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
        // 最后一轮读完不要立刻翻页：等评分落定（「长按说话」恢复）后再按真实分数决定。
        // 否则这一轮的分数还没刷新，达标了也会被误翻走。
        val settled = settlePage(svc, page)
        if (settled.index > 0 && settled.index != page.index) {
            log("已自动翻到第 ${settled.index} 词，不用手动翻")
            return true
        }
        settled.score?.let { s ->
            if (s >= threshold) {
                log("最后一次得分 $s ≥ ${threshold.toInt()}，不翻页")
                return true
            }
            log("最后一次得分 $s < ${threshold.toInt()}，未达标")
        }
        if (settled.total > 0 && settled.index >= settled.total) {
            log("最后一词未达标，结束")
            return true
        }
        log("3 次后仍未达到 ${threshold.toInt()} 分，翻页")
        turnPage(svc, settled.index)
        return true
    }

    /**
     * 是否已翻到别的页。
     *
     * 之前只比页码，轮播动画期间读到一次瞬时假页码就会误判成「已翻页」，
     * 于是该词的朗读被提前结束、日志还显示一切正常。现在要求：
     * 页码变化 + 单词也确实变了（单词拿不到时退化为两次读数一致的页码）。
     */
    private fun hasAdvanced(svc: AutoAccessibilityService, cur: Page, page: Page): Boolean {
        if (cur.index <= 0 || cur.index == page.index) return false
        if (cur.word != null && page.word != null && cur.word == page.word) return false
        sleep(60)
        val again = readProgressIndex(svc)
        return again == cur.index
    }
    /**
     * 等「长按说话」操作条恢复可用。
     *
     * 每次录音提交后，学习通会先隐藏操作条、跑一会儿评分，再把它恢复（实测 1 秒内就会回来）。
     *
     * 之前的实现有个隐蔽的坑：翻页/达标的判断和超时**都返回 null**，调用方一律当成
     * 「等不到按钮 → 该词放弃」。轮播动画里读到一次瞬时页码就会走到这条路，
     * 于是既不报翻页、也不报达标，直接放弃并终止整个流程。
     * 现在把每种结果分开返回，且翻页必须拿 DOM 验证（页码变了 + 单词也变了）才算数。
     */
    private sealed class SpeakWait {
        data class Ready(val rect: Rect) : SpeakWait()
        object Done : SpeakWait()
        object GiveUp : SpeakWait()
    }

    private fun waitSpeakButton(
        svc: AutoAccessibilityService,
        page: Page,
        timeoutMs: Long
    ): SpeakWait {
        val started = System.currentTimeMillis()
        val deadline = started + timeoutMs
        var waitedLogged = false
        var blankReads = 0

        fun usable(r: Rect?): Boolean = r != null && r.width() > 0 && r.height() > 0

        while (running && System.currentTimeMillis() < deadline) {
            val cur = readPage(svc)
            if (usable(cur.button)) {
                if (waitedLogged) {
                    log("「长按说话」已恢复（等了 ${System.currentTimeMillis() - started}ms）")
                }
                return SpeakWait.Ready(cur.button!!)
            }

            // 整棵树都读空了：不是按钮没恢复，是无障碍树没刷新，抖一下再来
            if (cur.index == 0 && cur.texts.isEmpty()) {
                blankReads++
                if (blankReads == 1) log("页面暂时读不到控件，刷新无障碍树后重试…")
                nudgeRefresh(svc)
                sleep(250)
                continue
            }

            // 真换词了才算翻页：页码变化 + 单词也变化，避免轮播动画的瞬时假页码
            if (cur.index > 0 && cur.index != page.index &&
                cur.word != null && cur.word != page.word
            ) {
                log("等待期间已翻到第 ${cur.index} 词（${cur.word}），结束当前词")
                return SpeakWait.Done
            }

            if (cur.score != null && cur.score >= threshold) {
                log("已有 ${cur.score} 分 ≥ ${threshold.toInt()}，不用重读")
                return SpeakWait.Done
            }

            if (!waitedLogged) {
                waitedLogged = true
                log("「长按说话」暂不可用，等待恢复…")
            }
            sleep(200)
        }
        if (!running) return SpeakWait.Done
        log("「长按说话」等了 ${System.currentTimeMillis() - started}ms 仍未恢复，重试本词")
        return SpeakWait.GiveUp
    }

    /** 跳过当前词往后翻，绝不因为单个词出问题就终止整个流程。 */
    private fun skipWord(svc: AutoAccessibilityService, reason: String) {
        if (!running) return
        val now = readPageFresh(svc)
        if (now.total > 0 && now.index >= now.total) {
            log("$reason，已是最后一词，结束")
            return
        }
        log("$reason，跳过第 ${now.index}/${now.total} 词往后读")
        turnPage(svc, now.index)
    }

    /** 完成后提交：回到完成页并点击「查看总结评价」。 */
    private fun submitCompletion(ctx: Context, svc: AutoAccessibilityService) {
        var guard = 0
        while (guard++ < 40 && running) {
            val p = readPageFresh(svc)
            if (p.completed) break
            if (!clickNextArrow(svc)) break
            sleep(1200)
        }
        sleep(900)
        // 「查看总结评价」在 WebView 里 ACTION_CLICK 会返回 true 却不跳转，
        // 所以这里坐标点击优先，并验证页面是否真的变化，未变就在按钮内上下微调重试。
        if (!tapTextVerified(svc, listOf("查看总结评价", "总结评价"))) {
            log("未点动「查看总结评价」，未提交")
            return
        }
        log("已点击「查看总结评价」提交")
        sleep(1500)
        if (tapTextVerified(svc, listOf("确认提交", "确认", "确定"))) {
            log("已点击确认提交")
        }
    }

    /**
     * 点 WebView 里的文字按钮：坐标点击（tap）优先，并对比点击前后的页面文本验证是否生效。
     *
     * 中心点没反应时在按钮内部上下偏移 30px 重试，全部无效才返回 false。
     */
    private fun tapTextVerified(svc: AutoAccessibilityService, texts: List<String>): Boolean {
        val root = svc.rootInActiveWindow ?: return false
        val width = svc.resources.displayMetrics.widthPixels
        for (text in texts) {
            val node = findTextNode(root, text, width) ?: continue
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() <= 0 || r.height() <= 0) continue
            val before = pageSignature(svc)
            val cx = r.centerX().toFloat()
            for (offset in intArrayOf(0, -30, 30)) {
                if (!tap(svc, cx, (r.centerY() + offset).toFloat())) continue
                sleep(1000)
                if (pageSignature(svc) != before) return true
                // 弹窗可能出现但文本签名相同，再单独看有没有确认按钮
                if (findTextNode(svc.rootInActiveWindow, "确认提交", width) != null) return true
            }
        }
        return false
    }

    /** 当前页面所有可见文本的签名，用来判断点击后页面是否真的变化。 */
    private fun pageSignature(svc: AutoAccessibilityService): String {
        val root = svc.rootInActiveWindow ?: return ""
        val width = svc.resources.displayMetrics.widthPixels
        val entries = ArrayList<Pair<String, Rect>>()
        collect(root, entries, width)
        return entries.joinToString("|") { it.first }
    }



    /**
     * 点控件：自定义 View 上 ACTION_CLICK 常返回 true 但页面没反应，
     * 所以按「无障碍点击 → 手势 → shell input tap」三级回退，与段落朗读一致。
     */
    private fun clickText(ctx: Context, svc: AutoAccessibilityService, texts: List<String>): Boolean {
        val root = svc.rootInActiveWindow ?: return false
        val screenWidth = svc.resources.displayMetrics.widthPixels
        for (t in texts) {
            val node = findTextNode(root, t, screenWidth) ?: continue
            if (activate(ctx, svc, node)) return true
        }
        return false
    }

    /**
     * 点击节点：无障碍 ACTION_CLICK → 手势 → shell，三级回退。
     *
     * @param skipSemantic 跳过前两级无障碍点击，直接用手势。翻页箭头在 WebView 上
     *   ACTION_CLICK 会「返回 true 但页面不动」，重试时要跳过它才有意义。
     */
    private fun activate(
        ctx: Context,
        svc: AutoAccessibilityService,
        node: AccessibilityNodeInfo,
        skipSemantic: Boolean = false
    ): Boolean {
        if (!skipSemantic) {
            if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                return true
            }
            var parent = node.parent
            var depth = 0
            while (parent != null && depth < 4) {
                if (parent.isClickable &&
                    runCatching { parent.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                ) {
                    return true
                }
                parent = parent.parent
                depth++
            }
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return false
        if (tap(svc, r.centerX().toFloat(), r.centerY().toFloat())) return true
        return shellTap(ctx, r.centerX(), r.centerY())
    }

    /**
     * 坐标点击：照搬 AutoTask / ParagraphRunner 的写法。
     *
     * 两个关键点（60ms + null 回调的旧写法在学习通 WebView 上完全不生效）：
     *  1. 时长用 ViewConfiguration.getTapTimeout()（约 100ms），太短会被当无效输入丢弃；
     *  2. 必须等 onCompleted / onCancelled 回调，不能派发后就当成功。
     */
    private fun tap(svc: AutoAccessibilityService, x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val duration = ViewConfiguration.getTapTimeout().toLong()
        val stroke = GestureDescription.StrokeDescription(path, 0, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val dispatched = svc.dispatchGesture(
            gesture,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok.set(true)
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    ok.set(false)
                    latch.countDown()
                }
            },
            null
        )
        if (!dispatched) return false
        latch.await(duration + 1500, TimeUnit.MILLISECONDS)
        return ok.get()
    }

    /** Shizuku shell 点击（与手动 adb input tap 等价）。 */
    private fun shellTap(ctx: Context, x: Int, y: Int): Boolean = runCatching {
        val exec = com.indidevs.android.shellom.integrations.shizuku.ShizukuExecutor(autoRequestPermission = false)
        kotlinx.coroutines.runBlocking { exec.execute("input tap $x $y") }.isSuccess
    }.getOrElse { false }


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
                // 已经是最后一词：不会有「下一页」了，直接算读完，不要空等
                if (page.total > 0 && page.index >= page.total) {
                    log("最后一词得分 ${outcome.score} ≥ ${threshold.toInt()}，读完")
                    return true
                }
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

    /**
     * 等本轮评分结果。
     *
     * 关键：**分数只有在「长按说话」恢复可用之后才可信**。
     *
     * 之前是每 400ms 读一次，一看到页面上有分数就返回。可上一轮的分数在整轮录音期间
     * 一直挂在页面上，于是新一轮刚按下、评分还没跑，就立刻读到上一轮的旧分数，
     * 判定「没达标 → 重读」，白白多读一遍，日志上表现为「每次都读到同一个低分」。
     *
     * 而「分数变了」这个判据也靠不住：两次读音都是 30.2 时文本签名完全一样。
     * 真正可靠的信号是操作条本身——录音结束后它会先消失（评分中）、再恢复，
     * 因此这里先等它消失，等它回来后读到的分数才是这一轮的。
     */
    private fun waitScore(
        svc: AutoAccessibilityService,
        page: Page,
        beforeSig: String,
        timeoutMs: Long
    ): Outcome {
        val start = System.currentTimeMillis()
        val deadline = start + timeoutMs
        var changed = false
        // 是否观察到「操作条消失」= 这一轮确实在重新评分
        var sawUnavailable = false
        var buttonReadySince = 0L
        while (System.currentTimeMillis() < deadline && running) {
            sleep(250)
            val p = readPage(svc)
            if (p.index != page.index) return Outcome.Advanced
            if (p.completed && !reviewAfterComplete) return Outcome.Advanced
            if (p.texts.any { it.contains("发音不清晰") || it.contains("请再读一遍") }) {
                return Outcome.Unclear
            }
            val sig = p.texts.joinToString("|")
            if (sig != beforeSig) changed = true

            val buttonReady = p.button != null && p.button.width() > 0
            if (!buttonReady) {
                // 评分进行中：此刻页面上的分数还是上一轮的，绝不能拿来用
                sawUnavailable = true
                buttonReadySince = 0L
                continue
            }
            if (buttonReadySince == 0L) buttonReadySince = System.currentTimeMillis()

            // 见到过「消失→恢复」就说明这轮评分跑完了；
            // 万一操作条一直没消失（评分极快），则以「文本已变化 + 按钮稳定 600ms」兜底
            val settled = sawUnavailable ||
                (changed && System.currentTimeMillis() - buttonReadySince >= 600)
            if (settled) {
                val s = p.score
                if (s != null) {
                    return if (s >= threshold) Outcome.HighScore(s) else Outcome.LowScore(s)
                }
                // 操作条回来了但评分还没写进无障碍树，继续等
            }
            // 按下后 4 秒既没消失也没变化 → 录音没登记，立即重试
            if (!changed && !sawUnavailable && System.currentTimeMillis() - start > 4000) {
                return Outcome.NotRegistered
            }
        }
        return Outcome.Timeout
    }

    /**
     * 等本轮评分落定（「长按说话」恢复）后重新读页。
     *
     * 最后一次尝试读完就立刻翻页是不对的：这一刻分数可能还没刷新，
     * 会出现「明明达标了还是被翻走」。先等页面稳定，再拿真实分数决定翻不翻。
     */
    private fun settlePage(
        svc: AutoAccessibilityService,
        page: Page,
        timeoutMs: Long = SPEAK_WAIT_MS
    ): Page {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (running && System.currentTimeMillis() < deadline) {
            val p = readPage(svc)
            // 已经翻到别的词：什么都不用做
            if (p.index > 0 && p.index != page.index) return p
            if (p.button != null && p.button.width() > 0) return p
            sleep(250)
        }
        return readPage(svc)
    }

    private fun waitAdvance(svc: AutoAccessibilityService, oldIndex: Int, timeoutMs: Long): Boolean {
        val start = System.currentTimeMillis()
        var lastNudge = 0L
        var pausedMs = 0L
        var awayLogged = false
        var lastFgCheck = 0L
        var chaoxingVisible = true
        var unchanged = 0
        while (running) {
            // 120ms 轮询页码：WebView 翻页时页码文本会先更新，多数情况下不必催刷新。
            sleep(120)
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
                pausedMs += 120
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
            // 纯轮询连续几次都读不到变化，才轻轻催一次刷新，避免屏幕持续抖动
            unchanged++
            if (unchanged >= 3 && now - lastNudge > 600) {
                nudgeRefresh(svc)
                lastNudge = now
                unchanged = 0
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

    /**
     * 读当前页。
     *
     * 关键改动：先按 resource-id=wordSwiper 锁定当前词的容器，只读它里面的节点。
     * 之前靠「同列过滤 + 宽度排序 + 排除 CJK/IPA」猜哪个是单词，遇到音标/释义排版变化就会读错，
     * 甚至把相邻页的分数当成当前页的（表现为「读单词总是识别到前一个」）。
     */
    private fun readPage(svc: AutoAccessibilityService): Page {
        val root = chaoxingRoot(svc) ?: return EMPTY_PAGE
        val width = svc.resources.displayMetrics.widthPixels

        // 只遍历一次：每个节点都要跨进程取 text / bounds，走四遍在节点多的页面上会慢一倍以上。
        var progress: Progress? = null
        var button: Rect? = null
        var buttonY = Int.MIN_VALUE
        var attempt: Int? = null
        var completed = false
        val texts = ArrayList<String>()
        val wordCandidates = ArrayList<Pair<String, Rect>>()

        fun walk(node: AccessibilityNodeInfo?, inSwiper: Boolean) {
            if (node == null) return
            val rid = node.viewIdResourceName.orEmpty()
            val swiper = inSwiper || rid.contains("wordSwiper", ignoreCase = true)
            val t = node.text?.toString()?.trim()
            // WebView 是横向轮播：所有词都在树里，只有当前页的节点完整落在屏幕内。
            // 必须同时过滤不可见节点和部分移出屏幕的相邻页，否则会读到上一页的分数。
            if (!t.isNullOrEmpty() && node.isVisibleToUser) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0 && r.left >= 0 && r.right <= width) {
                    texts.add(t)
                    if (progress == null) {
                        Regex("(\\d{1,3})\\s*/\\s*(\\d{1,3})").find(t)?.let {
                            val i = it.groupValues[1].toIntOrNull()
                            val n = it.groupValues[2].toIntOrNull()
                            if (i != null && n != null && n in 1..200) progress = Progress(i, n)
                        }
                    }
                    // 操作条：失败提示条里也有「再读一遍」，取最靠下的那个
                    if (t.contains("长按说话") || t.contains("按住说话") || t.contains("再读一遍")) {
                        if (r.centerY() > buttonY) {
                            buttonY = r.centerY()
                            button = r
                        }
                    }
                    if (t.contains("你已完成全部练习")) completed = true
                    if (attempt == null) {
                        Regex("第\\s*(\\d+)\\s*遍").find(t)?.let {
                            attempt = it.groupValues[1].toIntOrNull()
                        }
                    }
                    if (swiper && t.length in 2..40 &&
                        t.matches(Regex("[A-Za-z][A-Za-z'’\\- ]{0,39}")) &&
                        t.none { it in CJK } && t.none { it in IPA }
                    ) {
                        wordCandidates.add(t to r)
                    }
                }
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), swiper)
        }
        walk(root, false)

        val page = progress ?: Progress(0, 0)
        return Page(
            word = if (page.total > 0) {
                wordCandidates.maxByOrNull { it.second.width() }?.first
            } else {
                null
            },
            index = page.index,
            total = page.total,
            button = button,
            texts = texts,
            score = extractScore(texts),
            attempt = attempt,
            completed = completed
        )
    }

    private data class Progress(val index: Int, val total: Int)

    private val EMPTY_PAGE = Page(null, 0, 0, null, emptyList(), null, null, false)

    /** 取学习通的窗口根节点：活动窗口偶尔会变成悬浮窗/输入法，直接读会得到一个空页面。 */
    private fun chaoxingRoot(svc: AutoAccessibilityService): AccessibilityNodeInfo? {
        val active = svc.rootInActiveWindow
        if (active != null &&
            runCatching { active.packageName?.toString() }.getOrNull() == CHAOXING_PACKAGE
        ) {
            return active
        }
        for (w in svc.windows) {
            val pkg = runCatching { w.root?.packageName?.toString() }.getOrNull()
            if (pkg == CHAOXING_PACKAGE) w.root?.let { return it }
        }
        return active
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
        // 停止后绝不能再有任何页面操作：sleep 被打断唤醒时最容易踩到这条
        if (!running) return
        val beforePage = readPageFresh(svc)
        // 兜底：已经在最后一词就不再翻页
        if (beforePage.total > 0 && beforePage.index >= beforePage.total) {
            log("已到最后一词，不再翻页")
            return
        }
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

        // 优先点「下一页」箭头（Next slide），比滑动稳定。
        // 第一次走 activate 的无障碍点击（作者原逻辑）；它返回 true 却没翻页时，
        // 第二次跳过无障碍点击、直接用 activate 的手势级重试。
        for (i in 0 until 3) {
            val clicked = clickNextArrow(svc, skipSemantic = i > 0)
            if (!clicked) break
            clickedArrow = true
            sleep(1200)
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
            val back = clickPrevArrow(svc) || clickPrevArrow(svc, skipSemantic = true)
            if (!back) {
                swipeRight(svc, svc.resources.displayMetrics.widthPixels, svc.resources.displayMetrics.heightPixels)
            }
            sleep(1400)
            after = readPageFresh(svc).index
            guard++
        }
        log("手动翻页：$before → $after")
    }

    private fun clickNextArrow(svc: AutoAccessibilityService, skipSemantic: Boolean = false): Boolean =
        clickArrow(svc, "Next slide", skipSemantic)

    private fun clickPrevArrow(svc: AutoAccessibilityService, skipSemantic: Boolean = false): Boolean =
        clickArrow(svc, "Previous slide", skipSemantic)

    /** 翻页箭头复用 [activate] 的三级回退（无障碍点击 → 手势 → shell）。 */
    private fun clickArrow(
        svc: AutoAccessibilityService,
        desc: String,
        skipSemantic: Boolean = false
    ): Boolean {
        val root = svc.rootInActiveWindow ?: return false
        val metrics = svc.resources.displayMetrics
        val node = findArrowNode(root, desc, metrics.widthPixels, metrics.heightPixels)
            ?: return false
        val ctx = appCtx ?: return false
        return activate(ctx, svc, node, skipSemantic)
    }

    /**
     * 找可见的翻页箭头。
     *
     * 学习通页面里每个隐藏 slide 都带一套 Next/Previous slide 节点（实测一屏 40 个，多数 bounds 为 0），
     * 只取第一个容易点到隐藏按钮，导致「点了没反应」。这里要求可见 + 完全在屏内，并取面积最大的。
     */
    private fun findArrowNode(
        node: AccessibilityNodeInfo?,
        desc: String,
        screenWidth: Int,
        screenHeight: Int
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0
        fun walk(current: AccessibilityNodeInfo?) {
            if (current == null) return
            if (current.contentDescription?.toString() == desc && current.isVisibleToUser) {
                val r = Rect()
                current.getBoundsInScreen(r)
                val inScreen = r.width() > 0 && r.height() > 0 &&
                    r.left >= 0 && r.right <= screenWidth &&
                    r.top >= 0 && r.bottom <= screenHeight
                if (inScreen) {
                    val area = r.width() * r.height()
                    if (area > bestArea) {
                        best = current
                        bestArea = area
                    }
                }
            }
            for (i in 0 until current.childCount) walk(current.getChild(i))
        }
        walk(node)
        return best
    }

    /** 读页面前先轻点空白处刷新 WebView 无障碍树，再连读两次取后一次。 */
    /**
     * 读页面前先轻轻刷一下刷新 WebView 无障碍树。
     *
     * 以前每次都要连读两遍（躲开刷新中途的旧值），单次读页变轻后只读一遍，
     * 读不到页码时才补刷一次，省掉一半节点遍历。
     */
    private fun readPageFresh(svc: AutoAccessibilityService): Page {
        nudgeRefresh(svc)
        sleep(400)
        val page = readPage(svc)
        if (page.index > 0) return page
        nudgeRefresh(svc)
        sleep(400)
        return readPage(svc)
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
            lineTo(x, y - 20f)
            lineTo(x, y)
        }
        // 位移与时长都尽量小：40px/160ms 的抖动观感明显，20px/90ms 同样能触发 WebView 重排
        val stroke = GestureDescription.StrokeDescription(path, 0, 90)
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

    /**
     * 可中断休眠：被 stop() 打断时立刻返回，不再继续睡满剩下的时间。
     * 用 interrupt 而不是切碎成小段轮询，是为了让「停止」在任意长等待里都即时生效。
     */
    private fun sleep(ms: Long) {
        if (!running) return
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            // 停止时被打断：立刻返回，调用方紧接着会看到 running=false
        }
    }

    @Volatile
    private var lastEnsureA11y = 0L

    fun ensureAccessibility(ctx: Context) {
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

    /** 渠道代码 → UI 显示名，只用于日志。 */
    private fun providerLabel(provider: String): String {
        val i = TtsEngine.PROVIDER_VALUES.indexOf(provider)
        return if (i >= 0) TtsEngine.PROVIDER_LABELS[i] else provider
    }

    private val CJK = "的一是了我不人在他有这个上们来到时大地为子中你说生国年着就那和要她出也得里后自以会家可下而过天去能对小多然于心学么之都好看起发当没成只如事把还用第样道想作种开美总从无情己面最女但现前些所同日手又行意动方期它头经长儿回位分爱老因很给名法间斯知世什两次使身者被高已亲其进此话常与活正感".toSet()
    private val IPA = "ˈˌəɪʊɛɔæɑɒʌɜθðʃʒŋɹɾʌː".toSet()
}
