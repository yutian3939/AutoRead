package com.autoread

import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

// ==== REFACTOR 计划标记（分支 dlx_dev_dev，完整说明见根目录 REFACTOR_PLAN.md）====
// TODO(REF-1) 无障碍树递归遍历 4 份重复：collect:328 / findNodeIn:230 / findButtonNodeIn:398 / findButtonIn:422
//   → 抽 A11y.kt，与 Runner 的 4 份合并
// TODO(REF-2) longPress:672 与 Runner.longPress:661 逐字相同 → Gesture.kt
// TODO(REF-3) log:685 与 Runner.log:832 逐字相同 → LogBus.i(tag, msg)
// TODO(REF-4) sleep:678 与 Runner.sleep:793 逐字相同 → 公共 util
// TODO(REF-5) ensureEngine:256 / rebindAccessibility:287 与 Runner 同名实现逐行近似 → 抽 Engine.kt
// TODO(REF-6) requestChat:462 / requestTts:506 / baiduTts:577 / googleTts:614 的 HttpURLConnection 样板 → 抽 Http.kt
//   原因：超时值四处不一致（4s/10s/15s），集中后才能显式传参而不是隐式继承
// TODO(REF-7) baiduTts:577 与 googleTts:614 除 URL 外一字不差（各约 40 行）；
//   与 requestTts:536 共用「下载 mp3 → 临时文件 → decodeFileToPcm48k → 删文件」三处同构
//   → Pronouncer.decodeUrl() + ShortArray.concat()
// TODO(REF-8) clickNodeOrParent:203 上溯深度 4，Runner.clickText:356 是 3 → 统一到 A11y.click
// TODO(REF-10) CJK:690 与 Runner.CJK:837 完整重复；isChaoxing:345 硬编码 "com.chaoxing.mobile"；「长按说话」重复
//   → 抽 ChaoxingUi.kt
// TODO(REF-11) 长按时长公式 144 行与 Runner:281 同构但参数不同 → MicInjector.holdMsFor(pcm, pad, min, max)
// ==== 标记结束（行号为标记时快照，改动后请以 REFACTOR_PLAN.md 为准）====

/**
 * 情景对话自动化：读页面 → 调 OpenAI 兼容接口生成英文回复 → TTS 注入虚拟麦 → 长按说话。
 */
object DialogueRunner {
    private const val TAG = "AutoRead.Dialogue"

    @Volatile
    private var running = false

    private var thread: Thread? = null

    fun isRunning(): Boolean = running

    fun start(context: Context) {
        if (running) return
        running = true
        thread = Thread({ loop(context.applicationContext) }, "dialogue-runner").apply { start() }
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

    fun stop() {
        running = false
        log("已停止")
    }

    private fun loop(ctx: Context) {
        val baseUrl = DialogueSettings.baseUrl(ctx)
        val apiKey = DialogueSettings.apiKey(ctx)
        var model = DialogueSettings.model(ctx)
        if (baseUrl.contains("deepseek", ignoreCase = true) &&
            model == DialogueSettings.DEFAULT_MODEL
        ) {
            model = "deepseek-chat"
            log("检测到 DeepSeek 接口，模型自动改用 deepseek-chat")
        }
        val systemPrompt = DialogueSettings.prompt(ctx)
        val rounds = DialogueSettings.rounds(ctx)
        val ttsModel = DialogueSettings.ttsModel(ctx)
        val voice = DialogueSettings.voice(ctx)
        val ttsProvider = DialogueSettings.ttsProvider(ctx)
        val autoSubmit = DialogueSettings.autoSubmit(ctx)

        log("情景对话启动：轮数=$rounds，模型=$model，TTS=$ttsModel/$voice")
        if (apiKey.isBlank()) {
            log("未填写 API Key，请在设置里填写")
            finish()
            return
        }
        if (!ensureEngine(ctx)) {
            finish()
            return
        }

        for (round in 1..rounds) {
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
            if (!waitReadyToSpeak(svc, 30_000)) {
                log("等待对方回复完成超时，停止")
                break
            }
            val pageText = readEnglishTexts(svc)
            if (pageText.isEmpty()) {
                log("页面没有可读的英文内容")
                sleep(1000)
                continue
            }
            val userPrompt = buildUserPrompt(pageText)
            log("第 $round 轮：请求回复…")
            val reply = requestChat(baseUrl, apiKey, model, systemPrompt, userPrompt)
            if (reply.isNullOrBlank()) {
                log("生成回复失败")
                break
            }
            log("AI 回复：$reply")

            var pcm = synth(reply, ttsProvider, baseUrl, apiKey, ttsModel, voice)
            if (pcm == null || pcm.isEmpty()) {
                log("TTS 失败（当前方案不可用，可在设置里换方案）")
                break
            }
            log("TTS 就绪：${pcm.size} 采样")

            val before = readEnglishTexts(svc).toSet()
            val button = findButton(svc, "长按说话")
            val x = button?.centerX() ?: (svc.resources.displayMetrics.widthPixels / 2)
            val y = button?.centerY() ?: (svc.resources.displayMetrics.heightPixels * 94 / 100)
            // 按住时长按音频实际长度计算：音频时长 + 800ms 尾部，避免长句被截断
            val audioMs = (pcm.size * 1000L) / MicInjector.SAMPLE_RATE
            val holdMs = (audioMs + 800L).coerceIn(2500L, 30000L)

            log("音频 ${audioMs}ms，长按说话 ${holdMs}ms @($x,$y)")
            MicInjector.playPcm(pcm)
            sleep(60)
            longPress(svc, x, y, holdMs)
            sleep(holdMs + 300)

            if (waitNewText(svc, before, 15_000)) {
                log("已收到对方新回复")
            } else {
                log("等待对方回复超时")
            }
            sleep(600)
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
        if (!Elevation.isElevated) {
            log("Shizuku 提权…")
            val ok = kotlinx.coroutines.runBlocking {
                Elevation.elevate(ctx, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO))
            }
            if (!ok) {
                log("提权失败，请检查 Shizuku")
                return false
            }
        }
        if (!MicInjector.isDeployed) {
            val r = MicInjector.start(ctx)
            if (r.isFailure) {
                log("虚拟麦启动失败：${r.exceptionOrNull()?.message}")
                return false
            }
            Elevation.release()
            sleep(1200)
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

    private fun readEnglishTexts(svc: AutoAccessibilityService): List<String> {
        val root = svc.rootInActiveWindow ?: return emptyList()
        val width = svc.resources.displayMetrics.widthPixels
        val out = ArrayList<String>()
        collect(root, out, width)
        return out
    }

    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<String>, width: Int) {
        if (node == null) return
        val t = node.text?.toString()?.trim()
        if (!t.isNullOrEmpty() && node.isVisibleToUser && t.length > 15) {
            val r = Rect()
            node.getBoundsInScreen(r)
            val hasLatin = t.any { it in 'a'..'z' || it in 'A'..'Z' }
            val hasCjk = t.any { it in CJK }
            if (hasLatin && !hasCjk && r.width() > 0 && r.left >= 0 && r.right <= width) {
                out.add(t)
            }
        }
        for (i in 0 until node.childCount) {
            collect(node.getChild(i), out, width)
        }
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
        while (System.currentTimeMillis() < deadline && running) {
            sleep(500)
            val now = readEnglishTexts(svc).toSet()
            if (now.any { it !in before }) return true
        }
        return false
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
        baseUrl: String,
        apiKey: String,
        model: String,
        systemPrompt: String,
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
        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            put(JSONObject().put("role", "user").put("content", userPrompt))
        }
        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", 0.7)
            .toString()
        conn.outputStream.use { it.write(body.toByteArray()) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            log("chat 接口 HTTP $code：${text.take(160)}")
            return null
        }
        val content = JSONObject(text)
            .getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
            .getString("content")
        content.trim().trim('"')
    }.getOrElse {
        log("chat 请求失败：${it.message}")
        null
    }

    private fun requestTts(
        baseUrl: String,
        apiKey: String,
        model: String,
        voice: String,
        text: String
    ): ShortArray? = runCatching {
        val url = URL(endpoint(baseUrl, "audio/speech"))
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 30000
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer $apiKey")
        }
        val body = JSONObject()
            .put("model", model)
            .put("input", text)
            .put("voice", voice)
            .put("response_format", "mp3")
            .toString()
        conn.outputStream.use { it.write(body.toByteArray()) }
        val code = conn.responseCode
        if (code !in 200..299) {
            val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
            log("tts 接口 HTTP $code：${err.take(160)}")
            return null
        }
        val bytes = conn.inputStream.use { it.readBytes() }
        val file = File(System.getProperty("java.io.tmpdir"), "tts_${System.currentTimeMillis()}.mp3")
        file.writeBytes(bytes)
        val pcm = Pronouncer.decodeFileToPcm48k(file)
        runCatching { file.delete() }
        pcm
    }.getOrElse {
        log("tts 请求失败：${it.message}")
        null
    }

    private fun synth(
        text: String,
        provider: String,
        baseUrl: String,
        apiKey: String,
        ttsModel: String,
        voice: String
    ): ShortArray? {
        return when (provider) {
            "api" -> {
                log("TTS 方案：接口 /audio/speech")
                requestTts(baseUrl, apiKey, ttsModel, voice, text)
            }
            "baidu" -> {
                log("TTS 方案：百度翻译（免费）")
                baiduTts(text)
            }
            "google" -> {
                log("TTS 方案：Google 翻译")
                googleTts(text)
            }
            else -> {
                log("TTS 方案：自动")
                requestTts(baseUrl, apiKey, ttsModel, voice, text)
                    ?: baiduTts(text)
                    ?: googleTts(text)
            }
        }
    }

    /** 百度翻译免费 TTS，国内可直连。 */
    private fun baiduTts(text: String): ShortArray? = runCatching {
        val chunks = splitForTts(text)
        val result = ArrayList<ShortArray>()
        for (chunk in chunks) {
            val q = java.net.URLEncoder.encode(chunk, "UTF-8")
            val url = URL("https://fanyi.baidu.com/gettts?lan=en&text=$q&spd=3&source=web")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 20000
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            if (conn.responseCode !in 200..299) {
                log("百度 TTS HTTP ${conn.responseCode}")
                return null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            val file = File(System.getProperty("java.io.tmpdir"), "btts_${System.currentTimeMillis()}.mp3")
            file.writeBytes(bytes)
            val pcm = Pronouncer.decodeFileToPcm48k(file)
            runCatching { file.delete() }
            result.add(pcm)
        }
        if (result.isEmpty()) return null
        val total = result.sumOf { it.size }
        val out = ShortArray(total)
        var pos = 0
        for (part in result) {
            System.arraycopy(part, 0, out, pos, part.size)
            pos += part.size
        }
        out
    }.getOrElse {
        log("百度 TTS 失败：${it.message}")
        null
    }

    /** 无 key 的兜底 TTS：Google 翻译语音，按句切分后拼接。 */
    private fun googleTts(text: String): ShortArray? = runCatching {
        val chunks = splitForTts(text)
        val result = ArrayList<ShortArray>()
        for (chunk in chunks) {
            val q = java.net.URLEncoder.encode(chunk, "UTF-8")
            val url = URL("https://translate.google.com/translate_tts?ie=UTF-8&q=$q&tl=en&client=tw-ob")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 20000
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            if (conn.responseCode !in 200..299) {
                log("google tts HTTP ${conn.responseCode}")
                return null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            val file = File(System.getProperty("java.io.tmpdir"), "gtts_${System.currentTimeMillis()}.mp3")
            file.writeBytes(bytes)
            val pcm = Pronouncer.decodeFileToPcm48k(file)
            runCatching { file.delete() }
            result.add(pcm)
        }
        if (result.isEmpty()) return null
        val total = result.sumOf { it.size }
        val out = ShortArray(total)
        var pos = 0
        for (part in result) {
            System.arraycopy(part, 0, out, pos, part.size)
            pos += part.size
        }
        out
    }.getOrElse {
        log("google tts 失败：${it.message}")
        null
    }

    private fun splitForTts(text: String): List<String> {
        val sentences = text.split(Regex("""(?<=[.!?])\s+"""))
        val chunks = ArrayList<String>()
        val sb = StringBuilder()
        for (sentence in sentences) {
            if (sb.isNotEmpty() && sb.length + sentence.length > 150) {
                chunks.add(sb.toString())
                sb.setLength(0)
            }
            if (sentence.length > 150) {
                chunks.add(sentence.take(150))
            } else {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(sentence)
            }
        }
        if (sb.isNotEmpty()) chunks.add(sb.toString())
        return if (chunks.isEmpty()) listOf(text.take(150)) else chunks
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

    private val CJK = "的一是了我不人在他有这个上们来到时大地为子中你说生国年着就那和要她出也得里后自以会家可下而过天去能对小多然于心学么之都好看起发当没成只如事把还用第样道想作种开美总从无情己面最女但现前些所同日手又行意动方期它头经长儿回位分爱老因很给名法间斯知世什两次使身者被高已亲其进此话常与活正感".toSet()
}
