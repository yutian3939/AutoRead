package com.autoread.task

import android.content.Context
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.autoread.a11y.A11yGestures
import com.autoread.a11y.A11yNodes
import com.autoread.a11y.A11ySession
import com.autoread.audio.TtsEngine
import com.autoread.audio.VirtualMic
import com.autoread.core.LogBus
import com.autoread.core.ShellElevation
import com.autoread.service.AutoAccessibilityService
import com.autoread.settings.DialogueSettings
import com.autoread.settings.TtsSettings
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/**
 * 情景对话自动化：读页面 → 调 OpenAI 兼容接口生成英文回复 → TTS 注入虚拟麦 → 长按说话。
 */
object DialogueRunner {
    private const val TAG = "AutoRead.Dialogue"
    private const val CHAOXING_PACKAGE = "com.chaoxing.mobile"

    /** 松手后等页面把录音提交进列表的时间（后续靠 waitNewText 轮询，不必等太久）。 */
    private const val IF_SETTLE_MS = 800L

    /**
     * 按下之后延迟多久才开始注入音频。
     *
     * 学习通的录音组件从按下到真正开始采集有 1.5~2 秒的初始化时间，期间注入的音频
     * 会直接丢掉（表现为转写缺开头，例如「Yeah, I once stayed at a sm」整段消失）。
     * 这个值计入 holdMs，所以调大不会切结尾，只会让每轮多出对应时长的静音。
     */
    private const val INJECT_DELAY_MS = 1500L

    /** 排查「一直等页面稳定」时改成 true：打印每次签名变化的内容。 */
    private const val DEBUG_SETTLE = false

    @Volatile
    private var running = false

    private var thread: Thread? = null

    /** 本次运行的上下文：统一休眠/日志/等待/重绑。start() 前为 null。 */
    @Volatile
    private var session: A11ySession? = null

    /** 供手势的 shell 兜底通道使用。 */
    @Volatile
    private var appCtx: Context? = null

    fun isRunning(): Boolean = running

    fun start(context: Context, dryRun: Boolean = false) {
        if (running) return
        // 上一轮的线程可能还卡在长按手势里（最长 20 秒以上）。必须等它真的退出：
        // 否则它的 finish() 会把本轮刚置上的 running 又打回 false，
        // 新任务刚开始就被「结束」——这正是「连续做第二个练习走不完整」的直接原因。
        thread?.let { old ->
            if (old.isAlive) {
                old.interrupt()
                old.join(5_000)
            }
        }
        appCtx = context.applicationContext
        session = A11ySession(context.applicationContext, TAG) { running }
        running = true
        thread = Thread({ loop(context.applicationContext, dryRun) }, "dialogue-runner").apply { start() }
    }

    /** 调试：只测试「结束练习 + 二次确认」，不跑对话。 */
    fun testEndPractice() {
        val svc = AutoAccessibilityService.instance
        if (svc == null) {
            session?.log("无障碍未连接，无法测试结束练习") ?: LogBus.emit("无障碍未连接，无法测试结束练习")
            return
        }
        endPractice(svc)
    }

    /** 停止：置标志 + 打断休眠。悬浮窗会 stopAll() 把所有任务停一遍，日志要能去重。 */
    fun stop() {
        if (!running) return
        running = false
        thread?.interrupt()
        log("已停止")
    }

    private fun loop(ctx: Context, dryRun: Boolean) {
        val chat = TtsSettings.chatConfigFor(
            ctx,
            DialogueSettings.baseUrl(ctx),
            DialogueSettings.apiKey(ctx),
            DialogueSettings.model(ctx)
        )
        val baseUrl = chat.baseUrl
        val apiKey = chat.apiKey
        val model = chat.model
        log("对话接口：${chat.source}，模型=$model")
        val systemPrompt = DialogueSettings.prompt(ctx)
        val rounds = DialogueSettings.rounds(ctx)
        val ttsConfig = TtsEngine.resolve(
            ctx,
            DialogueSettings.ttsProvider(ctx),
            DialogueSettings.baseUrl(ctx),
            DialogueSettings.apiKey(ctx),
            DialogueSettings.ttsModel(ctx),
            DialogueSettings.voice(ctx)
        )
        val autoSubmit = DialogueSettings.autoSubmit(ctx)

        log("情景对话启动：目标 $rounds 轮（按页面已完成的轮数补足），模型=$model，TTS=${ttsConfig.provider}（${ttsConfig.source}）")
        if (dryRun) {
            // 干跑只验证「读屏 + prompt 构建」，不请求模型、不部署虚拟麦
            log("干跑模式：跳过 API Key 检查与虚拟麦部署")
        } else {
            if (apiKey.isBlank()) {
                log("未填写 API Key，请在设置里填写")
                finish()
                return
            }
            if (!ensureEngine(ctx, force = true)) {
                finish()
                return
            }
        }

        val history = JSONArray()   // 多轮上下文：user / assistant 交替
        var pendingPartnerText: String? = null
        var doneTurns = -1        // 页面已经完成的轮数，首次拿到无障碍服务后统计
        var spoken = 0            // 本次已经朗读的轮数
        var remaining = 0
        while (running) {
            if (!running) break
            val svc = waitForService() ?: run {
                log("无障碍服务未连接")
                break
            }
            // 必须停留在学习通页面，且等对方完全回复完、按钮可用后再读页面和按麦
            var waitedForApp = 0
            while (running && !isChaoxing(svc) && waitedForApp < 10_000) {
                sleep(500)
                waitedForApp += 500
            }
            if (!isChaoxing(svc)) {
                log("当前不在学习通页面，停止（请先切到情景对话页）")
                break
            }
            // 统计页面上已经完成的轮数（每轮用户说话后都会出现一条「发音：xx」评分）
            if (doneTurns < 0) {
                doneTurns = countCompletedTurns(svc)
                remaining = (rounds - doneTurns).coerceAtLeast(0)
                log("页面已完成 $doneTurns 轮，设置 $rounds 轮，还需 $remaining 轮")
                if (remaining == 0) {
                    log("已达到设置的轮数，不再朗读")
                    break
                }
            }
            if (spoken >= remaining) break
            if (!waitReadyToSpeak(svc, 30_000, requireEnabled = !dryRun)) {
                log("等待对方回复完成超时，停止")
                break
            }
            val stats = ReadStats()
            val pageText = readEnglishTexts(svc, detail = true, stats = stats)
            log("读屏汇总：有文本节点 ${stats.total} 个，采信英文 ${pageText.size} 条；" +
                "丢弃 ${stats.total - pageText.size} 条（首要原因：不可见 ${stats.invisible}／超屏 ${stats.outside}／" +
                "含中文 ${stats.cjk}／图片 ${stats.image}／短句 ${stats.short}／" +
                "无字母 ${stats.noLatin}／无空格长串 ${stats.token}）")
            if (pageText.isEmpty()) {
                log("页面没有可读的英文内容")
                sleep(1000)
                continue
            }
            val userPrompt = if (history.length() == 0) {
                // 页面已有进度时最后一条就是对方的上一句；全新场景才需要带上情景说明
                if (doneTurns > 0) {
                    log("构建接续 prompt：取页面最后 1 条（对方上一句）")
                    "对方刚刚说：\n${pageText.last()}\n\n请给出我方下一条英文回复。"
                } else {
                    log("构建首轮 prompt：取页面最后 ${minOf(6, pageText.size)} 条英文")
                    buildUserPrompt(pageText)
                }
            } else {
                val partner = pendingPartnerText?.takeIf { it.isNotBlank() }
                    ?: pageText.takeLast(3).joinToString("\n")
                log(
                    if (pendingPartnerText.isNullOrBlank()) "构建追问 prompt：对方上一条来源=页面最后 3 条（兜底）"
                    else "构建追问 prompt：对方上一条来源=上一轮收到的新气泡"
                )
                "对方刚刚说：\n$partner\n\n请给出我方下一条英文回复。"
            }
            pendingPartnerText = null
            logBlock("本轮-user", userPrompt)
            if (dryRun) {
                logBlock("system prompt", systemPrompt)
                log("干跑：长按说话按钮位置=${findButton(svc, "长按说话")}")
                // 顺带验证滚动：新气泡堆在可视区外，滚到底后应该能读到更多英文
                val scrolled = scrollToBottom(svc, useGesture = true)
                val afterScroll = readEnglishTexts(svc)
                val anchor = pageText.lastOrNull()?.take(24)?.let { sample ->
                    A11yNodes.find(
                        svc,
                        A11yNodes.NodeQuery(
                            text = sample,
                            textMode = A11yNodes.MatchMode.CONTAINS
                        ),
                        A11yNodes.Scope.WINDOWS,
                        CHAOXING_PACKAGE
                    )?.let { A11yNodes.visibleBounds(it, svc) }
                }
                log("干跑：滚动到底=$scrolled，滚动后英文 ${afterScroll.size} 条（滚动前 ${pageText.size} 条）")
                log("干跑：末条英文可见区域=$anchor（和滚动前的坐标对比就知道手势有没有真滚动）")
                log("干跑模式：只验证读屏与 prompt 构建，不请求模型、不注入语音、不按麦")
                break
            }
            log("第 ${doneTurns + spoken + 1} 轮（目标 $rounds 轮）：请求回复…")
            val reply = requestChat(ctx, baseUrl, apiKey, model, systemPrompt, history, userPrompt)
            if (reply.isNullOrBlank()) {
                log("生成回复失败")
                break
            }
            log("AI 回复：$reply")
            history.put(JSONObject().put("role", "user").put("content", userPrompt))
            history.put(JSONObject().put("role", "assistant").put("content", reply))
            while (history.length() > 20) history.remove(0)

            val pcm = TtsEngine.synthesize(ctx, reply, ttsConfig)
            if (pcm == null || pcm.isEmpty()) {
                log("TTS 失败（当前方案不可用，可在设置里换方案）")
                break
            }
            log("TTS 就绪：${pcm.size} 采样")

            // 新气泡会堆到 WebView 可视区之外，说话前先把对话区滚到底，基准集合才准确
            // useGesture=true：这个页面没有 isScrollable 节点，只能靠手势
            val scrolled = scrollToBottom(svc, useGesture = true)
            val before = readEnglishTexts(svc).toSet()
            val button = findButton(svc, "长按说话")
            // 兜底坐标也要用整屏尺寸：displayMetrics 少掉状态栏高度，94% 会落在按钮下面
            val x = button?.centerX() ?: (A11yNodes.screenWidth(svc) / 2)
            val y = button?.centerY() ?: (A11yNodes.screenHeight(svc) * 94 / 100)
            // 按住时长 = 注入延迟 + 音频时长 + 800ms 尾部，避免长句结尾被切
            val audioMs = (pcm.size * 1000L) / VirtualMic.SAMPLE_RATE
            val holdMs = (audioMs + INJECT_DELAY_MS + 800L).coerceIn(2500L, 45000L)

            // 每轮都确认麦还活着：这一轮录不到声音的话，后面全是白跑
            if (!ensureMicBeforeSpeak(ctx)) break
            log("音频 ${audioMs}ms，长按说话 ${holdMs}ms @($x,$y)；滚动到底=$scrolled，说话前可见 ${before.size} 条")
            // 录音真正开始有一段初始化延迟（实测约 1.5~2 秒）。先播的话开头会被吞掉：
            // 一次 21 秒的合成音频，页面只转写出后半句「All ecolab near a nature reserve」。
            // 所以按下之后再延迟一点才开始注入，并把这个延迟算进 holdMs。
            val injector = Thread({
                sleep(INJECT_DELAY_MS)
                VirtualMic.playPcm(pcm)
            }, "dialogue-inject").apply {
                isDaemon = true
                start()
            }
            // longPress 会一直阻塞到手势 onCompleted，也就是松手那一刻才返回，
            // 所以这里**不能再等一个 holdMs** —— 那是上一版「发出去就不管」的补偿，
            // 换成阻塞实现后会变成双倍等待（20 秒的句子要多空等 20 秒）。
            // 松手之后只需留一点时间让页面把这段录音提交进列表。
            // 手势结果要记下来：注入成功但按麦失败，这一轮会被判成没读
            val pressed = longPress(svc, x, y, holdMs)
            injector.join(3000)
            if (!pressed) log("长按说话失败：手势被系统拒绝（${A11yGestures.lastError ?: "无详情"}）")
            // 录制过程中失效的话，这一轮页面只录到静音，日志里要能看出来
            if (!VirtualMic.isHealthy()) {
                log("注意：本轮录音期间虚拟麦克风失效，页面这一段可能是静音")
            }
            sleep(IF_SETTLE_MS)

            // 最后一次说完就到此为止：对方不会再有下一句，不该再空等 15 秒。
            // （等待期间日志里的「等待对方回复超时」就是这段无效等待留下的）
            val isLastTurn = spoken + 1 >= remaining
            if (isLastTurn) {
                log("第 ${doneTurns + spoken + 1} 轮是最后一轮，说完即结束，不等对方回复")
            } else if (waitNewText(svc, before, 15_000)) {
                val after = readEnglishTexts(svc)
                val fresh = after.filter { it !in before }
                // DOM 顺序：我方语音转写在前、对方回复在后，取最后一条作为对方的下一句
                pendingPartnerText = fresh.lastOrNull() ?: after.lastOrNull().orEmpty()
                log("已收到对方新回复：新增 ${fresh.size} 条（说话前 ${before.size} 条，现在 ${after.size} 条）")
                logBlock("对方新回复", pendingPartnerText)
            } else {
                log("等待对方回复超时")
                logBlock("超时页面最后 3 条", readEnglishTexts(svc).takeLast(3).joinToString("\n"))
            }
            sleep(600)
            spoken++
        }
        // 干跑绝不提交：否则只是看一眼页面就把练习交上去了
        if (autoSubmit && running && !dryRun) {
            val svc = AutoAccessibilityService.instance
            if (svc != null) endPractice(svc)
        }
        finish()
    }

    /** 点击左下角「结束练习」，并处理二次确认。 */
    private fun endPractice(svc: AutoAccessibilityService) {
        log("等待「结束练习」按钮…")
        var node: AccessibilityNodeInfo? = null
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            node = findNodeByText(svc, "结束练习")
            if (node != null) break
            sleep(500)
        }
        if (node == null) {
            log("未找到「结束练习」按钮，放弃提交")
            return
        }
        val clicked = A11yGestures.click(appCtx, svc, node)
        log(if (clicked) "已点击「结束练习」" else "点击「结束练习」失败")
        sleep(1500)
        val confirmLabels = listOf("确认结束", "确定结束", "确认", "确定", "提交")
        var confirmed = false
        for (label in confirmLabels) {
            if (clickLabel(svc, label)) {
                log("已点击二次确认：$label")
                confirmed = true
                break
            }
        }
        if (!confirmed) {
            log("未发现二次确认弹窗（可能直接结束）")
        }
        sleep(1500)
    }

    /**
     * 点一个文案：定位走 a11y 底座，点击走三级降级（无障碍动作 → 手势 → shell）。
     *
     * 原来只用 ACTION_CLICK，而学习通 WebView 里它经常返回 true 却不翻页/不响应。
     */
    private fun clickLabel(svc: AutoAccessibilityService, label: String): Boolean {
        val node = findNodeByText(svc, label) ?: return false
        return A11yGestures.click(appCtx, svc, node)
    }

    /** 按文案片段定位（跨窗口；弹窗、独立面板都能命中）。 */
    private fun findNodeByText(
        svc: AutoAccessibilityService,
        text: String
    ): AccessibilityNodeInfo? = A11yNodes.find(
        svc,
        A11yNodes.NodeQuery(
            text = text,
            textMode = A11yNodes.MatchMode.CONTAINS,
            screen = A11yNodes.ScreenFilter.HORIZONTAL
        ),
        A11yNodes.Scope.WINDOWS,
        CHAOXING_PACKAGE
    )

    private fun finish() {
        running = false
        log("情景对话结束")
    }

    /**
     * 说话前确认虚拟麦还活着，不活着就地重建。
     *
     * 情景对话每轮都会让学习通打开、关闭一次录音会话，系统的音频策略跟着变，
     * loopback 轨道会失效 —— 而此时 `write()` 仍然返回成功，页面录到的是静音。
     * 单词跟读早就有这个逐词自愈（`ensureEngineBeforeSpeak`），这里之前只在启动时
     * 检查过一次，所以跑几轮之后就不出声了。
     */
    private fun ensureMicBeforeSpeak(ctx: Context): Boolean {
        // 每轮留一行证据：掉麦时靠它定位是「轨道断了」还是「身份没了」
        log("麦克风：${VirtualMic.status()}，提权=${ShellElevation.isElevated}")
        if (VirtualMic.isHealthy()) return true
        log("虚拟麦克风已失效，重新部署…")
        if (VirtualMic.isDeployed) VirtualMic.stop()
        val ok = ensureEngine(ctx)
        if (ok) {
            log("虚拟麦克风已恢复：${VirtualMic.status()}")
        } else {
            log("虚拟麦克风恢复失败，停止：继续跑只会录到静音")
        }
        return ok
    }

    // ------------------------------------------------------------ engine

    /**
     * 确保虚拟麦就绪。
     *
     * @param force true 时**不复用**上一轮部署的轨道，先销毁再重建。
     *   实测同一个进程里连续做第二个练习时，旧轨判活正常（播放头在推进）但录音端
     *   已经被上一轮的会话带走，表现为录到真实麦克风、或开头缺一截；杀进程重进
     *   （等于重新 deploy）就正常，所以这里按「每个任务都重新部署」处理。
     */
    private fun ensureEngine(ctx: Context, force: Boolean = false): Boolean {
        if (force && VirtualMic.isDeployed) {
            log("重建虚拟麦克风（不复用上一轮的轨道）")
            VirtualMic.stop()
            sleep(300)
        }
        // 麦克风已经部署过：写 PCM 不需要 shell 身份，不必再跑 instrumentation。
        // 反复提权会解绑无障碍服务，而 MIUI/HyperOS 上重绑经常不生效（表现为"无障碍服务未连接"）。
        // 用 isHealthy() 而不是 isDeployed：轨道可能已经失效但标志还在，见 VirtualMic 的注释。
        if (VirtualMic.isHealthy()) {
            log("虚拟麦克风已在运行，跳过提权")
            return true
        }
        if (VirtualMic.isDeployed) {
            log("虚拟麦克风状态异常（轨道已失效），重新部署")
            VirtualMic.stop()
        }
        var engineReady = false
        for (attempt in 0 until 2) {
            if (!ShellElevation.isElevated) {
                // 上一次运行的 instrumentation 可能还挂着，会让本次 adopt 静默失败：
                // 先作废旧身份再提权，保证每次都是干净的 adoption。
                ShellElevation.invalidate()
                sleep(400)
                log(if (attempt == 0) "Shizuku 提权…" else "重新提权…")
                val ok = kotlinx.coroutines.runBlocking {
                    ShellElevation.elevate(
                        ctx,
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
                    )
                }
                if (!ok) {
                    log("提权失败，请检查 Shizuku")
                    return false
                }
            }
            if (VirtualMic.isHealthy()) {
                engineReady = true
                break
            }
            val r = VirtualMic.start(ctx)
            if (r.isSuccess) {
                // 不再 release()：身份要一直持有，否则录音 session 重建时会因缺少
                // MODIFY_AUDIO_ROUTING 而静默失效（采到真实环境音）。
                sleep(600)
                engineReady = true
                break
            }
            log("虚拟麦启动失败：${r.exceptionOrNull()?.message}")
            // isElevated 可能是过期的（instrumentation 已结束）：作废后重新提权再试一次
            ShellElevation.invalidate()
            // 等上一次 instrumentation 完全退出，再重新提权
            sleep(1500)
        }
        if (!engineReady) {
            log("虚拟麦启动失败：提权未生效，请把 AutoRead 从最近任务划掉后重试")
            return false
        }
        if (AutoAccessibilityService.instance == null) {
            A11ySession.ensureAccessibility(ctx)
            var waited = 0
            while (waited < 6000 && AutoAccessibilityService.instance == null && running) {
                sleep(400)
                waited += 400
            }
        }
        return AutoAccessibilityService.instance != null
    }

    /** 等无障碍连上（5 秒）。重绑逻辑已收进 [A11ySession.ensureAccessibility]。 */
    private fun waitForService(): AutoAccessibilityService? =
        session?.awaitService(5000, 300) ?: AutoAccessibilityService.instance

    // ------------------------------------------------------------ page

    /**
     * 统计页面已经完成的对话轮数。
     * 学习通每完成一轮用户朗读都会插入一条「发音：xx」评分，用它计数最稳。
     */
    private fun countCompletedTurns(svc: AutoAccessibilityService): Int {
        return allTextsOfPage(svc).count { it.matches(Regex("^发音\\s*[:：].*")) }
    }

    /**
     * 页面上的全部文本（不要求可见、不要求在屏内）。
     *
     * 用 [A11yNodes.entries] 单次遍历取快照：轮数统计与「页面是否稳定」都基于它，
     * 反复走无障碍树会明显拖慢对话节奏。
     */
    private fun allTextsOfPage(svc: AutoAccessibilityService): List<String> =
        A11yNodes.entries(
            svc,
            pkg = CHAOXING_PACKAGE,
            scope = A11yNodes.Scope.WINDOWS,
            visibleOnly = false,
            onScreenOnly = false
        ).map { it.text }.filter { it.isNotBlank() }

    /** 一次读屏的统计：说明哪些节点被采信、哪些因为什么被丢弃。 */
    private class ReadStats {
        var total = 0
        var short = 0
        var invisible = 0
        var cjk = 0
        var noLatin = 0
        var outside = 0
        var image = 0
        var token = 0
    }

    /**
     * 收集页面上「像英文对话」的文本。
     * detail=true 时逐节点打印来源（控件类/资源 id/屏幕坐标）与采信、丢弃原因，用于排查读错了什么。
     *
     * 过滤规则是实测定出来的，不要放宽：
     * - WebView 里 Image 节点的 text 是 base64 片段（`4GQyvWf…Png==`），不是对话内容；
     * - 正常英文句子至少 3 个词，base64 / URL 这类长串没有空格；
     * - 界面上的「发音：90」「结束练习」是中文，靠 CJK 表排除。
     *
     * 屏幕宽度必须用 [A11yNodes.screenWidth]（整屏），不能用 displayMetrics ——
     * 后者少掉状态栏 142px，底部「长按说话」一带会被误判离屏。
     */
    private fun readEnglishTexts(
        svc: AutoAccessibilityService,
        detail: Boolean = false,
        stats: ReadStats? = null
    ): List<String> {
        val width = A11yNodes.screenWidth(svc)
        val out = ArrayList<String>()
        for (e in A11yNodes.entries(
            svc,
            pkg = CHAOXING_PACKAGE,
            scope = A11yNodes.Scope.WINDOWS,
            visibleOnly = false,
            onScreenOnly = false
        )) {
            val t = e.text
            if (t.isEmpty()) continue
            val r = e.rect
            val visible = runCatching { e.node.isVisibleToUser }.getOrDefault(false)
            val long = t.length > 15
            val hasLatin = t.any { it in 'a'..'z' || it in 'A'..'Z' }
            val hasCjk = t.any { it in CJK }
            val inScreen = r.width() > 0 && r.left >= 0 && r.right <= width
            val image = e.className == "android.widget.Image"
            val sentence = t.count { it == ' ' } >= 2
            val ok = visible && long && hasLatin && !hasCjk && inScreen && !image && sentence
            // 互斥统计：每个节点只记首要丢弃原因，保证 采信 + 各原因 = 总节点数
            stats?.let {
                it.total++
                when {
                    !visible -> it.invisible++
                    !inScreen -> it.outside++
                    hasCjk -> it.cjk++
                    image -> it.image++
                    !long -> it.short++
                    !hasLatin -> it.noLatin++
                    !sentence -> it.token++
                }
            }
            // 只打印「含英文」的候选，避免「结束练习」「发音：90」这类中文节点刷屏
            if (detail && (hasLatin || image)) {
                val src = describe(e)
                if (ok) {
                    log("采信 ${t.length} 字 ← $src\n     \"${clip(t)}\"")
                } else {
                    val why = buildString {
                        if (!visible) append("不可见 ")
                        if (!inScreen) append("超屏/零宽 ")
                        if (hasCjk) append("含中文 ")
                        if (image) append("图片节点 ")
                        if (!long) append("长度≤15 ")
                        if (!sentence) append("无空格长串 ")
                    }.trim()
                    log("丢弃[$why] ← $src\n     \"${clip(t)}\"")
                }
            }
            if (ok) out.add(t)
        }
        return out
    }

    /** 节点来源描述：控件类 + 资源 id + 屏幕坐标 + 两级祖先（WebView 内节点没有 id，靠祖先定位区域）。 */
    private fun describe(e: A11yNodes.Entry): String {
        val cls = e.className.substringAfterLast('.').ifBlank { "?" }
        val id = e.id.substringAfterLast('/').ifBlank { "-" }
        val chain = ArrayList<String>()
        var p = runCatching { e.node.parent }.getOrNull()
        while (p != null && chain.size < 2) {
            val cur: AccessibilityNodeInfo = p
            val pc = cur.className?.toString()?.substringAfterLast('.') ?: "?"
            val pid = runCatching { cur.viewIdResourceName }.getOrNull()?.substringAfterLast('/')
            chain.add(if (pid.isNullOrBlank()) pc else "$pc#$pid")
            p = runCatching { cur.parent }.getOrNull()
        }
        val up = if (chain.isEmpty()) "" else " ↑" + chain.joinToString("<")
        return "$cls#$id [${e.rect.left},${e.rect.top}][${e.rect.right},${e.rect.bottom}]$up"
    }

    private fun clip(text: String, max: Int = 90): String {
        val one = text.replace("\r", "").replace("\n", " ⏎ ")
        return if (one.length <= max) one else one.take(max) + "…(共 ${one.length} 字)"
    }

    private fun isChaoxing(svc: AutoAccessibilityService): Boolean {
        val root = A11yNodes.appRoot(svc, CHAOXING_PACKAGE) ?: return false
        return runCatching { root.packageName?.toString() }.getOrNull() == CHAOXING_PACKAGE
    }

    /**
     * 等待页面稳定 1.2 秒；[requireEnabled] 时还要「长按说话」按钮 enabled。
     *
     * 干跑不需要按钮可用（只读页面、不按麦），否则练习已结束或按钮被禁用时
     * 连读屏都测不了。
     */
    private fun waitReadyToSpeak(
        svc: AutoAccessibilityService,
        timeoutMs: Long,
        requireEnabled: Boolean = true
    ): Boolean {
        var lastSig = ""
        var lastChange = System.currentTimeMillis()
        val deadline = System.currentTimeMillis() + timeoutMs
        var loggedWaiting = false
        while (System.currentTimeMillis() < deadline) {
            val sig = allTextsOfPage(svc).joinToString("|")
            val now = System.currentTimeMillis()
            if (sig != lastSig) {
                if (DEBUG_SETTLE && lastSig.isNotEmpty()) {
                    log("页面变化：${lastSig.length}→${sig.length} 字，末尾=\"${sig.takeLast(40)}\"")
                }
                lastSig = sig
                lastChange = now
            }
            val node = findButtonNode(svc, "长按说话")
            val enabled = node?.let { n -> runCatching { n.isEnabled }.getOrDefault(false) } ?: false
            if (now - lastChange > 1200 && (enabled || !requireEnabled)) {
                return true
            }
            if (!loggedWaiting) {
                loggedWaiting = true
                log("等待对方回复完成（按钮可用=$enabled，页面稳定中）…")
            }
            sleep(300)
        }
        return false
    }

    /** 「长按说话」按钮节点（精确文案，要求横向完整在屏内）。 */
    private fun findButtonNode(svc: AutoAccessibilityService, label: String): AccessibilityNodeInfo? =
        A11yNodes.find(
            svc,
            A11yNodes.NodeQuery(text = label, screen = A11yNodes.ScreenFilter.HORIZONTAL),
            A11yNodes.Scope.WINDOWS,
            CHAOXING_PACKAGE
        )

    /**
     * 按钮的可见边界（可能含子文案，所以用包含匹配）。
     *
     * 取 [A11yNodes.visibleBounds] 而不是 boundsInScreen：滚动容器里被裁掉的部分
     * 点不到，按可见区域算中点才稳。
     */
    private fun findButton(svc: AutoAccessibilityService, label: String): Rect? {
        val node = A11yNodes.find(
            svc,
            A11yNodes.NodeQuery(
                text = label,
                textMode = A11yNodes.MatchMode.CONTAINS,
                screen = A11yNodes.ScreenFilter.HORIZONTAL
            ),
            A11yNodes.Scope.WINDOWS,
            CHAOXING_PACKAGE
        ) ?: return null
        val r = A11yNodes.visibleBounds(node, svc)
        return if (r.width() > 0 && r.height() > 0) r else null
    }

    private fun waitNewText(
        svc: AutoAccessibilityService,
        before: Set<String>,
        timeoutMs: Long
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var logged = false
        var polls = 0
        while (System.currentTimeMillis() < deadline && running) {
            sleep(400)
            // 新气泡插在列表底部且页面不会自动滚动，每次轮询都先滚到底
            val scrolled = scrollToBottom(svc, useGesture = polls < 2)
            if (!logged) {
                log("等待对方回复：滚动到底=$scrolled")
                logged = true
            }
            sleep(200)
            polls++
            val fresh = readEnglishTexts(svc).filter { it !in before }
            // 我方语音转写先出现、对方回复后出现：等新增里有正常英文句子后，
            // 再留 1.2 秒让对方那句渲染完，避免把转写或图片当成对方的话
            if (fresh.any { it.count { c -> c == ' ' } >= 3 }) {
                sleep(1200)
                return true
            }
        }
        return false
    }

    /**
     * 把对话列表滚到底部：WebView 不会自动滚，新气泡会一直留在可视区外。
     *
     * 实测学习通这个页面**没有任何 isScrollable 节点**（滚动区在 WebView 内部，
     * 不暴露给无障碍），所以节点滚动基本必然失败，真正起作用的是上滑手势兜底。
     *
     * @param useGesture false 时只做节点滚动（轮询期间用，省时间）；
     *                   true 时节点不动就补一次上滑手势。
     * @return 是否有任一通道真的产生了滚动（含手势兜底）。
     */
    private fun scrollToBottom(svc: AutoAccessibilityService, useGesture: Boolean = false): Boolean {
        val root = A11yNodes.appRoot(svc, CHAOXING_PACKAGE) ?: return false
        var moved = false
        for (target in scrollables(root)) {
            for (i in 0 until 12) {
                val ok = runCatching {
                    target.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                }.getOrDefault(false)
                if (!ok) break
                moved = true
                sleep(100)
            }
            if (moved) break
        }
        if (!moved && useGesture) {
            // 节点滚动无效时用上滑手势兜底，轨迹避开底部「长按说话」按钮。
            // 走 A11yGestures：它会等 onCompleted，且与其它手势全局串行 ——
            // 直接 dispatchGesture 发出去就不管，会和长按说话撞车并被系统丢弃。
            val w = A11yNodes.screenWidth(svc)
            val h = A11yNodes.screenHeight(svc)
            val ok = A11yGestures.swipe(svc, w / 2, h * 84 / 100, w / 2, h * 68 / 100, steps = 10)
            log("节点滚动无效，改用上滑手势兜底：$ok")
            sleep(300)
            return ok
        }
        return moved
    }

    private fun scrollables(node: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || out.size >= 4) return
            if (n.isScrollable) out.add(n)
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(node)
        return out
    }

    private fun buildUserPrompt(texts: List<String>): String {
        val contextText = texts.takeLast(6).joinToString("\n")
        return "页面内容（情景说明与对方的话）：\n$contextText\n\n请给出我方下一条英文回复。"
    }

    // ------------------------------------------------------------ http

    private fun endpoint(baseUrl: String, path: String): String {
        val base = baseUrl.trim().trimEnd('/')
        return "$base/$path"
    }

    private fun requestChat(
        ctx: Context,
        baseUrl: String,
        apiKey: String,
        model: String,
        systemPrompt: String,
        history: JSONArray,
        userPrompt: String
    ): String? = runCatching {
        val url = URL(endpoint(baseUrl, "chat/completions"))
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 30000
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer $apiKey")
        }
        // 完整的 system + 历史多轮 + 本轮用户消息
        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            for (i in 0 until history.length()) put(history.get(i))
            put(JSONObject().put("role", "user").put("content", userPrompt))
        }
        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", TtsSettings.llmTemperature(ctx))
        val maxTokens = TtsSettings.llmMaxTokens(ctx)
        if (maxTokens > 0) body.put("max_tokens", maxTokens)
        if (TtsSettings.llmThinking(ctx)) {
            body.put("thinking", JSONObject().put("type", "enabled"))
            body.put("reasoning_effort", TtsSettings.llmReasoningEffort(ctx))
        } else {
            body.put("thinking", JSONObject().put("type", "disabled"))
        }
        val bodyText = body.toString()
        log(
            "chat 请求：model=$model，消息 ${messages.length()} 条（system 1 + 历史 ${history.length()} + 本轮 1），" +
                "thinking=${TtsSettings.llmThinking(ctx)}，effort=${TtsSettings.llmReasoningEffort(ctx)}，" +
                "temperature=${TtsSettings.llmTemperature(ctx)}，max_tokens=${TtsSettings.llmMaxTokens(ctx)}"
        )
        logBlock("chat-请求体", bodyText)
        conn.outputStream.use { it.write(bodyText.toByteArray()) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            log("chat 接口 HTTP $code：${text.take(160)}")
            return null
        }
        val message = JSONObject(text)
            .getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
        message.optString("reasoning_content").takeIf { it.isNotBlank() }?.let {
            log("思考内容 ${it.length} 字符")
        }
        val content = message.getString("content")
        content.trim().trim('"')
    }.getOrElse {
        log("chat 请求失败：${it.message}")
        null
    }

    // ------------------------------------------------------------ gesture

    /**
     * 长按说话。
     *
     * 必须走 [A11yGestures.longPress]：它会等 onCompleted，且与滚动等其它手势全局串行。
     * 原来的 `dispatchGesture(..., null, null)` 发出去就不管，调用方无从知道手势是否
     * 真被系统接受 —— 最坏情况是声音已经注入、按麦却被丢弃，这一轮静默作废。
     */
    private fun longPress(svc: AutoAccessibilityService, x: Int, y: Int, durationMs: Long): Boolean =
        A11yGestures.longPress(svc, x, y, durationMs)

    private fun sleep(ms: Long) {
        session?.sleep(ms) ?: runCatching { Thread.sleep(ms) }
    }

    private fun log(msg: String) {
        val s = session
        if (s != null) s.log(msg) else {
            Log.i(TAG, msg)
            LogBus.emit(msg)
        }
    }

    /** 多行日志块：逐行输出并带前缀，logcat 每条都带 tag，单行过长自动切段。 */
    private fun logBlock(title: String, body: String) {
        log("──── $title ────")
        val text = if (body.length > 6000) body.take(6000) + "\n…（共 ${body.length} 字符，已截断）" else body
        for (line in text.lines()) {
            if (line.isEmpty()) {
                log("│")
            } else {
                for (chunk in line.chunked(800)) log("│ $chunk")
            }
        }
        log("──── /$title ────")
    }

    private val CJK = "的一是了我不人在他有这个上们来到时大地为子中你说生国年着就那和要她出也得里后自以会家可下而过天去能对小多然于心学么之都好看起发当没成只如事把还用第样道想作种开美总从无情己面最女但现前些所同日手又行意动方期它头经长儿回位分爱老因很给名法间斯知世什两次使身者被高已亲其进此话常与活正感".toSet()
}
