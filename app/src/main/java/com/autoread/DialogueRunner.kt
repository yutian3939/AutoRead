package com.autoread

import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/**
 * 情景对话自动化：读页面 → 调 OpenAI 兼容接口生成英文回复 → TTS 注入虚拟麦 → 长按说话。
 */
object DialogueRunner {
    private const val TAG = "AutoRead.Dialogue"

    @Volatile
    private var running = false

    private var thread: Thread? = null

    fun isRunning(): Boolean = running

    fun start(context: Context, dryRun: Boolean = false) {
        if (running) return
        running = true
        thread = Thread({ loop(context.applicationContext, dryRun) }, "dialogue-runner").apply { start() }
    }

    /** 调试：只测试「结束练习 + 二次确认」，不跑对话。 */
    fun testEndPractice() {
        val svc = AutoAccessibilityService.instance
        if (svc == null) {
            LogBus.emit("无障碍未连接，无法测试结束练习")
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
        if (apiKey.isBlank()) {
            log("未填写 API Key，请在设置里填写")
            finish()
            return
        }
        if (!ensureEngine(ctx)) {
            finish()
            return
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
            if (!waitReadyToSpeak(svc, 30_000)) {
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
            val scrolled = scrollToBottom(svc)
            val before = readEnglishTexts(svc).toSet()
            val button = findButton(svc, "长按说话")
            val x = button?.centerX() ?: (svc.resources.displayMetrics.widthPixels / 2)
            val y = button?.centerY() ?: (svc.resources.displayMetrics.heightPixels * 94 / 100)
            // 按住时长按音频实际长度计算：音频时长 + 800ms 尾部，避免长句被截断
            val audioMs = (pcm.size * 1000L) / MicInjector.SAMPLE_RATE
            val holdMs = (audioMs + 800L).coerceIn(2500L, 30000L)

            log("音频 ${audioMs}ms，长按说话 ${holdMs}ms @($x,$y)；滚动到底=$scrolled，说话前可见 ${before.size} 条")
            MicInjector.playPcm(pcm)
            sleep(60)
            longPress(svc, x, y, holdMs)
            sleep(holdMs + 300)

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
        if (autoSubmit && running) {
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
        val clicked = clickNodeOrParent(node)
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

    private fun clickLabel(svc: AutoAccessibilityService, label: String): Boolean {
        val node = findNodeByText(svc, label) ?: return false
        return clickNodeOrParent(node)
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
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
        return false
    }

    private fun findNodeByText(
        svc: AutoAccessibilityService,
        text: String
    ): AccessibilityNodeInfo? {
        val root = svc.rootInActiveWindow ?: return null
        val width = svc.resources.displayMetrics.widthPixels
        return findNodeIn(root, text, width)
    }

    private fun findNodeIn(
        node: AccessibilityNodeInfo?,
        text: String,
        screenWidth: Int
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val t = node.text?.toString()?.trim()
        if (!t.isNullOrEmpty() && t.contains(text)) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.left >= 0 && r.right <= screenWidth) return node
        }
        for (i in 0 until node.childCount) {
            val found = findNodeIn(node.getChild(i), text, screenWidth)
            if (found != null) return found
        }
        return null
    }

    private fun finish() {
        running = false
        log("情景对话结束")
    }

    // ------------------------------------------------------------ engine

    private fun ensureEngine(ctx: Context): Boolean {
        // 麦克风已经部署过：写 PCM 不需要 shell 身份，不必再跑 instrumentation。
        // 反复提权会解绑无障碍服务，而 MIUI/HyperOS 上重绑经常不生效（表现为“无障碍服务未连接”）。
        if (MicInjector.isDeployed) {
            log("虚拟麦克风已在运行，跳过提权")
            return true
        }
        var engineReady = false
        for (attempt in 0 until 2) {
            if (!Elevation.isElevated) {
                // 上一次运行的 instrumentation 可能还挂着，会让本次 adopt 静默失败：
                // 先作废旧身份再提权，保证每次都是干净的 adoption。
                Elevation.invalidate()
                sleep(400)
                log(if (attempt == 0) "Shizuku 提权…" else "重新提权…")
                val ok = kotlinx.coroutines.runBlocking {
                    Elevation.elevate(ctx, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO))
                }
                if (!ok) {
                    log("提权失败，请检查 Shizuku")
                    return false
                }
            }
            if (MicInjector.isDeployed) {
                engineReady = true
                break
            }
            val r = MicInjector.start(ctx)
            if (r.isSuccess) {
                Elevation.release()
                sleep(1200)
                engineReady = true
                break
            }
            log("虚拟麦启动失败：${r.exceptionOrNull()?.message}")
            // isElevated 可能是过期的（instrumentation 已结束）：作废后重新提权再试一次
            Elevation.invalidate()
            // 等上一次 instrumentation 完全退出，再重新提权
            sleep(1500)
        }
        if (!engineReady) {
            log("虚拟麦启动失败：提权未生效，请把 AutoRead 从最近任务划掉后重试")
            return false
        }
        if (AutoAccessibilityService.instance == null) {
            rebindAccessibility(ctx)
            var waited = 0
            while (waited < 6000 && AutoAccessibilityService.instance == null && running) {
                sleep(400)
                waited += 400
            }
        }
        return AutoAccessibilityService.instance != null
    }

    private fun rebindAccessibility(ctx: Context) {
        val expected = ctx.packageName + "/" + AutoAccessibilityService::class.java.name
        val cr = ctx.contentResolver
        val current = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        val others = current.split(':').filter { it.isNotBlank() && it != expected }
        val off = others.joinToString(":")
        val on = if (off.isBlank()) expected else "$off:$expected"
        val exec = com.indidevs.android.shellom.integrations.shizuku.ShizukuExecutor(autoRequestPermission = false)
        runCatching {
            kotlinx.coroutines.runBlocking {
                exec.execute("settings put secure enabled_accessibility_services '$off'")
            }
            sleep(300)
            kotlinx.coroutines.runBlocking {
                exec.execute("settings put secure enabled_accessibility_services '$on'")
                exec.execute("settings put secure accessibility_enabled 1")
            }
        }
        log("已通过 Shizuku 重绑无障碍")
    }

    private fun waitForService(): AutoAccessibilityService? {
        var waited = 0
        while (waited < 5000 && running) {
            AutoAccessibilityService.instance?.let { return it }
            sleep(300)
            waited += 300
        }
        return AutoAccessibilityService.instance
    }

    // ------------------------------------------------------------ page

    /**
     * 统计页面已经完成的对话轮数。
     * 学习通每完成一轮用户朗读都会插入一条「发音：xx」评分，用它计数最稳。
     */
    private fun countCompletedTurns(svc: AutoAccessibilityService): Int {
        return readAllTexts(svc).count { it.matches(Regex("^发音\\s*[:：].*")) }
    }

    /** 读取整棵树的所有文本（不要求可见）。 */
    private fun readAllTexts(svc: AutoAccessibilityService): List<String> {
        val root = svc.rootInActiveWindow ?: return emptyList()
        val out = ArrayList<String>()
        collectAllText(root, out)
        return out
    }

    private fun collectAllText(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        if (node == null) return
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        for (i in 0 until node.childCount) collectAllText(node.getChild(i), out)
    }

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
     */
    private fun readEnglishTexts(
        svc: AutoAccessibilityService,
        detail: Boolean = false,
        stats: ReadStats? = null
    ): List<String> {
        val root = svc.rootInActiveWindow ?: return emptyList()
        val width = svc.resources.displayMetrics.widthPixels
        val out = ArrayList<String>()
        collect(root, out, width, detail, stats)
        return out
    }

    private fun collect(
        node: AccessibilityNodeInfo?,
        out: MutableList<String>,
        width: Int,
        detail: Boolean = false,
        stats: ReadStats? = null
    ) {
        if (node == null) return
        val t = node.text?.toString()?.trim()
        if (!t.isNullOrEmpty()) {
            val r = Rect()
            node.getBoundsInScreen(r)
            val visible = node.isVisibleToUser
            val long = t.length > 15
            val hasLatin = t.any { it in 'a'..'z' || it in 'A'..'Z' }
            val hasCjk = t.any { it in CJK }
            val inScreen = r.width() > 0 && r.left >= 0 && r.right <= width
            // WebView 里图片节点的 text 是 base64 片段（如 4GQyvWf...Png==），不是对话内容
            val image = node.className?.toString() == "android.widget.Image"
            // 正常英文句子至少 3 个词；base64 / URL 这类长串没有空格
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
                val src = describe(node, r)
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
        for (i in 0 until node.childCount) {
            collect(node.getChild(i), out, width, detail, stats)
        }
    }

    /** 节点来源描述：控件类 + 资源 id + 屏幕坐标 + 两级祖先（WebView 内节点没有 id，靠祖先定位区域）。 */
    private fun describe(node: AccessibilityNodeInfo, r: Rect): String {
        val cls = node.className?.toString()?.substringAfterLast('.') ?: "?"
        val id = runCatching { node.viewIdResourceName }.getOrNull()
            ?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "-"
        val chain = ArrayList<String>()
        var p = runCatching { node.parent }.getOrNull()
        while (p != null && chain.size < 2) {
            val pc = p.className?.toString()?.substringAfterLast('.') ?: "?"
            val pid = runCatching { p.viewIdResourceName }.getOrNull()?.substringAfterLast('/')
            chain.add(if (pid.isNullOrBlank()) pc else "$pc#$pid")
            p = runCatching { p.parent }.getOrNull()
        }
        val up = if (chain.isEmpty()) "" else " ↑" + chain.joinToString("<")
        return "$cls#$id [${r.left},${r.top}][${r.right},${r.bottom}]$up"
    }

    private fun clip(text: String, max: Int = 90): String {
        val one = text.replace("\r", "").replace("\n", " ⏎ ")
        return if (one.length <= max) one else one.take(max) + "…(共 ${one.length} 字)"
    }

    private fun isChaoxing(svc: AutoAccessibilityService): Boolean {
        val pkg = svc.rootInActiveWindow?.packageName?.toString() ?: return false
        return pkg == "com.chaoxing.mobile"
    }

    /** 等待「长按说话」可用：页面文本稳定 1.2 秒，且按钮节点 enabled。 */
    private fun waitReadyToSpeak(svc: AutoAccessibilityService, timeoutMs: Long): Boolean {
        var lastSig = ""
        var lastChange = System.currentTimeMillis()
        val deadline = System.currentTimeMillis() + timeoutMs
        var loggedWaiting = false
        while (System.currentTimeMillis() < deadline) {
            val sig = allTexts(svc)
            val now = System.currentTimeMillis()
            if (sig != lastSig) {
                lastSig = sig
                lastChange = now
            }
            val node = findButtonNode(svc, "长按说话")
            val enabled = node?.isEnabled ?: false
            if (now - lastChange > 1200 && enabled) {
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

    private fun allTexts(svc: AutoAccessibilityService): String {
        val root = svc.rootInActiveWindow ?: return ""
        val sb = StringBuilder()
        appendTexts(root, sb)
        return sb.toString()
    }

    private fun appendTexts(node: AccessibilityNodeInfo?, sb: StringBuilder) {
        if (node == null) return
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { sb.append(it).append('|') }
        for (i in 0 until node.childCount) {
            appendTexts(node.getChild(i), sb)
        }
    }

    private fun findButtonNode(svc: AutoAccessibilityService, label: String): AccessibilityNodeInfo? {
        val root = svc.rootInActiveWindow ?: return null
        val width = svc.resources.displayMetrics.widthPixels
        return findButtonNodeIn(root, label, width)
    }

    private fun findButtonNodeIn(
        node: AccessibilityNodeInfo?,
        label: String,
        screenWidth: Int
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val t = node.text?.toString()
        if (!t.isNullOrEmpty() && t.trim() == label) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.left >= 0 && r.right <= screenWidth) return node
        }
        for (i in 0 until node.childCount) {
            val found = findButtonNodeIn(node.getChild(i), label, screenWidth)
            if (found != null) return found
        }
        return null
    }

    private fun findButton(svc: AutoAccessibilityService, label: String): Rect? {
        val root = svc.rootInActiveWindow ?: return null
        return findButtonIn(root, label)
    }

    private fun findButtonIn(node: AccessibilityNodeInfo?, label: String): Rect? {
        if (node == null) return null
        val t = node.text?.toString()
        if (!t.isNullOrEmpty() && t.contains(label) && node.isVisibleToUser) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0) return r
        }
        for (i in 0 until node.childCount) {
            findButtonIn(node.getChild(i), label)?.let { return it }
        }
        return null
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

    /** 把对话列表滚到底部：WebView 不会自动滚，新气泡会一直留在可视区外。 */
    private fun scrollToBottom(svc: AutoAccessibilityService, useGesture: Boolean = false): Boolean {
        val root = svc.rootInActiveWindow ?: return false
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
            // 节点滚动无效时用上滑手势兜底，轨迹避开底部「长按说话」按钮
            val w = svc.resources.displayMetrics.widthPixels
            val h = svc.resources.displayMetrics.heightPixels
            swipe(svc, w / 2, h * 84 / 100, w / 2, h * 68 / 100, 300)
            sleep(300)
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

    private fun swipe(
        svc: AutoAccessibilityService,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long
    ) {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        svc.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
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

    private fun longPress(svc: AutoAccessibilityService, x: Int, y: Int, durationMs: Long) {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        svc.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        LogBus.emit(msg)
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
