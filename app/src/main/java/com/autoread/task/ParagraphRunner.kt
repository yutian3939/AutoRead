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
import com.autoread.core.LogBus
import com.autoread.service.AutoAccessibilityService
import com.autoread.service.KeepAliveService
import com.autoread.service.OverlayService
import com.autoread.settings.TaskSettings

/**
 * 自动完成学习通「段落跟读」。
 *
 * 流程（用户确认）：
 *  1. 页面有「跟读文本」+ 麦克风控件
 *  2. 读取整段英文 → TTS 合成
 *  3. 点麦克风控件 → 录音面板里点红圈开始录音
 *  4. 注入合成音频（录音时长 = 音频长度 + 尾部余量）
 *  5. 点红圈暂停 → 点「上传」
 *  6. 开了「自动提交」就顺带点页面「提交」并确认弹窗，否则留给用户手动
 *
 * 页面上已有录音（显示「重新录制」）时，先点「重新录制」重新录。
 *
 * ## 分层
 *
 * 定位走 [A11yNodes]、点击/手势走 [A11yGestures]、休眠与重绑走 [A11ySession]，
 * 虚拟麦走 [MicEngine]。这个文件里只留「这段页面该怎么走」的业务判断。
 * 迁移前这里有 5 份重复的 `findText`、2 份手势实现、3 份点击降级链，
 * 和另外两条流程的实现已经悄悄分叉了。
 */
object ParagraphRunner {
    private const val TAG = "AutoRead.Paragraph"
    private const val PKG = "com.chaoxing.mobile"

    /** 页面标题，代表「段落跟读」页已经就绪。 */
    private const val HEADING = "跟读文本"
    private const val RECORD_IDLE = "点击录音"
    private const val RECORDING = "点击暂停录音"
    private const val RECORD_PAUSED = "点击继续"
    private const val UPLOAD = "上传"
    private const val RERECORD = "重新录制"
    private const val RESULT_HINT = "智能测评"

    /** WebView 里麦克风按钮的 `text`（控件类是 `android.widget.Image`）。 */
    private const val MIC_CONTROL_TEXT = "record"

    /**
     * 点红圈之后到开始注入的延迟。
     *
     * 学习通录音组件从点击到真正开始采集有个初始化过程，期间写进虚拟麦的音频
     * 会被丢掉（情景对话实测约 1.5 秒，那边用 1500ms）。这里点红圈后还要等
     * 3 秒界面刷新，已经覆盖了大部分初始化，只留一小段保险。
     */
    private const val INJECT_DELAY_MS = 500L

    /** 等页面就绪的总时长。 */
    private const val PAGE_WAIT_MS = 60_000L

    /** 状态机总时限：够读一段一百多词的段落，含可能的「重新录制」。 */
    private const val FLOW_TIMEOUT_MS = 6 * 60_000L

    @Volatile
    private var running = false

    private var thread: Thread? = null

    /** 本次运行的上下文：统一休眠/日志/重绑。start() 前为 null。 */
    @Volatile
    private var session: A11ySession? = null

    /** 供手势的 shell 兜底通道使用。 */
    @Volatile
    private var appCtx: Context? = null

    fun isRunning(): Boolean = running

    fun recentLogLines(): List<String> = LogBus.recentLines()

    fun addLogListener(listener: (String) -> Unit) = LogBus.addListener(listener)

    fun removeLogListener(listener: (String) -> Unit) = LogBus.removeListener(listener)

    /**
     * 开始跑。
     *
     * @param dryRun 只读页面并打印定位结果，不点屏幕、不注入语音、不提交。
     */
    fun start(context: Context, dryRun: Boolean = false) {
        if (running) return
        // 上一轮的线程可能还卡在长按/坐标手势里。必须等它真的退出：否则它的
        // finish() 会把本轮刚置上的 running 又打回 false，新任务刚开始就被
        // 「结束」——情景对话连续做第二个练习时踩过这个坑。
        thread?.let { old ->
            if (old.isAlive) {
                old.interrupt()
                old.join(5_000)
            }
        }
        appCtx = context.applicationContext
        session = A11ySession(context.applicationContext, TAG) { running }
        running = true
        thread = Thread({ loop(context.applicationContext, dryRun) }, "paragraph-runner").apply { start() }
    }

    /** 停止：置标志 + 打断休眠。悬浮窗会 stopAll() 把所有任务停一遍，日志要能去重。 */
    fun stop() {
        if (!running) return
        running = false
        thread?.interrupt()
        log("已停止")
    }

    // ---------------------------------------------------------------- main

    private fun loop(ctx: Context, dryRun: Boolean) {
        try {
            loopInner(ctx, dryRun)
        } catch (_: InterruptedException) {
            // stop() 用 interrupt 停流程，这不是崩溃
            log("已中断（停止）")
        } catch (t: Throwable) {
            log("运行异常：${t.javaClass.simpleName}${t.message?.let { "：$it" }.orEmpty()}")
        } finally {
            // 收尾一定要摘策略：AudioPolicy 是系统级的，留着会影响其它 App 的录音
            MicEngine.release(::log)
            running = false
        }
    }

    private fun loopInner(ctx: Context, dryRun: Boolean) {
        runCatching { ctx.startForegroundService(Intent(ctx, KeepAliveService::class.java)) }
        log(
            if (dryRun) "段落朗读启动（干跑）：请把学习通「段落跟读」页切到前台"
            else "段落朗读启动：请把学习通「段落跟读」页切到前台"
        )

        // 启动时录音面板还开着（上次中断）：按当前状态继续，不回到初始状态。
        // 干跑绝不能走这条 —— 它会点「删除」「红圈」，等于替用户动了录音。
        if (!dryRun && resolveResidue(ctx)) {
            finish()
            return
        }

        val svc = waitForPage(ctx, dryRun)
        if (!running) return
        if (svc == null) {
            log("没找到「段落跟读」页（需要页面上有「$HEADING」），停止")
            finish()
            return
        }

        if (dryRun) {
            dryReport(ctx, svc)
            finish()
            return
        }

        val paragraph = readParagraph(svc)
        if (paragraph.isNullOrBlank()) {
            log("没读到跟读文本，停止")
            dumpTree(svc)
            finish()
            return
        }
        log("跟读文本 ${paragraph.length} 字符：${paragraph.take(60)}…")

        val provider = TaskSettings.paragraphTtsProvider(ctx)
        val config = TtsEngine.resolve(ctx, provider)
        log("TTS 方案：${config.provider}（${config.source}）")

        val pcm = TtsEngine.synthesize(ctx, paragraph, config)
        if (pcm == null || pcm.isEmpty()) {
            log("TTS 合成失败（可到 TTS 页测试或换方案），停止")
            finish()
            return
        }
        val audioMs = pcm.size * 1000L / VirtualMic.SAMPLE_RATE
        log("TTS 就绪：${pcm.size} 采样（约 ${audioMs / 1000} 秒）")

        // 先准备好虚拟麦，再操作页面（提权会打断界面）
        if (!MicEngine.ensure(ctx, force = true, log = ::log)) {
            finish()
            return
        }

        val ok = runStateMachine(ctx, svc, pcm, audioMs)
        log(if (ok) "完成：已上传" else "流程结束：未完成上传，原因见上面日志")
        finish()
    }

    private fun finish() {
        running = false
    }

    /**
     * 启动时的残留状态处理。
     *
     * @return true 表示流程已经收尾，不需要再往下走。
     */
    private fun resolveResidue(ctx: Context): Boolean {
        val svc = AutoAccessibilityService.instance ?: return false
        when (detect(svc)) {
            Step.PAUSED, Step.RECORDING -> {
                log("检测到录音已暂停/录音中，先尝试直接完成上传")
                if (runStateMachine(ctx, svc, ShortArray(0), 0)) {
                    log("完成：已上传")
                    return true
                }
                log("继续失败，删除这段录音后重来")
                closeRecorderPanel(ctx, svc)
            }

            Step.CONFIRM_OK -> {
                log("启动时已是替换确认弹窗，点「确认」收尾")
                tapConfirmReplace(svc)
                sleep(1500)
                return true
            }

            Step.CONFIRM -> {
                log("删除确认弹窗在，先点「取消」保留录音")
                findText(svc, "取消")?.let { tapNode(svc, it) }
                sleep(1500)
            }

            Step.PANEL_IDLE -> {
                log("面板是空录音状态，删除后从页面重新开始")
                closeRecorderPanel(ctx, svc)
                sleep(1000)
            }

            else -> {}
        }
        return false
    }

    /**
     * 等无障碍连接、切到学习通、并出现「跟读文本」。
     *
     * @param dryRun 干跑时只要页面进入任何一个可识别的状态就返回，且**不清残留面板**
     *               （清理动作要点「删除」「红圈」，那就不叫干跑了）。
     */
    private fun waitForPage(ctx: Context, dryRun: Boolean): AutoAccessibilityService? {
        var waited = 0L
        while (running && waited < PAGE_WAIT_MS) {
            val svc = AutoAccessibilityService.instance
            if (svc == null) {
                if (waited % 6000 == 0L) log("等待无障碍服务连接…")
                // 重新绑定无障碍（重装应用后经常需要）。
                // 等 3 秒再动手：服务只是还没连上时重绑纯属打扰，重装后才是真需要。
                if (waited >= 3000 && waited % 3000 == 0L) A11ySession.ensureAccessibility(ctx)
            } else if (runCatching { svc.windows }.getOrNull().isNullOrEmpty()) {
                if (waited % 4000 == 0L) {
                    log("无障碍没有窗口，尝试重绑")
                    A11ySession.ensureAccessibility(ctx)
                }
            } else if (!isChaoxing(svc)) {
                if (waited % 5000 == 0L) log("等待切换到学习通页面…")
            } else {
                val step = detect(svc)
                if (dryRun) {
                    if (step != Step.UNKNOWN) return svc
                } else when (step) {
                    // 确认弹窗在场时页面内容可能读不全，但收尾逻辑认识这两种状态
                    Step.CONFIRM_OK, Step.CONFIRM, Step.PAGE -> return svc

                    Step.PANEL_IDLE, Step.RECORDING, Step.PAUSED -> {
                        log("录音面板残留，尝试用控件关闭")
                        closeRecorderPanel(ctx, svc)
                        sleep(1500)
                    }

                    Step.POPUP -> dismissPopup(svc)

                    else -> {}
                }
            }
            sleep(500)
            waited += 500
        }
        return null
    }

    // ---------------------------------------------------------------- flow

    /** 页面/面板当前处于哪一步。 */
    private enum class Step { PAGE, PANEL_IDLE, RECORDING, PAUSED, RESULT, POPUP, CONFIRM, CONFIRM_OK, UNKNOWN }

    /**
     * 判定当前在哪一步。
     *
     * 顺序有讲究：替换弹窗（[Step.CONFIRM_OK]）和删除确认（[Step.CONFIRM]）都会
     * 出现「取消」二字，必须先判更具体的那个。弹窗还可能落在独立窗口里（包名
     * 甚至不是学习通），所以这几条用 [A11yNodes.Scope.ALL]。
     */
    private fun detect(svc: AutoAccessibilityService): Step {
        if (findTextAllWindows(svc, "确认取消") != null ||
            findTextAllWindows(svc, "确认替换") != null
        ) return Step.CONFIRM_OK
        if (findTextAllWindows(svc, "取消") != null && findTextAllWindows(svc, "删除") != null) {
            return Step.CONFIRM
        }
        if (findTextAllWindows(svc, "知道了") != null) return Step.POPUP
        if (findText(svc, RECORDING) != null) return Step.RECORDING
        if (findText(svc, RECORD_PAUSED) != null) return Step.PAUSED
        if (findText(svc, RECORD_IDLE) != null) return Step.PANEL_IDLE
        if (findText(svc, RERECORD) != null || findText(svc, RESULT_HINT) != null) return Step.RESULT
        if (findText(svc, HEADING) != null) return Step.PAGE
        return Step.UNKNOWN
    }

    /**
     * 状态机：每一步先看当前状态，再决定动作；状态没切换就重试，最多跑 [FLOW_TIMEOUT_MS]。
     * 这样录音面板残留、弹窗、点击没生效等情况都能自愈。
     */
    private fun runStateMachine(
        ctx: Context,
        svc: AutoAccessibilityService,
        pcm: ShortArray,
        audioMs: Long
    ): Boolean {
        // 录音尾部余量来自设置
        val tailMs = TaskSettings.paragraphTailSeconds(ctx) * 1000L
        val autoUpload = TaskSettings.paragraphAutoUpload(ctx)
        val confirmReplace = TaskSettings.paragraphConfirmReplace(ctx)
        var injected = false
        var uploaded = false
        var uploadedAt = 0L
        // 页面本来就有录音（走过「重新录制」）时，上传后会弹「确认替换」，才值得等；
        // 首次录制不弹，干等 12 秒纯属浪费（用户实测就是这里空转了 12.5 秒）。
        var expectReplace = false
        var dumpedPaused = false
        var stuckIdle = 0
        val deadline = System.currentTimeMillis() + FLOW_TIMEOUT_MS

        while (running && System.currentTimeMillis() < deadline) {
            val cur = AutoAccessibilityService.instance ?: svc
            if (runCatching { cur.windows }.getOrNull().isNullOrEmpty()) {
                A11ySession.ensureAccessibility(ctx)
                sleep(1500)
                continue
            }
            when (detect(cur)) {
                Step.POPUP -> dismissPopup(cur)

                Step.CONFIRM -> {
                    log("点确认弹窗的「删除」")
                    findText(cur, "删除")?.let { tapNode(cur, it) }
                    sleep(1500)
                }

                Step.CONFIRM_OK -> {
                    if (!confirmReplace) {
                        log("检测到「确认替换」弹窗，但未开启自动确认，替换留给手动")
                        return true
                    }
                    log("检测到替换确认弹窗（流程最后一步），点「确认」")
                    tapConfirmReplace(cur)
                    sleep(2000)
                    log("流程结束：已确认替换上传")
                    autoSubmit(ctx, cur)
                    return true
                }

                Step.RESULT -> {
                    if (uploaded) {
                        // 「确认替换」只在替换已有录音时出现。等它一下，别的时候直接提交。
                        val waited = System.currentTimeMillis() - uploadedAt
                        if (expectReplace && uploadedAt > 0 && waited < 6_000) {
                            sleep(1000)
                        } else {
                            log("上传完成")
                            autoSubmit(ctx, cur)
                            return true
                        }
                    } else {
                        log("页面已有录音，点「重新录制」")
                        expectReplace = true
                        findText(cur, RERECORD)?.let { tapNode(cur, it) }
                        sleep(1800)
                    }
                }

                Step.PAGE -> {
                    val mic = findMicControl(cur)
                    if (mic == null) {
                        log("找不到麦克风控件")
                        dumpTree(cur)
                        sleep(1500)
                    } else {
                        log("点麦克风控件 ${boundsOf(cur, mic)}")
                        tapNode(cur, mic)
                        sleep(1800)
                    }
                }

                Step.PANEL_IDLE -> {
                    // 只点一次，绝不因为状态没刷新就重复点（会开始→暂停来回切）
                    log("点红圈开始录音")
                    val btn = findRecordButton(cur)
                    if (btn == null) {
                        log("找不到红圈按钮")
                        dumpTree(cur)
                        sleep(1500)
                    } else {
                        tapNode(cur, btn)
                        sleep(3000)
                        if (detect(cur) == Step.PANEL_IDLE) {
                            stuckIdle++
                            log("还是 idle（第 $stuckIdle 次），等界面刷新")
                            sleep(2000)
                            if (stuckIdle >= 3) {
                                log("红圈点击无效，dump 控件后退出")
                                dumpTree(cur)
                                return false
                            }
                        } else {
                            stuckIdle = 0
                        }
                    }
                }

                Step.RECORDING -> {
                    if (!injected) {
                        if (pcm.isNotEmpty()) {
                            sleep(INJECT_DELAY_MS)
                            VirtualMic.playPcm(pcm)
                        }
                        injected = true
                        log("注入音频，录制 ${audioMs + tailMs}ms 后暂停")
                        sleep(audioMs + tailMs)
                        log("暂停录音")
                        findRecordButton(cur)?.let { tapNode(cur, it) }
                        sleep(3000)
                    } else {
                        // 已经在录但没有注入标记（异常），直接等状态变化
                        sleep(1000)
                    }
                }

                Step.PAUSED -> {
                    if (!autoUpload) {
                        log("已暂停录音，但未开启「自动上传」，请手动点「$UPLOAD」")
                        return false
                    }
                    val up = findText(cur, UPLOAD)
                    if (up != null) {
                        log("点「$UPLOAD」")
                        tapNode(cur, up)
                        uploaded = true
                        uploadedAt = System.currentTimeMillis()
                        sleep(3000)
                    } else if (!dumpedPaused) {
                        dumpedPaused = true
                        log("暂停面板找不到「$UPLOAD」，dump 控件：")
                        dumpTree(cur)
                        sleep(1500)
                    } else {
                        sleep(1500)
                    }
                }

                Step.UNKNOWN -> sleep(1200)
            }
        }
        log("状态机超时结束（uploaded=$uploaded）")
        return uploaded
    }

    /** 读整段英文：快照里挑「最长且不含中文」的那条。 */
    private fun readParagraph(svc: AutoAccessibilityService): String? =
        A11yNodes.entries(
            svc,
            pkg = PKG,
            scope = A11yNodes.Scope.WINDOWS,
            visibleOnly = false,
            onScreenOnly = false
        ).map { it.text }
            .filter { it.length > 60 && it.any { c -> c in 'a'..'z' || c in 'A'..'Z' } }
            .filter { it.none { c -> c in CJK } }
            .maxByOrNull { it.length }
            ?.trim()

    // ---------------------------------------------------------------- 定位

    /** 按文案找（默认只在学习通窗口里，包含匹配；弹窗用 [A11yNodes.Scope.ALL]）。 */
    private fun findText(
        svc: AutoAccessibilityService,
        text: String,
        scope: A11yNodes.Scope = A11yNodes.Scope.WINDOWS,
        pkg: String? = PKG
    ): AccessibilityNodeInfo? = A11yNodes.find(
        svc,
        // 不用 ScreenFilter.FULL：录音面板底部按钮可能有一截压在系统栏里，
        // 原实现也只判 isVisibleToUser、不判坐标。
        A11yNodes.NodeQuery(
            text = text,
            textMode = A11yNodes.MatchMode.CONTAINS,
            screen = A11yNodes.ScreenFilter.NONE
        ),
        scope,
        pkg
    )

    /**
     * 在所有**别家**窗口里找文案：确认弹窗可能是独立窗口，包名不一定是学习通。
     *
     * 必须排除本应用自己的窗口。悬浮窗的日志就在 a11y 树里，日志里又印着
     * 「自动确认替换=true」「点确认弹窗的「提交」」这类字眼 —— 一起搜进来会让
     * [detect] 把自己日志里的字样当成页面弹窗（实测：干跑报告写进日志后，下一轮
     * 直接判成「替换确认弹窗」）。同理 [hasCancelDialog] 会把日志里的「取消」
     * 当成弹窗还在，从而反复重试提交。
     */
    private fun findTextAllWindows(svc: AutoAccessibilityService, text: String): AccessibilityNodeInfo? {
        val query = A11yNodes.NodeQuery(
            text = text,
            textMode = A11yNodes.MatchMode.CONTAINS,
            screen = A11yNodes.ScreenFilter.NONE
        )
        val own = appCtx?.packageName
        for (root in A11yNodes.roots(svc, A11yNodes.Scope.ALL, null)) {
            val pkg = runCatching { root.packageName?.toString() }.getOrNull()
            if (own != null && pkg == own) continue
            A11yNodes.findIn(root, svc, query)?.let { return it }
        }
        return null
    }

    /** 页面上的麦克风控件：WebView 里是 `android.widget.Image` + `text=record`。 */
    private fun findMicControl(svc: AutoAccessibilityService): AccessibilityNodeInfo? =
        A11yNodes.findByClassAndText(
            svc,
            "Image",
            MIC_CONTROL_TEXT,
            A11yNodes.Scope.WINDOWS,
            PKG,
            A11yNodes.MatchMode.EXACT
        )

    /** 录音面板的红圈：唯一可点击的 ImageView（无 text/desc）。 */
    private fun findRecordButton(svc: AutoAccessibilityService): AccessibilityNodeInfo? = A11yNodes.find(
        svc,
        A11yNodes.NodeQuery(
            className = "ImageView",
            clickable = true,
            screen = A11yNodes.ScreenFilter.NONE
        ),
        A11yNodes.Scope.WINDOWS,
        PKG
    )

    /** 是否停在录音面板里。 */
    private fun inRecorderPanel(svc: AutoAccessibilityService): Boolean =
        A11yNodes.findAnyText(
            svc,
            listOf(RECORD_IDLE, RECORDING, RECORD_PAUSED),
            A11yNodes.Scope.WINDOWS,
            PKG,
            A11yNodes.MatchMode.CONTAINS
        ) != null

    // ---------------------------------------------------------------- 点击

    /**
     * 点控件：无障碍动作 → 手势 → shell，三级降级（[A11yGestures.click]）。
     *
     * 顺序是被实测验证过的：学习通 WebView 里 ACTION_CLICK 命中率最高，但也会
     * 返回 true 却没反应，所以手势和 shell 必须留在后面兜底。
     */
    private fun tapNode(
        svc: AutoAccessibilityService,
        node: AccessibilityNodeInfo,
        verify: (() -> Boolean)? = null
    ): Boolean {
        stepAsideIfCovered(svc, node)
        return A11yGestures.click(appCtx, svc, node, levels = 6, verify = verify)
    }

    /**
     * 目标被本应用悬浮窗盖住时，先把面板挪开。
     *
     * 坐标点击（手势 / `shell input`）按屏幕坐标投递，最上层窗口先收：落在自己面板上
     * 就被面板吃掉，学习通完全收不到 —— 点击「成功」但页面毫无反应，也没有报错。
     * 实测「确认提交」的按钮正好被展开的面板盖住，用户自己点还会误触面板上的「停止」。
     */
    private fun stepAsideIfCovered(svc: AutoAccessibilityService, node: AccessibilityNodeInfo) {
        val center = A11yNodes.visibleCenter(node, svc) ?: return
        if (!A11yGestures.ownWindowCovers(svc, center.x, center.y)) return
        val result = OverlayService.stepAside(center.x, center.y)
        log("目标 (${center.x},${center.y}) 被悬浮窗盖住，已${if (result == "collapsed") "收起悬浮窗" else "挪开悬浮窗"}($result)")
        // 等窗口尺寸真正生效，否则手势还是落在旧位置上
        sleep(400)
    }

    /** shell 兜底点击：拿不到 Context（流程已收尾）时直接放弃，不抛异常。 */
    private fun shellTap(x: Int, y: Int): Boolean {
        val ctx = appCtx ?: return false
        return A11yGestures.shellTap(ctx, x, y)
    }

    /**
     * 点页面上的「提交」：WebView 里 ACTION_CLICK 常返回 true 却不生效，
     * 所以这里**手势优先**，最后才退回无障碍动作。
     */
    private fun tapPageSubmit(svc: AutoAccessibilityService, node: AccessibilityNodeInfo) {
        stepAsideIfCovered(svc, node)
        val r = A11yNodes.visibleBounds(node, svc)
        if (r.width() <= 0 || r.height() <= 0) {
            log("「提交」控件 bounds 无效")
            return
        }
        val cx = r.centerX()
        val cy = r.centerY()
        if (A11yGestures.tap(svc, cx, cy)) {
            log("手势点「提交」@($cx,$cy)")
            return
        }
        if (shellTap(cx, cy)) {
            log("shell点「提交」@($cx,$cy)")
            return
        }
        log("点击「提交」失败，退回无障碍动作")
        A11yNodes.clickableSelfOrAncestor(node, maxLevels = 2)?.let { clickable ->
            val ok = runCatching { clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                .getOrDefault(false)
            log("ACTION_CLICK 返回=$ok")
        }
    }

    /**
     * 点弹窗按钮：WebView 对话框里节点的 ACTION_CLICK 常返回 true 但无效，
     * 所以每点一次都验证弹窗是否真的消失；中心不行就在按钮内部上下微调重试。
     */
    private fun tapDialogButton(svc: AutoAccessibilityService, node: AccessibilityNodeInfo): Boolean {
        stepAsideIfCovered(svc, node)
        val gone: () -> Boolean = { !hasCancelDialog(svc) }
        // 1) 无障碍动作（含可点击祖先）→ 手势 → shell，每一步都由 verify 判定
        if (A11yGestures.click(appCtx, svc, node, levels = 2, settleMs = 1200, verify = gone)) {
            log("无障碍点击生效，弹窗已消失")
            return true
        }
        // 2) 在按钮内部微调重试（WebView 对话框的可点区域常偏上/偏下）
        val r = A11yNodes.visibleBounds(node, svc)
        if (r.width() <= 0 || r.height() <= 0) return false
        val cx = r.centerX()
        for (y in intArrayOf(r.centerY(), r.centerY() - 30, r.centerY() + 30)) {
            if (A11yGestures.tap(svc, cx, y)) {
                sleep(1000)
                if (gone()) {
                    log("手势点@($cx,$y) 成功")
                    return true
                }
            }
            if (shellTap(cx, y)) {
                sleep(1000)
                if (gone()) {
                    log("shell点@($cx,$y) 成功")
                    return true
                }
            }
            log("点@($cx,$y) 无效")
        }
        return false
    }

    /** 「确认取消」是合并的一个 TextView，确认在右半边，按 3/4 处点。 */
    private fun tapConfirmReplace(svc: AutoAccessibilityService): Boolean {
        val node = findTextAllWindows(svc, "确认取消") ?: run {
            log("找不到「确认取消」按钮控件")
            return false
        }
        val r = A11yNodes.visibleBounds(node, svc)
        if (r.width() <= 0) return false
        val x = r.left + r.width() * 3 / 4
        val y = r.centerY()
        var ok = A11yGestures.tap(svc, x, y)
        if (!ok) ok = shellTap(x, y)
        log("点「确认」@($x,$y) ok=$ok")
        return ok
    }

    // ---------------------------------------------------------------- 面板收尾

    /** 关掉残留的录音面板：idle→点红圈开始，recording→点红圈暂停，paused→点「删除」。 */
    private fun closeRecorderPanel(ctx: Context, svc: AutoAccessibilityService): Boolean {
        repeat(8) {
            val del = findText(svc, "删除")
            if (del != null) {
                log("点「删除」丢弃这段录音")
                tapNode(svc, del)
                sleep(1200)
                confirmDialog(svc)
                sleep(1500)
                return !inRecorderPanel(svc)
            }
            if (findText(svc, RECORD_PAUSED) != null || findText(svc, RECORDING) != null) {
                log("录音中/暂停，先点红圈")
                findRecordButton(svc)?.let { tapNode(svc, it) }
                sleep(1500)
                return@repeat
            }
            if (findText(svc, RECORD_IDLE) != null) {
                log("面板 idle，点红圈开始再暂停")
                findRecordButton(svc)?.let { tapNode(svc, it) }
                sleep(1800)
                return@repeat
            }
            return false
        }
        return !inRecorderPanel(svc)
    }

    /** 删除录音这类操作会有二次确认弹窗，点掉确定。 */
    private fun confirmDialog(svc: AutoAccessibilityService): Boolean {
        for (label in listOf("确定", "确认", "删除", "是", "继续")) {
            val btn = findText(svc, label) ?: continue
            log("点确认弹窗「$label」")
            tapNode(svc, btn)
            sleep(1200)
            return true
        }
        return false
    }

    /** 点掉常见的系统弹窗（剪贴板提示等），返回是否点过。 */
    private fun dismissPopup(svc: AutoAccessibilityService): Boolean {
        val ok = findTextAllWindows(svc, "知道了") ?: findTextAllWindows(svc, "我知道了")
        if (ok != null) {
            log("点掉系统弹窗")
            tapNode(svc, ok)
            sleep(1200)
            return true
        }
        return false
    }

    // ---------------------------------------------------------------- 提交

    /** 自动提交：录完上传成功后直接点「提交」，不看完成提示（系统会自己评分）。 */
    private fun autoSubmit(ctx: Context, svc: AutoAccessibilityService) {
        if (!TaskSettings.paragraphAutoSubmit(ctx)) {
            log("未开启自动提交，提交留给手动")
            return
        }
        // 上传/替换后页面还在刷新，等「提交」按钮可点
        val submit = waitForSubmitButton(svc, 15_000)
        if (submit == null) {
            log("找不到「提交」按钮，跳过自动提交")
            return
        }
        log("自动提交：点「提交」")
        tapPageSubmit(svc, submit)
        sleep(1800)
        // 会弹「确认提交？」，其中「取消」「提交」是两个独立控件（区别于替换弹窗的合并按钮）
        var submitted = false
        for (attempt in 1..6) {
            if (!hasCancelDialog(svc)) {
                log("确认弹窗已消失（第 $attempt 次检查）")
                submitted = true
                break
            }
            val confirm = findSubmitInDialog(svc)
            if (confirm == null) {
                log("弹窗里没找到「提交」按钮（第 $attempt 次），dump 控件")
                if (attempt == 1) dumpTree(svc)
                sleep(800)
                continue
            }
            log("点确认弹窗的「提交」（第 $attempt 次）")
            if (tapDialogButton(svc, confirm)) {
                log("确认弹窗已消失，提交成功")
                submitted = true
                break
            }
        }
        if (submitted || !hasCancelDialog(svc)) {
            log("已自动提交")
        } else {
            log("确认弹窗仍在，提交可能未成功")
        }
    }

    /** 「提交」弹窗是否存在（替换弹窗的合并按钮「取消」也算）。 */
    private fun hasCancelDialog(svc: AutoAccessibilityService): Boolean =
        findTextAllWindows(svc, "取消") != null

    private fun waitForSubmitButton(svc: AutoAccessibilityService, timeoutMs: Long): AccessibilityNodeInfo? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var found: AccessibilityNodeInfo? = null
        var loggedDisabled = false
        while (running && System.currentTimeMillis() < deadline) {
            val node = findPageSubmit(svc)
            if (node != null) {
                found = node
                // 上传还没落地时页面会把「提交」置灰：能等到可用就等，等不到也照样试
                val enabled = runCatching { node.isEnabled }.getOrDefault(true)
                if (enabled) return node
                if (!loggedDisabled) {
                    loggedDisabled = true
                    log("「提交」按钮暂不可用（页面还在处理上传），继续等…")
                }
            }
            sleep(400)
        }
        if (found != null) log("「提交」按钮一直不可用，仍尝试提交")
        return found
    }

    /**
     * 页面底部的「提交」按钮。
     *
     * 弹窗里也有一个「提交」，靠位置区分：页面按钮在屏幕下方，弹窗按钮在中部。
     * 屏幕高度用 [A11yNodes.screenHeight]（整屏含系统栏），不能用 `displayMetrics`
     * —— 后者少掉状态栏，分界线会偏。
     */
    private fun findPageSubmit(svc: AutoAccessibilityService): AccessibilityNodeInfo? {
        val half = A11yNodes.screenHeight(svc) / 2
        return submitNodeAt(svc, A11yNodes.Scope.WINDOWS, PKG) { y -> y > half }
    }

    /** 「确认提交？」弹窗里的「提交」按钮（在屏幕中部，排除底部的页面按钮）。 */
    private fun findSubmitInDialog(svc: AutoAccessibilityService): AccessibilityNodeInfo? =
        submitNodeAt(svc, A11yNodes.Scope.ALL, null) { y ->
            y > 0 && y < A11yNodes.screenHeight(svc) * 3 / 4
        }

    /**
     * 在 [scope] 范围内找「提交」文案的节点，用 [accept] 过滤纵坐标，取最靠下的那个。
     *
     * 弹窗按钮和页面按钮文案完全相同，只能靠位置区分；两处都要「最靠下」的那个。
     * 必须排除本应用自己的窗口 —— 悬浮窗日志里就印着「提交」（「点确认弹窗的「提交」」）。
     */
    private fun submitNodeAt(
        svc: AutoAccessibilityService,
        scope: A11yNodes.Scope,
        pkg: String?,
        accept: (Int) -> Boolean
    ): AccessibilityNodeInfo? {
        val query = A11yNodes.NodeQuery(text = "提交", screen = A11yNodes.ScreenFilter.NONE)
        val own = appCtx?.packageName
        val hits = ArrayList<Pair<AccessibilityNodeInfo, Int>>(4)
        for (root in A11yNodes.roots(svc, scope, pkg)) {
            val rootPkg = runCatching { root.packageName?.toString() }.getOrNull()
            if (own != null && rootPkg == own) continue
            for (node in A11yNodes.findAllIn(root, svc, query, limit = 8)) {
                val r = Rect()
                if (runCatching { node.getBoundsInScreen(r) }.isFailure) continue
                if (!accept(r.centerY())) continue
                hits.add(node to r.centerY())
            }
        }
        return hits.maxByOrNull { it.second }?.first
    }

    private fun isChaoxing(svc: AutoAccessibilityService): Boolean = A11yNodes.isVisible(svc, PKG)

    // ---------------------------------------------------------------- 调试

    /**
     * 干跑报告：只读页面、只打印定位结果，**不点任何东西**。
     *
     * 上一次干跑就是因为少了这个保护，把「结束练习」点掉了、顺手提交了用户的练习。
     * 页面态打印全部控制点位置；面板态（录音面板已经打开）打印红圈/上传按钮位置，
     * 这样两种状态下都能验证重构后的定位有没有退化。
     */
    private fun dryReport(ctx: Context, svc: AutoAccessibilityService) {
        val step = detect(svc)
        log("干跑：页面状态=$step")
        log("干跑：尾部余量 ${TaskSettings.paragraphTailSeconds(ctx)} 秒，" +
            "自动提交=${TaskSettings.paragraphAutoSubmit(ctx)}，" +
            "自动上传=${TaskSettings.paragraphAutoUpload(ctx)}，" +
            "自动确认替换=${TaskSettings.paragraphConfirmReplace(ctx)}")

        when (step) {
            Step.PANEL_IDLE, Step.RECORDING, Step.PAUSED -> {
                log("干跑：录音面板已打开（$step）")
                log("干跑：红圈按钮=${boundsOf(svc, findRecordButton(svc))}")
                log("干跑：「$UPLOAD」=${boundsOf(svc, findText(svc, UPLOAD))}")
                log("干跑：「删除」=${boundsOf(svc, findText(svc, "删除"))}")
            }

            else -> {
                val paragraph = readParagraph(svc)
                if (paragraph.isNullOrBlank()) {
                    log("干跑：没读到跟读文本")
                } else {
                    log("干跑：跟读文本 ${paragraph.length} 字符：${paragraph.take(60)}…")
                }
                log("干跑：麦克风控件=${boundsOf(svc, findMicControl(svc))}")
                log("干跑：「$RERECORD」=${boundsOf(svc, findText(svc, RERECORD))}")
                val submit = findPageSubmit(svc)
                log("干跑：页面「提交」=${boundsOf(svc, submit)}${coveredTag(svc, submit)}")
                overlaySelfTest(svc)
                if (step == Step.UNKNOWN) dumpTree(svc)
            }
        }
        log("干跑模式：只验证读屏与定位，不注入语音、不点屏幕、不提交")
    }

    /**
     * 干跑里顺带验证「把悬浮窗挪开」这条路。
     *
     * 只动本应用自己的窗口、完全不碰学习通，所以放在干跑里是安全的。覆盖判定必须走
     * 真实几何：手势落点被自己的面板盖住时点击会被面板吃掉，页面毫无反应也没有报错
     * ——「确认提交」没点上就是这个问题。
     */
    private fun overlaySelfTest(svc: AutoAccessibilityService) {
        val x = A11yNodes.screenWidth(svc) / 2
        val y = A11yNodes.screenHeight(svc) / 2
        if (!A11yGestures.ownWindowCovers(svc, x, y)) {
            log("干跑：屏幕中心 ($x,$y) 未被悬浮窗挡住，跳过避让自检")
            return
        }
        log("干跑：屏幕中心 ($x,$y) 被悬浮窗挡住，试挪开…")
        val result = OverlayService.stepAside(x, y)
        sleep(500)
        val stillCovered = A11yGestures.ownWindowCovers(svc, x, y)
        log("干跑：避让结果=$result，挪开后仍被挡住=$stillCovered")
    }

    /**
     * 这个控件是不是被本应用悬浮窗盖着。
     *
     * 盖住的话坐标点击会被悬浮窗吃掉（页面完全没反应，也没有报错），所以干跑里把它标出来；
     * 正式流程会自动把面板挪开，见 [stepAsideIfCovered]。
     */
    private fun coveredTag(svc: AutoAccessibilityService, node: AccessibilityNodeInfo?): String {
        if (node == null) return ""
        val c = A11yNodes.visibleCenter(node, svc) ?: return ""
        return if (A11yGestures.ownWindowCovers(svc, c.x, c.y)) "  ⚠ 被悬浮窗盖住" else ""
    }

    /** 节点可见区域的紧凑描述，用于日志。 */
    private fun boundsOf(svc: AutoAccessibilityService, node: AccessibilityNodeInfo?): String {
        if (node == null) return "未找到"
        val r = A11yNodes.visibleBounds(node, svc)
        if (r.width() <= 0 || r.height() <= 0) return "无可见区域"
        return "(${r.centerX()},${r.centerY()}) ${r.width()}×${r.height()}"
    }

    /**
     * 把页面上的文本节点连同两级祖先打到日志里。
     *
     * WebView 里的节点几乎没有 resource-id，靠「控件类 + 祖先」才能认出区域；
     * 完整层级另见 [com.autoread.a11y.A11yTreeDump]（只进 logcat，tag `AutoRead.Dump`）。
     */
    private fun dumpTree(svc: AutoAccessibilityService) {
        val entries = A11yNodes.entries(
            svc,
            pkg = PKG,
            scope = A11yNodes.Scope.WINDOWS,
            visibleOnly = false,
            onScreenOnly = false,
            includeDesc = true
        )
        log("dump 控件：共 ${entries.size} 个带文字的节点")
        for (e in entries.take(80)) {
            val cls = e.className.substringAfterLast('.').ifBlank { "?" }
            val id = e.id.substringAfterLast('/').ifBlank { "-" }
            val desc = if (e.desc.isBlank()) "" else " desc='${e.desc.take(30)}'"
            val chain = ArrayList<String>()
            var p = runCatching { e.node.parent }.getOrNull()
            while (p != null && chain.size < 2) {
                val cur: AccessibilityNodeInfo = p
                chain.add(cur.className?.toString()?.substringAfterLast('.') ?: "?")
                p = runCatching { cur.parent }.getOrNull()
            }
            val up = if (chain.isEmpty()) "" else " ↑" + chain.joinToString("<")
            log(
                "  $cls#$id${if (e.clickable) "[click]" else ""}$desc " +
                    "[${e.rect.left},${e.rect.top}][${e.rect.right},${e.rect.bottom}]$up " +
                    "'${e.text.replace("\n", " ⏎ ").take(40)}'"
            )
        }
    }

    // ---------------------------------------------------------------- 内部

    private fun sleep(ms: Long) {
        session?.sleep(ms) ?: runCatching { Thread.sleep(ms) }
    }

    private fun log(msg: String) {
        val s = session
        if (s != null) {
            s.log(msg)
        } else {
            Log.i(TAG, msg)
            LogBus.emit(msg)
        }
    }

    private val CJK = "的一是了我不人在他有这个上们来到时大地为子中你说生国年着就那和要她出也得里后自以会家可下而过天去能对小多然于心学么之都好看起发当没成只如事把还用第样道想作种开美总从无情己面最女但现前些所同日手又行意动方期它头经长儿回位分爱老因很给名法间斯知世什两次使身者被高已亲其进此话常与活正感".toSet()
}
