package com.autoread.task
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.autoread.a11y.A11yGestures
import com.autoread.a11y.A11yNodes
import com.autoread.a11y.A11ySession
import com.autoread.audio.MicEngine
import com.autoread.audio.TtsEngine
import com.autoread.audio.VirtualMic
import com.autoread.audio.WordAudio
import com.autoread.core.LogBus
import com.autoread.service.AutoAccessibilityService
import com.autoread.service.KeepAliveService
import com.autoread.settings.TaskSettings
/**
 * 自动读单词。
 *
 * 规则（按用户定义）：
 *  - 页面出现「你已完成全部练习」= 全部完成，停止，绝不点击「查看总结评价」（那是提交）
 *  - 当前单词已有分数且 >= 80：直接翻页跳过
 *  - 当前单词未读：长按朗读，出分后 <80 则翻页；>=80 等学习通自己翻页
 *  - 录音没有登记（页面仍显示未读）时立即重试，不长时间空等
 */
object WordRunner {
    private const val TAG = "AutoRead.Runner"
    private const val CHAOXING_PACKAGE = "com.chaoxing.mobile"
    private const val DEFAULT_MIN_SCORE = 80.0

    /** 等「长按说话」恢复的上限。实测 1 秒内就会恢复，等太久只会白等。 */
    private const val SPEAK_WAIT_MS = 3_000L

    /**
     * 同一个词连续取不到发音的次数上限，到上限就停。
     *
     * 音源本身缺词是正常情况（例如有道词典没有 equigenic，返回 HTTP 500），
     * 不需要为它加音源降级；但原先是 `sleep(800) + continue`，页面不会动，
     * 于是同一个词被无限重试、日志被刷爆。这里给个上限，超了就明确报错并停止，
     * 让人知道"这个词查不到"，而不是让流程假装还在跑。
     */
    private const val TTS_FAIL_LIMIT = 3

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

    /** 翻页箭头的优先点击方式（设置项，见 [TaskSettings.ArrowClick]）。 */
    @Volatile
    private var arrowPref: TaskSettings.ArrowClick = TaskSettings.ArrowClick.AUTO

    /** 同一词最多尝试次数（含首读）。 */
    @Volatile
    private var retryCount: Int = 3

    /** 备用语音渠道；空表示未选择。 */
    @Volatile
    private var altProvider: String = ""

    /** 重读时是否改用备用渠道。 */
    @Volatile
    private var altOnRetry: Boolean = false

    /** 从第几次尝试起改用备用渠道（2..N，含该次）。 */
    @Volatile
    private var altRetryStart: Int = 2

    /** 上次得分低于 [altLowScoreM] 时改用备用渠道。 */
    @Volatile
    private var altOnLowScore: Boolean = false

    /** 备用渠道的低分阈值 M。 */
    @Volatile
    private var altLowScoreM: Double = 60.0

    private var thread: Thread? = null

    /** 供手势的 shell 兜底通道使用（`input tap` 需要 Context）。 */
    @Volatile
    private var appCtx: Context? = null

    fun recentLogLines(): List<String> = LogBus.recentLines()

    fun addLogListener(listener: (String) -> Unit) = LogBus.addListener(listener)

    fun removeLogListener(listener: (String) -> Unit) = LogBus.removeListener(listener)

    fun isRunning(): Boolean = running

    fun start(context: Context, dryRun: Boolean, maxWords: Int = 0) {
        if (running) return
        // 同 DialogueRunner：上一轮线程没退干净时，它的 finish() 会把本轮 running 打回 false
        thread?.let { old ->
            if (old.isAlive) {
                old.interrupt()
                old.join(5_000)
            }
        }
        this.dryRun = dryRun
        this.maxWords = maxWords
        this.threshold = TaskSettings.minScore(context)
        this.reviewAfterComplete = TaskSettings.reviewAfterComplete(context)
        this.autoSubmit = TaskSettings.autoSubmit(context)
        this.skipDemoWait = TaskSettings.skipDemoWait(context)
        this.arrowPref = TaskSettings.arrowClick(context)
        this.retryCount = TaskSettings.wordRetryCount(context)
        this.altProvider = TaskSettings.wordAltProvider(context)
        this.altOnRetry = TaskSettings.wordAltOnRetry(context)
        this.altRetryStart = TaskSettings.wordAltRetryStart(context).coerceAtMost(this.retryCount)
        this.altOnLowScore = TaskSettings.wordAltOnLowScore(context)
        this.altLowScoreM = TaskSettings.wordAltLowScore(context)
        appCtx = context.applicationContext
        session = A11ySession(context.applicationContext, TAG) { running }
        log(
            "设置：最低分 ${threshold.toInt()}，回读=$reviewAfterComplete，" +
                "自动提交=$autoSubmit，跳过示范等待=$skipDemoWait，翻页点击=${arrowPref.label}，" +
                "最多尝试 $retryCount 次，备用渠道=${if (altProvider.isBlank()) "未选择" else TtsEngine.labelOf(altProvider)}" +
                "（重读第≥${altRetryStart.coerceAtMost(retryCount)}次=$altOnRetry，低分<${altLowScoreM.toInt()}=$altOnLowScore）"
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
        // 发音获取失败的连续计数（换词即重置），只用于避免对同一个词无限重试
        var ttsFailWord: String? = null
        var ttsFailCount = 0

        if (!dryRun) {
            if (!MicEngine.ensure(ctx, force = true, log = ::log)) return
        }

        while (running) {
            val svc = AutoAccessibilityService.instance
            if (svc == null) {
                A11ySession.ensureAccessibility(ctx)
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
                logArrowProbe(svc)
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
            val pcm = WordAudio.pcm(ctx, word)
            val fetchMs = System.currentTimeMillis() - t0
            if (pcm == null) {
                if (word == ttsFailWord) ttsFailCount++ else {
                    ttsFailWord = word
                    ttsFailCount = 1
                }
                if (ttsFailCount >= TTS_FAIL_LIMIT) {
                    log("发音获取失败 $ttsFailCount 次：$word")
                    log("音源里查不到这个词，停止（不跳过，也不空转）")
                    running = false
                    break
                }
                log("发音获取失败：$word（第 $ttsFailCount 次，最多 $TTS_FAIL_LIMIT 次）")
                sleep(800)
                continue
            }
            ttsFailWord = null
            ttsFailCount = 0

            // 每个词开读之前都验一次虚拟麦是否还有效。
            //
            // 麦克风会在运行中途失效：shell 身份随 instrumentation 结束而失效、
            // 学习通换了一个录音 session，都会让注入轨被 audioserver 收回。
            // 这时候如果径直长按说话，录进去的就是现实世界的环境音 —— 分数突然
            // 掉到 10 分上下、或者干脆不出分，而且听起来像"读到一半就坏了"。
            // 必须在按下之前修好，而不是等读失败再补救。
            if (!MicEngine.ensureBeforeSpeak(ctx, ::log)) {
                log("朗读前虚拟麦不可用，停止本轮")
                running = false
                break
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
                // readWord 返回 false 只在「用户按了停止」时发生；已停止就不要再
                // 翻页/跳词（skipWord → turnPage 会去操作页面，正是「点了停止还在动」）。
                if (!running) break
                log("该词没读上，跳到下一个")
                skipWord(svc, "本轮没读上")
            }
        }

        // 统一收尾：读完所有词后检测「已完成」提示，有就提交
        finalizeSubmission(ctx)
        // 摘掉系统级注入策略：运行结束后不该再影响其它 App 的录音
        MicEngine.release(::log)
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
        return A11yNodes.find(
            svc,
            A11yNodes.NodeQuery(
                text = "你已完成全部练习",
                textMode = A11yNodes.MatchMode.CONTAINS,
                screen = A11yNodes.ScreenFilter.HORIZONTAL
            ),
            A11yNodes.Scope.WINDOWS,
            CHAOXING_PACKAGE
        ) != null
    }

    private fun limitReached(submitted: Int): Boolean {
        if (maxWords > 0 && submitted >= maxWords) {
            log("已处理 $submitted 个词，结束")
            return true
        }
        return false
    }

    // 虚拟麦的装配（提权 → 部署 → 判活重试）已收进 [MicEngine]：
    // 三个 Runner 原来各有一份，还出现过「段落朗读反向调用 WordRunner」的分层倒挂。

    // ---------------------------------------------------------------- read

    private fun readWord(
        ctx: Context,
        svc: AutoAccessibilityService,
        page: Page,
        pcm: ShortArray,
        expectAdvance: Boolean = true
    ): Boolean {
        val word = page.word ?: return false
        val attempts = retryCount.coerceAtLeast(1)
        // 上次读到的分数（页面已有分或本轮评分结果），用于「低分切备用渠道」判断
        var lastScore: Double? = page.score

        repeat(attempts) { i ->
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

            // 是否改用备用渠道：第 K 次尝试起（K 取与尝试上限的较小值），或上次得分低于 M
            val last = lastScore
            val retryStart = altRetryStart.coerceAtMost(attempts).coerceAtLeast(2)
            val useAlt = altProvider.isNotBlank() && (
                (altOnRetry && i + 1 >= retryStart) ||
                    (altOnLowScore && last != null && last < altLowScoreM)
                )
            var pcmNow = pcm
            if (useAlt) {
                val alt = WordAudio.pcm(ctx, word, altProvider)
                if (alt != null) {
                    pcmNow = alt
                    log("第 ${i + 1} 次尝试改用备用渠道：${TtsEngine.labelOf(altProvider)}")
                } else {
                    log("备用渠道「${TtsEngine.labelOf(altProvider)}」取发音失败，仍用主渠道")
                }
            }
            val holdMs = ((pcmNow.size * 1000L) / VirtualMic.SAMPLE_RATE + 1000L)
                .coerceIn(3000L, 6000L)

            val beforeSig = cur.texts.joinToString("|")
            log("第 ${i + 1}/$attempts 次尝试 ${cur.word}：长按 ${holdMs}ms @($bx,$by)")

            // 按下前的最后一道检查。ensureBeforeSpeak 只在每个词开头查一次，
            // 而重读最多 N 次、中间隔着十几秒，麦克风有可能在这段时间里失效。
            // 一旦失效还照常长按，录进去的是真实环境音 —— 分数只有十几分，日志却看不出异常。
            if (!VirtualMic.isHealthy() && !MicEngine.ensureBeforeSpeak(ctx, ::log)) {
                log("长按前麦克风不可用，本轮跳过该词")
                return false
            }

            VirtualMic.playPcm(pcmNow)
            sleep(60)
            longPress(svc, bx, by, holdMs)
            sleep(holdMs + 200)

            // 录音结束后再看一眼：如果长按期间断了，这次的分数不可信，直接重读，
            // 不要拿它当"读得不好"去消耗重试次数。
            if (!VirtualMic.isHealthy()) {
                log("⚠ 长按期间虚拟麦克风失效，本次录音是真实环境音，结果不可信，重读")
                VirtualMic.stop()
                MicEngine.ensureBeforeSpeak(ctx, ::log)
                return@repeat
            }

            when (val outcome = waitScore(svc, page, beforeSig, 12_000)) {
                is Outcome.Advanced -> {
                    log("已自动翻页（≥ ${threshold.toInt()}）")
                    return true
                }
                is Outcome.LowScore -> {
                    lastScore = outcome.score
                    log("得分 ${outcome.score} < ${threshold.toInt()}，重读")
                }
                is Outcome.HighScore -> {
                    lastScore = outcome.score
                    if (!expectAdvance) {
                        log("得分 ${outcome.score} ≥ ${threshold.toInt()}，通过")
                        return true
                    }
                    if (handleOutcome(svc, page, outcome)) return true
                }
                is Outcome.Unclear -> log("发音不清晰，重试")
                is Outcome.NotRegistered -> log("录音未登记，立即重试")
                // 已经停止就别再报「重试」了：waitScore 是被 interrupt 打断才返回
                // Timeout 的，这时候说「重试」只会让人以为流程还在跑。
                is Outcome.Timeout -> {
                    if (!running) return true
                    log("12 秒内未出分，重试")
                }
            }
        }
        if (!expectAdvance) {
            log("回读 $attempts 次仍未达到 ${threshold.toInt()} 分，跳过该词")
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
        log("$attempts 次后仍未达到 ${threshold.toInt()} 分，翻页")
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

        // 点「查看总结评价」必须**验证页面真的变了**。
        //
        // 原来只信 ACTION_CLICK 的返回值：学习通 WebView 里它常返回 true 而页面毫无反应，
        // 于是日志写"已点击提交"，实际还停在跟读页。这个入口本身还带时序性 ——
        // 实测同一页面手动点有时也进不去，重新进入后才正常，所以必须重试。
        if (!clickUntilGone(ctx, svc, listOf("查看总结评价", "总结评价"), attempts = 3)) {
            log("「查看总结评价」点了没反应（页面未跳转），未提交")
            return
        }
        log("已进入总结评价页")

        if (clickUntilGone(ctx, svc, listOf("确认提交", "确认", "确定"), attempts = 3)) {
            log("已点击确认提交")
        } else {
            log("未出现提交确认弹窗（可能已直接提交）")
        }
    }

    /**
     * 反复点击，直到目标文本从页面上消失（说明页面真的跳转了）。
     *
     * 每次尝试前都抖动刷新无障碍树并重新定位 —— 学习通的轮播节点坐标会滞后，
     * 用旧坐标点等于点在空白处。
     *
     * @return true 表示某次点击后目标文本消失（页面变了），false 表示点了 attempts 次都没反应
     */
    private fun clickUntilGone(
        ctx: Context,
        svc: AutoAccessibilityService,
        labels: List<String>,
        attempts: Int = 3
    ): Boolean {
        repeat(attempts) { i ->
            if (!running) return false
            nudgeRefresh(svc)
            sleep(400)

            val node = labels.firstNotNullOfOrNull { label ->
                A11yNodes.find(
                    svc,
                    A11yNodes.NodeQuery(
                        text = label,
                        textMode = A11yNodes.MatchMode.CONTAINS,
                        screen = A11yNodes.ScreenFilter.HORIZONTAL
                    ),
                    A11yNodes.Scope.WINDOWS,
                    CHAOXING_PACKAGE
                )
            }
            if (node == null) {
                // 已经找不到入口：可能上一次点击其实生效了
                if (i > 0) return true
                log("未找到入口：${labels.joinToString("/")}")
                return false
            }

            val beforeCount = countLabels(svc, labels)
            log("第 ${i + 1} 次点击「${labels.first()}」（当前命中 ${beforeCount} 个）")
            // 「查看总结评价」是长句子里的一段蓝字（🎉 你已完成全部练习，点击查看总结评价），
            // 整块 TextView 的中心落在了左边的标语上，所以先按片段位置精确点，
            // 不行再走常规的三级点击。
            val fullText = runCatching { node.text?.toString() }.getOrNull().orEmpty()
            val hitInline = labels.any { label ->
                if (fullText.contains(label)) {
                    A11yGestures.tapInlineLink(svc, node, fullText, label) {
                        countLabels(svc, labels) < beforeCount
                    }
                } else false
            }
            if (!hitInline) A11yGestures.click(ctx, svc, node)
            sleep(1500)

            // 页面变了 = 目标文本消失或只剩不同数量
            val afterCount = countLabels(svc, labels)
            if (afterCount < beforeCount) {
                log("页面已响应（命中 $beforeCount → $afterCount）")
                return true
            }
        }
        return false
    }

    /** 统计页面上含这些文案的可见节点数，用于判断点击是否真的生效。 */
    private fun countLabels(svc: AutoAccessibilityService, labels: List<String>): Int =
        labels.sumOf { label ->
            A11yNodes.findAll(
                svc,
                A11yNodes.NodeQuery(
                    text = label,
                    textMode = A11yNodes.MatchMode.CONTAINS,
                    screen = A11yNodes.ScreenFilter.HORIZONTAL
                ),
                A11yNodes.Scope.WINDOWS,
                CHAOXING_PACKAGE
            ).size
        }



    /**
     * 点控件：自定义 View 上 ACTION_CLICK 常返回 true 但页面没反应，
     * 所以按「无障碍点击 → 手势 → shell input tap」三级回退，与段落朗读一致。
     *
     * 跨窗口找：提交确认弹窗可能在独立窗口里。
     */
    private fun clickText(ctx: Context, svc: AutoAccessibilityService, texts: List<String>): Boolean {
        for (t in texts) {
            val node = A11yNodes.find(
                svc,
                A11yNodes.NodeQuery(
                    text = t,
                    textMode = A11yNodes.MatchMode.CONTAINS,
                    screen = A11yNodes.ScreenFilter.HORIZONTAL
                ),
                A11yNodes.Scope.WINDOWS,
                CHAOXING_PACKAGE
            ) ?: continue
            if (activate(ctx, svc, node)) return true
        }
        return false
    }

    /**
     * 点控件：无障碍 ACTION_CLICK → 手势 → shell input tap 三级回退。
     *
     * 统一走 [A11yGestures.click]。这里**必须是 ACTION_CLICK 优先**：学习通底部
     * 操作条在部分版本里对坐标点击没响应，只能靠无障碍动作分发。
     */
    private fun activate(ctx: Context, svc: AutoAccessibilityService, node: AccessibilityNodeInfo): Boolean =
        A11yGestures.click(ctx, svc, node)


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
                    val pcm = WordAudio.pcm(ctx, word)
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
                chaoxingVisible = A11yNodes.isVisible(svc, CHAOXING_PACKAGE)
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

    /**
     * 轻量读取页码：只找 "x/y" 文本。
     *
     * 用 [A11yNodes.Scope.ACTIVE] 而不是 **整棵树全遍历** —— 这是 50ms 轮询里的热路径，
     * 每 300ms 还要抖动刷新一次，开销必须压到最低。
     */
    private fun readProgressIndex(svc: AutoAccessibilityService): Int {
        val root = A11yNodes.appRoot(svc, CHAOXING_PACKAGE) ?: return -1
        val entries = A11yNodes.entriesOf(
            root, svc, screen = A11yNodes.ScreenFilter.HORIZONTAL, maxDepth = 60
        )
        for (e in entries) {
            Regex("(\\d{1,3})\\s*/\\s*(\\d{1,3})").find(e.text)?.let {
                return it.groupValues[1].toIntOrNull() ?: -1
            }
        }
        return -1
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
        val root = A11yNodes.appRoot(svc, CHAOXING_PACKAGE) ?: return EMPTY_PAGE

        // 当前词容器：WebView 的 DOM id 会映射成 viewIdResourceName
        val swiper = A11yNodes.findIn(
            root, svc,
            A11yNodes.NodeQuery(idContains = "wordSwiper", screen = A11yNodes.ScreenFilter.NONE)
        )
        // 横向轮播：只按水平位置区分当前页
        val entries = A11yNodes.entriesOf(
            swiper ?: root, svc, screen = A11yNodes.ScreenFilter.HORIZONTAL
        )

        // 页码 xxx/yyy 在容器外（轮播顶部），直接从整棵树取
        val progress = readProgress(root, svc) ?: Progress(0, 0)

        // 文本仍按整棵树取：状态（未读/分数）、提示条、完成横幅都在容器外
        val allEntries = A11yNodes.entriesOf(root, svc, screen = A11yNodes.ScreenFilter.HORIZONTAL)
        val allTexts = allEntries.map { it.text }

        val wordCandidates = entries.filter { e ->
            e.text.length in 2..40 &&
                e.text.matches(Regex("[A-Za-z][A-Za-z'’\\- ]{0,39}")) &&
                e.text.none { it in CJK } &&
                e.text.none { it in IPA }
        }.sortedByDescending { it.rect.width() }

        // 操作条：优先用 text=长按说话；失败提示条里也有「再读一遍」，取最靠下的那个
        val button = allEntries
            .filter { e ->
                e.text == "长按说话" || e.text == "按住说话" ||
                    e.text.contains("长按说话") || e.text.contains("再读一遍")
            }
            .maxByOrNull { e -> e.rect.centerY() }
            ?.rect

        val attempt = allTexts.firstNotNullOfOrNull {
            Regex("第\\s*(\\d+)\\s*遍").find(it)?.groupValues?.get(1)?.toIntOrNull()
        }

        return Page(
            word = if (progress.total > 0) wordCandidates.firstOrNull()?.text else null,
            index = progress.index,
            total = progress.total,
            button = button,
            texts = allTexts,
            score = extractScore(allTexts),
            attempt = attempt,
            completed = allTexts.any { it.contains("你已完成全部练习") }
        )
    }

    private data class Progress(val index: Int, val total: Int)

    private val EMPTY_PAGE = Page(null, 0, 0, null, emptyList(), null, null, false)

    /** 读页码：形如 1/20，取屏幕内可见的那一条。 */
    private fun readProgress(root: AccessibilityNodeInfo, svc: AutoAccessibilityService): Progress? {
        val entries = A11yNodes.entriesOf(root, svc, screen = A11yNodes.ScreenFilter.HORIZONTAL)
        for (e in entries) {
            Regex("(\\d{1,3})\\s*/\\s*(\\d{1,3})").find(e.text)?.let {
                val i = it.groupValues[1].toIntOrNull() ?: return@let
                val n = it.groupValues[2].toIntOrNull() ?: return@let
                if (n in 1..200) return Progress(i, n)
            }
        }
        return null
    }

    private fun extractScore(texts: List<String>): Double? {
        for (t in texts) {
            Regex("(\\d{1,3}(?:\\.\\d+)?)\\s*分").find(t)?.let { return it.groupValues[1].toDoubleOrNull() }
        }
        return null
    }

    // ---------------------------------------------------------------- gesture
    //
    // 统一走 a11y 底层：手势要等 onCompleted 回调、全局串行、点击时长按 tapTimeout。
    // 原来这里的 tapShort 用 60ms + null 回调立即返回 true，正是 ParagraphRunner
    // 注释里说的「在学习通 WebView 对话框上完全不生效」的写法。

    private fun longPress(svc: AutoAccessibilityService, x: Int, y: Int, durationMs: Long) {
        A11yGestures.longPress(svc, x, y, durationMs)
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
        // 三种通道逐级尝试：无障碍动作 → 真实手势 → shell input。每步都拿页码验证。
        for (channel in arrowChannelOrder()) {
            if (!clickArrow(svc, "Next slide", channel)) continue
            clickedArrow = true
            sleep(1400)
            after = readPageFresh(svc).index
            if (after != before) break
            log("「${channel.label}」点击后页码仍是 $after，换下一种点击方式")
        }

        if (after == before) {
            log(if (clickedArrow) "箭头未生效，改用滑动" else "未找到下一页箭头，改用滑动")
            A11yGestures.swipeLeftPage(svc)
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
                A11yGestures.swipeRightPage(svc)
            }
            sleep(1400)
            after = readPageFresh(svc).index
            guard++
        }
        log("手动翻页：$before → $after")
    }

    /** 点箭头的三条通道，按顺序逐级降级。 */
    private enum class ArrowChannel(val label: String) {
        /** 无障碍动作：多数机型够用，也最省事。 */
        ACTION("无障碍动作"),

        /**
         * 真实手势点击。
         *
         * K80 上学习通轮播箭头是 WebView 里的 JS 元素，节点 `isClickable=false`，
         * `ACTION_CLICK` 直接返回 false；只有真的在屏幕上按一下才会翻页。
         */
        GESTURE("手势"),

        /** Shizuku `input tap` 兜底（无障碍手势被系统拒时）。 */
        SHELL("shell");
    }

    /**
     * 按设置排出尝试顺序：**选中的通道排第一**，其余按默认顺序兜底。
     *
     * 为什么需要：三个通道逐级试在「无障碍点击就生效」的机型上一次就中，
     * 但在只认真实触摸的机型上（Android 17 的箭头）每翻一页都要先白试一次
     * 无障碍点击、多等两秒多。把用户实测有效的那条排到前面，既快又不丢兜底。
     */
    private fun arrowChannelOrder(): List<ArrowChannel> {
        val preferred = when (arrowPref) {
            TaskSettings.ArrowClick.GESTURE -> ArrowChannel.GESTURE
            TaskSettings.ArrowClick.SHELL -> ArrowChannel.SHELL
            // AUTO / ACTION 都以无障碍动作为首选（AUTO 就是原来的逐级顺序）
            else -> ArrowChannel.ACTION
        }
        return listOf(preferred) + ArrowChannel.entries.filter { it != preferred }
    }

    /**
     * 找轮播箭头。
     *
     * **visibleOnly 必须为 false**：学习通轮播的 `Next slide` / `Previous slide`
     * 按钮 `isVisibleToUser` 实测是 false（原始实现也只校验了 bounds，没查可见性）。
     * 先按水平过滤找；找不到再放宽到「只要求 bounds 有效」，否则一台机器上节点
     * 只要稍微压线就整条翻页链路失效。
     */
    private fun findArrow(svc: AutoAccessibilityService, desc: String): AccessibilityNodeInfo? {
        val root = A11yNodes.appRoot(svc, CHAOXING_PACKAGE) ?: return null
        for (filter in arrayOf(
            A11yNodes.ScreenFilter.HORIZONTAL,
            A11yNodes.ScreenFilter.NONE
        )) {
            val node = A11yNodes.findIn(
                root, svc,
                A11yNodes.NodeQuery(
                    desc = desc,
                    visibleOnly = false,
                    screen = filter
                )
            )
            if (node != null) return node
        }
        return null
    }

    /**
     * 用指定通道点箭头。
     *
     * @return true 表示这条通道「发出去了」（不代表页面已翻页，调用方用页码验证）。
     */
    private fun clickArrow(
        svc: AutoAccessibilityService,
        desc: String,
        channel: ArrowChannel
    ): Boolean {
        val node = findArrow(svc, desc) ?: run {
            log("没找到「$desc」箭头（水平过滤与全范围都没命中）")
            return false
        }
        val r = A11yNodes.visibleBounds(node, svc)
        val clickable = runCatching { node.isClickable }.getOrDefault(false)
        val center = A11yNodes.visibleCenter(node, svc)
        return when (channel) {
            ArrowChannel.ACTION -> runCatching {
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }.getOrDefault(false).also { ok ->
                log("箭头「$desc」无障碍动作=$ok bounds=$r clickable=$clickable")
            }

            ArrowChannel.GESTURE -> {
                if (center == null) {
                    log("箭头「$desc」没有可见区域，手势通道跳过（bounds=$r）")
                    false
                } else {
                    A11yGestures.tap(svc, center.x, center.y).also { ok ->
                        log("箭头「$desc」手势点 (${center.x},${center.y})=$ok bounds=$r")
                    }
                }
            }

            ArrowChannel.SHELL -> {
                if (center == null) false else {
                    shellTap(center.x, center.y).also { ok ->
                        log("箭头「$desc」shell点 (${center.x},${center.y})=$ok")
                    }
                }
            }
        }
    }

    /** shell 兜底点击：拿不到 Context（流程已收尾）时直接放弃。 */
    private fun shellTap(x: Int, y: Int): Boolean {
        val ctx = appCtx ?: return false
        return A11yGestures.shellTap(ctx, x, y)
    }

    /**
     * 下一页箭头：三条通道依次试，第一条「发出去了」就停。
     *
     * 用于不需要页码验证的场合（例如推进到完成页）；需要验证的翻页见 [turnPage]。
     */
    private fun clickNextArrow(svc: AutoAccessibilityService): Boolean =
        arrowChannelOrder().any { clickArrow(svc, "Next slide", it) }

    /** 上一页箭头，同上。 */
    private fun clickPrevArrow(svc: AutoAccessibilityService): Boolean =
        arrowChannelOrder().any { clickArrow(svc, "Previous slide", it) }

    /**
     * 干跑时打印两个轮播箭头的定位细节（只读，不点）。
     *
     * 「手动翻页点不到」只能靠这些数字判断：节点有没有找到、bounds 有没有效、
     * 是否 clickable、可见区域在哪。不同机型表现不同（k100 能直接点，k80 不能）。
     */
    private fun logArrowProbe(svc: AutoAccessibilityService) {
        for (desc in arrayOf("Next slide", "Previous slide")) {
            val node = findArrow(svc, desc)
            if (node == null) {
                log("干跑：箭头「$desc」未找到")
                continue
            }
            val r = A11yNodes.visibleBounds(node, svc)
            val center = A11yNodes.visibleCenter(node, svc)
            log(
                "干跑：箭头「$desc」bounds=$r 可见中心=${center ?: "无"} " +
                    "clickable=${runCatching { node.isClickable }.getOrDefault(false)} " +
                    "visibleToUser=${runCatching { node.isVisibleToUser }.getOrDefault(false)}"
            )
        }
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

    /**
     * 促使 WebView 重新计算无障碍节点坐标。
     *
     * 学习通用 JS 自动翻页后，画面已经切到下一词，但无障碍树仍停留在上一页的坐标上；
     * 实测轻点不会触发重算，需要一次小幅拖拽。这里上下往返拖拽，净位移为 0。
     */
    private fun nudgeRefresh(svc: AutoAccessibilityService) {
        A11yGestures.nudgeRefresh(svc)
    }

    // 落点避让悬浮窗的逻辑已收进 A11yGestures.freePoint / nudgeRefresh。

    // ---------------------------------------------------------------- misc

    /**
     * 可中断休眠：被 stop() 打断时立刻返回，不再继续睡满剩下的时间。
     * 用 interrupt 而不是切碎成小段轮询，是为了让「停止」在任意长等待里都即时生效。
     *
     * 行为已由 [A11ySession.sleep] 统一（保留中断标志）。
     */
    private fun sleep(ms: Long) {
        session.sleep(ms)
    }

    /** 本次运行的上下文字：统一休眠/日志/重绑/页快照。 */
    private lateinit var session: A11ySession

    private fun log(msg: String) {
        if (this::session.isInitialized) session.log(msg) else {
            Log.i(TAG, msg)
            LogBus.emit(msg)
        }
    }

    private val CJK = "的一是了我不人在他有这个上们来到时大地为子中你说生国年着就那和要她出也得里后自以会家可下而过天去能对小多然于心学么之都好看起发当没成只如事把还用第样道想作种开美总从无情己面最女但现前些所同日手又行意动方期它头经长儿回位分爱老因很给名法间斯知世什两次使身者被高已亲其进此话常与活正感".toSet()
    private val IPA = "ˈˌəɪʊɛɔæɑɒʌɜθðʃʒŋɹɾʌː".toSet()
}
