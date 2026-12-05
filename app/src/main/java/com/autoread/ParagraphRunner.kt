package com.autoread

import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 自动完成学习通「段落跟读」。
 *
 * 流程（用户确认）：
 *  1. 页面有「跟读文本」+「开始跟读」
 *  2. 读取整段英文 → TTS 合成
 *  3. 点「开始跟读」→ 录音面板里点红圈开始录音
 *  4. 注入合成音频（录音时长 = 音频长度 + 余量）
 *  5. 点红圈暂停 → 点「上传」
 *  6. 开了「自动提交」就顺带点页面「提交」并确认弹窗，否则留给用户手动
 *
 * 页面上已有录音（显示「重新录制」）时，先点「重新录制」重新录。
 */
object ParagraphRunner {
    private const val TAG = "AutoRead.Paragraph"
    private const val CHAOXING_PACKAGE = "com.chaoxing.mobile"
    private const val RECORD_IDLE = "点击录音"
    private const val RECORDING = "点击暂停录音"
    private const val RECORD_PAUSED = "点击继续"
    private const val UPLOAD = "上传"

    @Volatile
    private var running = false

    private var thread: Thread? = null

    fun isRunning(): Boolean = running

    fun recentLogLines(): List<String> = LogBus.recentLines()

    fun addLogListener(listener: (String) -> Unit) = LogBus.addListener(listener)

    fun removeLogListener(listener: (String) -> Unit) = LogBus.removeListener(listener)

    fun start(context: Context) {
        if (running) return
        running = true
        thread = Thread({ loop(context.applicationContext) }, "paragraph-runner").apply { start() }
    }

    /** 停止：置标志 + 打断休眠。悬浮窗会 stopAll() 把所有任务停一遍，日志要能去重。 */
    fun stop() {
        if (!running) return
        running = false
        thread?.interrupt()
        log("已停止")
    }

    // ---------------------------------------------------------------- main

    private fun loop(ctx: Context) {
      try {
        loopInner(ctx)
      } catch (t: Throwable) {
        log("运行异常：${t.message}")
      } finally {
        running = false
      }
    }

    private fun loopInner(ctx: Context) {
        runCatching { ctx.startForegroundService(Intent(ctx, KeepAliveService::class.java)) }
        log("段落朗读启动：请把学习通「段落跟读」页切到前台")

        // 启动时录音面板还开着（上次中断）：按当前状态继续，不回到初始状态
        AutoAccessibilityService.instance?.let { s0 ->
            when (detect(s0)) {
                Step.PAUSED, Step.RECORDING -> {
                    log("检测到录音已暂停/录音中，直接继续完成上传")
                    if (runStateMachine(ctx, s0, ShortArray(0), 0)) {
                        log("完成：已上传")
                        finish()
                        return
                    }
                    log("继续失败，删除这段录音后重来")
                    closeRecorderPanel(ctx, s0)
                }
                Step.CONFIRM_OK -> {
                    log("启动时已是替换确认弹窗，点「确认」收尾")
                    tapConfirmReplace(ctx, s0)
                    sleep(1500)
                    finish()
                    return
                }
                Step.CONFIRM -> {
                    log("删除确认弹窗在，先点「取消」保留录音")
                    findTextAnywhere(s0, "取消")?.let { activate(ctx, s0, it) }
                    sleep(1500)
                }
                Step.PANEL_IDLE -> {
                    log("面板是空录音状态，删除后从页面重新开始")
                    closeRecorderPanel(ctx, s0)
                    sleep(1000)
                }
                else -> {}
            }
        }

        val svc = waitForPage(ctx)
        if (!running) return
        if (svc == null) {
            log("没找到「段落跟读」页（需要页面上有「跟读文本」），停止")
            finish()
            return
        }

        val paragraph = readParagraph(svc)
        if (paragraph.isNullOrBlank()) {
            log("没读到跟读文本，停止")
            finish()
            return
        }
        logBlock("跟读文本（${paragraph.length} 字符）", paragraph)

        val config = TtsEngine.resolve(ctx, TaskSettings.paragraphTtsProvider(ctx))
        log("TTS 方案：${config.provider}（${config.source}）")
        val pcm = TtsEngine.synthesize(ctx, paragraph, config)
        if (pcm == null || pcm.isEmpty()) {
            log("TTS 合成失败（可到 TTS 页测试或换方案），停止")
            finish()
            return
        }
        val audioMs = pcm.size * 1000L / MicInjector.SAMPLE_RATE
        log("TTS 就绪：${pcm.size} 采样（约 ${audioMs / 1000} 秒）")

        // 先准备好虚拟麦，再操作页面（提权会打断界面）
        if (!Runner.ensureEngine(ctx)) {
            finish()
            return
        }

        val ok = runStateMachine(ctx, svc, pcm, audioMs)
        if (ok) log("完成：已上传")
        else log("没有完成上传，请检查页面状态")
        finish()
    }

    private fun finish() {
        running = false
    }

    /** 等无障碍连接、切到学习通、并出现「跟读文本」。 */
    private fun waitForPage(ctx: Context): AutoAccessibilityService? {
        var waited = 0
        while (running && waited < 60_000) {
            val svc = AutoAccessibilityService.instance
            if (svc != null) {
                if (!isChaoxing(svc)) {
                    if (waited % 5000 == 0) log("等待切换到学习通页面…")
                } else if (findText(svc.rootInActiveWindow, "跟读文本") != null) {
                    return svc
                } else if (detect(svc) == Step.CONFIRM_OK || detect(svc) == Step.CONFIRM) {
                    return svc
                } else if (inRecorderPanel(svc)) {
                    log("录音面板残留，尝试用控件关闭")
                    closeRecorderPanel(ctx, svc)
                    sleep(1500)
                } else if (dismissPopup(svc)) {
                    // 只有剪贴板之类的系统弹窗算干扰，点掉再来一轮
                }
            } else {
                if (waited % 6000 == 0) log("等待无障碍服务连接…")
                // 重新绑定无障碍（重装应用后经常需要）
                if (waited % 3000 == 0) Runner.ensureAccessibility(ctx)
            }
            if (svc != null && svc.windows.isEmpty()) {
                if (waited % 4000 == 0) {
                    log("无障碍没有窗口，尝试重绑")
                    Runner.ensureAccessibility(ctx)
                }
            }
            sleep(500)
            waited += 500
        }
        return null
    }

    /** 关掉残留的录音面板：idle→点红圈开始，recording→点红圈暂停，paused→点「删除」。 */
    private fun closeRecorderPanel(ctx: Context, svc: AutoAccessibilityService): Boolean {
        repeat(8) {
            val root = svc.rootInActiveWindow ?: return false
            val del = findText(root, "删除")
            if (del != null) {
                log("点「删除」丢弃这段录音")
                activate(ctx, svc, del)
                sleep(1200)
                confirmDialog(ctx, svc)
                sleep(1500)
                return !inRecorderPanel(svc)
            }
            val rec = findText(root, RECORD_PAUSED) ?: findText(root, RECORDING)
            if (rec != null) {
                log("录音中/暂停，先点红圈")
                findClickableImageView()?.let { activate(ctx, svc, it) }
                sleep(1500)
                return@repeat
            }
            if (findText(root, RECORD_IDLE) != null) {
                log("面板 idle，点红圈开始再暂停")
                findClickableImageView()?.let { activate(ctx, svc, it) }
                sleep(1800)
                return@repeat
            }
            return false
        }
        return !inRecorderPanel(svc)
    }

    /** 删除录音这类操作会有二次确认弹窗，点掉确定。 */
    private fun confirmDialog(ctx: Context, svc: AutoAccessibilityService): Boolean {
        val labels = listOf("确定", "确认", "删除", "是", "继续")
        for (w in svc.windows) {
            if (pkgOf(w) != CHAOXING_PACKAGE) continue
            for (t in labels) {
                val btn = findText(w.root, t) ?: continue
                log("点确认弹窗「$t」")
                activate(ctx, svc, btn)
                sleep(1200)
                return true
            }
        }
        return false
    }

    /** 是否停在录音面板（AudioRecordActivity）里。 */
    private fun inRecorderPanel(svc: AutoAccessibilityService): Boolean {
        val root = svc.rootInActiveWindow ?: return false
        return findText(root, RECORD_IDLE) != null ||
            findText(root, RECORDING) != null ||
            findText(root, RECORD_PAUSED) != null
    }

    /** 点掉常见的系统弹窗（剪贴板提示等），返回是否点过。 */
    private fun dismissPopup(svc: AutoAccessibilityService): Boolean {
        val root = svc.rootInActiveWindow ?: return false
        val ok = findText(root, "知道了") ?: findText(root, "我知道了")
        if (ok != null) {
            log("点掉系统弹窗")
            clickNode(svc, ok)
            sleep(1200)
            return true
        }
        return false
    }

    // ---------------------------------------------------------------- flow

    /** 页面/面板当前处于哪一步。 */
    private enum class Step { PAGE, PANEL_IDLE, RECORDING, PAUSED, RESULT, POPUP, CONFIRM, CONFIRM_OK, UNKNOWN }

    private fun detect(svc: AutoAccessibilityService): Step {
        // 弹窗可能在独立窗口里，必须跨所有学习通窗口找
        // 确认替换弹窗：按钮行是单个 TextView「确认取消」（点击按左右半边区分）
        if (findTextAllWindows(svc, "确认取消") != null ||
            findTextContainsAllWindows(svc, "确认替换") != null
        ) return Step.CONFIRM_OK
        if (findTextAllWindows(svc, "取消") != null && findTextAllWindows(svc, "删除") != null) {
            return Step.CONFIRM
        }
        if (findTextAllWindows(svc, "知道了") != null) return Step.POPUP
        if (findTextAnywhere(svc, RECORDING) != null) return Step.RECORDING
        if (findTextAnywhere(svc, RECORD_PAUSED) != null) return Step.PAUSED
        if (findTextAnywhere(svc, RECORD_IDLE) != null) return Step.PANEL_IDLE
        if (findTextAnywhere(svc, "重新录制") != null ||
            findTextAnywhere(svc, "智能测评") != null
        ) return Step.RESULT
        if (findTextAnywhere(svc, "跟读文本") != null) return Step.PAGE
        return Step.UNKNOWN
    }

    /**
     * 状态机：每一步先看当前状态，再决定动作；状态没切换就重试，最多 40 轮。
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
        var injected = false
        var uploaded = false
        var uploadedAt = 0L
        var dumpedPaused = false
        var stuckIdle = 0
        val deadline = System.currentTimeMillis() + 6 * 60_000

        while (running && System.currentTimeMillis() < deadline) {
            val cur = AutoAccessibilityService.instance ?: svc
            if (cur.windows.isEmpty()) {
                Runner.ensureAccessibility(ctx)
                sleep(1500)
                continue
            }
            val step = detect(cur)
            when (step) {
                Step.POPUP -> dismissPopup(cur)

                Step.CONFIRM -> {
                    log("点确认弹窗的「删除」")
                    findTextAnywhere(cur, "删除")?.let { activate(ctx, cur, it) }
                    sleep(1500)
                }

                Step.CONFIRM_OK -> {
                    log("检测到替换确认弹窗（流程最后一步），点「确认」")
                    tapConfirmReplace(ctx, cur)
                    sleep(2000)
                    log("流程结束：已确认替换上传")
                    autoSubmit(ctx, cur)
                    return true
                }

                Step.RESULT -> {
                    if (uploaded) {
                        // 上传后还会弹「确认替换」，等它出现并点掉再算完成；
                        // 没弹（首次录制就是这种情况）则直接进入提交
                        val waited = System.currentTimeMillis() - uploadedAt
                        if (uploadedAt > 0 && waited < 12_000) {
                            sleep(1000)
                        } else {
                            log("上传完成")
                            autoSubmit(ctx, cur)
                            return true
                        }
                    } else {
                        log("页面已有录音，点「重新录制」")
                        findTextAnywhere(cur, "重新录制")?.let { activate(ctx, cur, it) }
                        sleep(1800)
                    }
                }

                Step.PAGE -> {
                    val mic = findByClassAndText("android.widget.Image", "record")
                    if (mic == null) {
                        log("找不到麦克风控件")
                        dumpTree(cur)
                        sleep(1500)
                    } else {
                        log("点麦克风控件")
                        activate(ctx, cur, mic)
                        sleep(1800)
                    }
                }

                Step.PANEL_IDLE -> {
                    // 只点一次，绝不因为状态没刷新就重复点（会开始→暂停来回切）
                    log("点红圈开始录音")
                    val btn = findClickableImageView()
                    if (btn == null) {
                        log("找不到红圈按钮")
                        sleep(1500)
                    } else {
                        activate(ctx, cur, btn)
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
                            sleep(500)
                            MicInjector.playPcm(pcm)
                        }
                        injected = true
                        log("注入音频，录制 ${audioMs + tailMs}ms 后暂停")
                        sleep(audioMs + tailMs)
                        log("暂停录音")
                        findClickableImageView()?.let { activate(ctx, cur, it) }
                        sleep(3000)
                    } else {
                        // 已经在录但没有注入标记（异常），直接等状态变化
                        sleep(1000)
                    }
                }

                Step.PAUSED -> {
                    val up = findTextAnywhere(cur, UPLOAD)
                    if (up != null) {
                        log("点「上传」")
                        activate(ctx, cur, up)
                        uploaded = true
                        uploadedAt = System.currentTimeMillis()
                        sleep(3000)
                    } else if (!dumpedPaused) {
                        dumpedPaused = true
                        log("暂停面板找不到「上传」，dump 控件：")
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

    private fun readParagraph(svc: AutoAccessibilityService): String? {
        val root = svc.rootInActiveWindow ?: return null
        val texts = ArrayList<String>()
        collectTexts(root, texts)
        val long = texts.filter { it.length > 60 && it.any { c -> c in 'a'..'z' || c in 'A'..'Z' } }
        val english = long.filter { it.none { c -> c in CJK } }
        val picked = english.maxByOrNull { it.length }?.trim()
        log("读页面文本 ${texts.size} 条，长度>60 且含英文 ${long.size} 条，无中文 ${english.size} 条")
        if (picked == null && long.isNotEmpty()) log("英文候选都含中文（CJK 表命中），未选中任何段落")
        picked?.let { log("选中其中最长的一条：${it.length} 字符") }
        return picked
    }

    private fun collectTexts(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        if (node == null) return
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        for (i in 0 until node.childCount) collectTexts(node.getChild(i), out)
    }

    /** 录音面板的红圈：唯一可点击的 ImageView（无 text/desc，但 clickable=true）。 */
    private fun findClickableImageView(): AccessibilityNodeInfo? {
        val svc = AutoAccessibilityService.instance ?: return null
        for (w in svc.windows) {
            if (pkgOf(w) != CHAOXING_PACKAGE) continue
            findClickableImageViewIn(w.root)?.let { return it }
        }
        return null
    }

    private fun findClickableImageViewIn(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.className?.toString() == "android.widget.ImageView" &&
            node.isClickable && node.isVisibleToUser
        ) return node
        for (i in 0 until node.childCount) {
            findClickableImageViewIn(node.getChild(i))?.let { return it }
        }
        return null
    }

    private fun pkgOf(w: android.view.accessibility.AccessibilityWindowInfo): String? =
        runCatching { w.root?.packageName?.toString() }.getOrNull()

    /** 多属性定位：类名 + 文本（WebView 的麦克风图标是 Image + text='record'）。 */
    private fun findByClassAndText(cls: String, text: String): AccessibilityNodeInfo? {
        val svc = AutoAccessibilityService.instance ?: return null
        for (w in svc.windows) {
            if (pkgOf(w) != CHAOXING_PACKAGE) continue
            matchIn(w.root, cls, text)?.let { return it }
        }
        return null
    }

    private fun matchIn(node: AccessibilityNodeInfo?, cls: String, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.className?.toString() == cls && node.text?.toString() == text && node.isVisibleToUser) {
            return node
        }
        for (i in 0 until node.childCount) {
            matchIn(node.getChild(i), cls, text)?.let { return it }
        }
        return null
    }

    /** 按 contentDescription 找控件（例如麦克风的 record）。 */
    private fun findByDesc(desc: String): AccessibilityNodeInfo? {
        val svc = AutoAccessibilityService.instance ?: return null
        for (w in svc.windows) {
            findDescIn(w.root, desc)?.let { return it }
        }
        return null
    }

    private fun findDescIn(node: AccessibilityNodeInfo?, desc: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.contentDescription?.toString() == desc && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            findDescIn(node.getChild(i), desc)?.let { return it }
        }
        return null
    }

    /** 调试：打印当前窗口所有可点击控件的属性。 */
    private fun dumpTree(svc: AutoAccessibilityService) {
        val root = svc.rootInActiveWindow ?: return
        walkDump(root, 0)
    }

    private fun walkDump(node: AccessibilityNodeInfo?, depth: Int) {
        if (node == null || depth > 40) return
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        if (text.isNotEmpty() || desc.isNotEmpty() || node.isClickable) {
            val r = Rect()
            node.getBoundsInScreen(r)
            log("node ${"  ".repeat(depth)}cls=${node.className} text='$text' desc='$desc' click=${node.isClickable} bounds=[${r.left},${r.top}][${r.right},${r.bottom}]")
        }
        for (i in 0 until node.childCount) walkDump(node.getChild(i), depth + 1)
    }

    private fun findText(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val t = node.text?.toString()?.trim().orEmpty()
        if (t == text || (text.length > 2 && t.contains(text) && t.length <= text.length + 6)) {
            if (node.isVisibleToUser) return node
        }
        for (i in 0 until node.childCount) {
            findText(node.getChild(i), text)?.let { return it }
        }
        return null
    }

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
        tapPageSubmit(ctx, svc, submit)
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
            if (tapDialogButton(ctx, svc, confirm)) {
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

    /** 「提交」弹窗是否存在（替换弹窗的合并按钮「确认取消」不算）。 */
    private fun hasCancelDialog(svc: AutoAccessibilityService): Boolean =
        findTextAllWindows(svc, "取消") != null ||
            findTextAllWindows(svc, "确认取消") != null

    /** 页面底部的「提交」按钮（弹窗按钮在中部，排除掉）。 */
    private fun waitForSubmitButton(svc: AutoAccessibilityService, timeoutMs: Long): AccessibilityNodeInfo? {
        var waited = 0L
        while (running && waited < timeoutMs) {
            findPageSubmit(svc)?.let { return it }
            sleep(500)
            waited += 500
        }
        return null
    }

    private fun findPageSubmit(svc: AutoAccessibilityService): AccessibilityNodeInfo? {
        val screenH = svc.resources.displayMetrics.heightPixels
        var best: AccessibilityNodeInfo? = null
        var bestY = -1
        for (w in svc.windows) {
            if (pkgOf(w) != CHAOXING_PACKAGE) continue
            val nodes = ArrayList<AccessibilityNodeInfo>()
            findSubmitNodes(w.root, nodes)
            for (node in nodes) {
                val r = Rect()
                node.getBoundsInScreen(r)
                // 页面按钮在屏幕下部；弹窗按钮在中部
                if (r.centerY() > screenH / 2 && r.centerY() > bestY) {
                    best = node
                    bestY = r.centerY()
                }
            }
        }
        return best
    }

    /**
     * 点页面上的「提交」：WebView 里 ACTION_CLICK 常返回 true 却不生效，
     * 所以坐标点击优先（AutoTask 式手势），并验证弹窗是否真的弹出来。
     */
    private fun tapPageSubmit(ctx: Context, svc: AutoAccessibilityService, node: AccessibilityNodeInfo) {
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) {
            log("「提交」控件 bounds 无效")
            return
        }
        val cx = r.centerX()
        val cy = r.centerY()
        if (tap(svc, cx.toFloat(), cy.toFloat())) {
            log("手势点「提交」@($cx,$cy)")
            return
        }
        if (shellTap(ctx, cx, cy)) {
            log("shell点「提交」@($cx,$cy)")
            return
        }
        log("点击「提交」失败，退回无障碍动作")
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth <= 2) {
            if (n.isClickable) {
                val ok = runCatching { n.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                    .getOrDefault(false)
                log("ACTION_CLICK 第${depth}层 返回=$ok")
                if (ok) return
            }
            n = n.parent
            depth++
        }
    }


    /**
     * 点弹窗按钮：WebView 对话框里节点的 ACTION_CLICK 常返回 true 但无效，
     * 所以只用坐标点击（手势 → shell），每点一次都验证弹窗是否真的消失；
     * 中心不行就在按钮内部微调重试。
     */
    private fun tapDialogButton(
        ctx: Context,
        svc: AutoAccessibilityService,
        node: AccessibilityNodeInfo
    ): Boolean {
        // 1) 直接对这个节点（及其可点击祖先，最多 2 层）发 ACTION_CLICK：
        //    WebView 的对话框用坐标 input 点不动，只能靠无障碍动作分发。
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth <= 2) {
            if (n.isClickable) {
                val ok = runCatching {
                    n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }.getOrDefault(false)
                log("ACTION_CLICK 第${depth}层 返回=$ok")
                sleep(1200)
                if (findTextAllWindows(svc, "取消") == null) return true
            }
            n = n.parent
            depth++
        }
        // 2) 退回坐标点击（手势 → shell）
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return false
        val cx = r.centerX()
        val cy = r.centerY()
        for ((x, y) in listOf(cx to cy, cx to (cy - 30), cx to (cy + 30))) {
            val g = tap(svc, x.toFloat(), y.toFloat())
            sleep(1000)
            if (findTextAllWindows(svc, "取消") == null) {
                log("手势点@($x,$y) 成功")
                return true
            }
            val sh = shellTap(ctx, x, y)
            sleep(1000)
            if (findTextAllWindows(svc, "取消") == null) {
                log("shell点@($x,$y) 成功")
                return true
            }
            log("点@($x,$y) 无效 手势=$g shell=$sh")
        }
        return false
    }

    /**
     * 在「确认提交？」弹窗里找「提交」按钮。
     *
     * 弹窗按钮是两个独立 TextView（取消 [162,1204][576,1342]、提交 [576,1204][996,1342]），
     * 而页面底部也有一个「提交」，必须按位置区分：弹窗按钮在屏幕中部，底部按钮在最下面。
     */
    private fun findSubmitInDialog(svc: AutoAccessibilityService): AccessibilityNodeInfo? {
        val screenH = svc.resources.displayMetrics.heightPixels
        var best: AccessibilityNodeInfo? = null
        var bestY = -1
        for (w in svc.windows) {
            val nodes = ArrayList<AccessibilityNodeInfo>()
            findSubmitNodes(w.root, nodes)
            for (node in nodes) {
                val r = Rect()
                node.getBoundsInScreen(r)
                // 弹窗按钮在屏幕中部，排除底部的「提交」
                if (r.centerY() in 1..(screenH * 3 / 4) && r.centerY() > bestY) {
                    best = node
                    bestY = r.centerY()
                }
            }
        }
        return best
    }

    private fun findSubmitNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        if (node.text?.toString()?.trim() == "提交" && node.isVisibleToUser) {
            out.add(node)
        }
        for (i in 0 until node.childCount) {
            findSubmitNodes(node.getChild(i), out)
        }
    }

    /** 「确认取消」是合并的一个 TextView，确认在右半边，按 3/4 处点。 */
    private fun tapConfirmReplace(ctx: Context, svc: AutoAccessibilityService): Boolean {
        val node = findTextAllWindows(svc, "确认取消") ?: run {
            log("找不到「确认取消」按钮控件")
            return false
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0) return false
        // 右半边是「确认」
        val x = r.left + r.width() * 3 / 4
        val y = r.centerY()
        var ok = tap(svc, x.toFloat(), y.toFloat())
        if (!ok) ok = shellTap(ctx, x, y)
        log("点「确认」@($x,$y) ok=$ok")
        return ok
    }

    /** 跨所有窗口按「包含」找文本（消息很长，精确匹配不到）。 */
    private fun findTextContainsAllWindows(svc: AutoAccessibilityService, text: String): AccessibilityNodeInfo? {
        for (w in svc.windows) {
            findContains(w.root, text)?.let { return it }
        }
        return null
    }

    private fun findContains(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val t = node.text?.toString().orEmpty()
        if (t.contains(text) && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            findContains(node.getChild(i), text)?.let { return it }
        }
        return null
    }

    /** 跨所有窗口找文本（确认弹窗可能是独立窗口，包名不一定是学习通）。 */
    private fun findTextAllWindows(svc: AutoAccessibilityService, text: String): AccessibilityNodeInfo? {
        for (w in svc.windows) {
            findText(w.root, text)?.let { return it }
        }
        return null
    }

    /** 在所有学习通窗口里找文本（录音面板底部按钮可能在独立子窗口）。 */
    private fun findTextAnywhere(svc: AutoAccessibilityService, text: String): AccessibilityNodeInfo? {
        for (w in svc.windows) {
            if (pkgOf(w) != CHAOXING_PACKAGE) continue
            findText(w.root, text)?.let { return it }
        }
        return null
    }

    private fun isChaoxing(svc: AutoAccessibilityService): Boolean =
        svc.windows.any { win ->
            runCatching { win.root?.packageName?.toString() }.getOrNull() == CHAOXING_PACKAGE
        }

    // ---------------------------------------------------------------- gesture

    /** 录音面板：提示文字下方的按钮其实是文字上方约 180px 的红圈，按坐标点。 */
    private fun tapRecorderButton(svc: AutoAccessibilityService, label: AccessibilityNodeInfo) {
        val r = Rect()
        label.getBoundsInScreen(r)
        val x = r.centerX().toFloat()
        val y = (r.centerY() - 180).toFloat()
        val ok = tap(svc, x, y)
        if (!ok) {
            // 悬浮窗可能挡住了手势，退回无障碍点击
            clickNode(svc, label)
        }
        log("点录音按钮 @($x,$y) 手势=$ok")
    }

    /** 执行点击：先 ACTION_CLICK（WebView 里命中率最高），再手势，最后 shell。 */
    private fun activate(ctx: Context, svc: AutoAccessibilityService, node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth < 6) {
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                log("无障碍点击")
                return true
            }
            n = n.parent
            depth++
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return false
        val x = r.centerX().toFloat()
        val y = r.centerY().toFloat()
        if (tap(svc, x, y)) {
            log("手势点击 @(${x.toInt()},${y.toInt()})")
            return true
        }
        if (shellTap(ctx, r.centerX(), r.centerY())) {
            log("shell 点击 @(${r.centerX()},${r.centerY()})")
            return true
        }
        return false
    }


    /** 用 Shizuku shell 执行 input tap。 */
    private fun shellTap(ctx: Context, x: Int, y: Int): Boolean = runCatching {
        val exec = com.indidevs.android.shellom.integrations.shizuku.ShizukuExecutor(autoRequestPermission = false)
        kotlinx.coroutines.runBlocking { exec.execute("input tap $x $y") }.isSuccess
    }.getOrElse { false }

    /** 手势点控件中心（坐标来自控件 bounds，不写死）。 */
    private fun tapAtNode(svc: AutoAccessibilityService, node: AccessibilityNodeInfo): Boolean {
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return false
        return tap(svc, r.centerX().toFloat(), r.centerY().toFloat())
    }

    /** 优先用无障碍点击（悬浮窗挡着也能点），失败再发手势。 */
    private fun clickNode(svc: AutoAccessibilityService, node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth < 6) {
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            n = n.parent
            depth++
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return false
        return tap(svc, r.centerX().toFloat(), r.centerY().toFloat())
    }

    /**
     * 点击：照搬 AutoTask 的 GestureGenerator.makeClickGesture。
     *
     * 两个关键点（之前 60ms 的写法在学习通 WebView 对话框上完全不生效）：
     *  1. 手势时长用 ViewConfiguration.getTapTimeout()（约 100ms），太短会被当成无效输入丢弃；
     *  2. 必须等 onCompleted / onCancelled 回调，不能传 null 回调后立刻返回「成功」。
     */
    private fun tap(svc: AutoAccessibilityService, x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val duration = android.view.ViewConfiguration.getTapTimeout().toLong()
        val stroke = GestureDescription.StrokeDescription(path, 0, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val latch = java.util.concurrent.CountDownLatch(1)
        val ok = java.util.concurrent.atomic.AtomicBoolean(false)
        val dispatched = svc.dispatchGesture(
            gesture,
            object : android.accessibilityservice.AccessibilityService.GestureResultCallback() {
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
        latch.await(duration + 1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        return ok.get()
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

    /** 多行日志块：逐行带前缀输出，单行过长自动切段，避免 logcat 截断。 */
    private fun logBlock(title: String, body: String) {
        log("──── $title ────")
        for (line in body.lines()) {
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
