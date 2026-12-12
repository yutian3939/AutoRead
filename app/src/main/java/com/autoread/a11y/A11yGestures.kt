package com.autoread.a11y
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.content.Context
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import com.autoread.service.AutoAccessibilityService
import com.autoread.core.LogBus
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
/**
 * 手势层：点击 / 长按 / 滑动 / 拖拽 / 微拖刷新。
 *
 * 都是**阻塞** API（三个 Runner 跑在普通线程上，没有协程调度器可用），
 * 并且**全局串行** —— 系统同一时刻只接受一个手势，第二次 `dispatchGesture`
 * 会直接返回 false。以前每个 Runner 各写一份「发出去就不管」的实现，因为
 * 立刻返回 true，调用方以为点成功了，实际被丢掉，表现为「点了没反应」。
 *
 * 参考 AutoTask 的 `GestureGenerator` 与 `A11yInteractionController`：
 *  - 点击时长用 `ViewConfiguration.getTapTimeout()`（约 100ms）。太短（如 60ms）
 *    会被当成无效输入丢弃，学习通 WebView 里的按钮完全没反应。
 *  - 长按时长用 `getLongPressTimeout()` 作为下限。
 *  - 滑动按步数切分时长（每步 5ms），而不是给一个固定 500ms —— 步数太少 WebView
 *    识别不出 scroll，无障碍树也就不会刷新。
 *  - **必须等 onCompleted / onCancelled 回调**再返回结果。
 */
object A11yGestures {
    private const val TAG = "AutoRead.Gesture"

    /** 每步注入的间隔，对齐 UiAutomator 的 MOTION_EVENT_INJECTION_DELAY_MILLIS。 */
    private const val STEP_MS = 5L

    /** 手势完成的额外等待余量。 */
    private const val COMPLETION_SLACK_MS = 1500L

    /** 手势被占用时的重试次数与间隔。 */
    private const val DISPATCH_RETRY = 3
    private const val DISPATCH_RETRY_MS = 120L

    private val lock = ReentrantLock()

    @Volatile
    var lastError: String? = null
        private set

    // ------------------------------------------------------------ 基础分发

    /**
     * 分发一个手势并等待完成。
     *
     * @return true 仅当系统回调 onCompleted。被取消、超时、被占用重试后仍失败 → false。
     */
    fun dispatch(svc: AutoAccessibilityService, gesture: GestureDescription, timeoutMs: Long): Boolean {
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)

        lock.withLock {
            var attempt = 0
            while (attempt < DISPATCH_RETRY) {
                attempt++
                val callback = object : android.accessibilityservice.AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        ok.set(true)
                        latch.countDown()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        ok.set(false)
                        latch.countDown()
                    }
                }
                val accepted = runCatching { svc.dispatchGesture(gesture, callback, null) }
                    .getOrElse {
                        lastError = "dispatchGesture 抛异常：${it.message}"
                        Log.w(TAG, "dispatchGesture threw", it)
                        false
                    }
                if (!accepted) {
                    // 上一个手势还没结束：等一下再发，不要把它当成功
                    lastError = "dispatchGesture 被拒绝（上一个手势未完成）"
                    try {
                        Thread.sleep(DISPATCH_RETRY_MS)
                    } catch (_: InterruptedException) {
                        lastError = "分发重试被停止打断"
                        return false
                    }
                    continue
                }
                // 流程被 stop() 打断时这里会抛 InterruptedException：
                // 按「手势被取消」处理并正常返回，不要让它把整条流程线程打穿。
                // 不重新置位中断标记，否则后续等待会立刻返回、退化成忙等。
                val finished = try {
                    latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    lastError = "等待手势完成时被停止打断"
                    return false
                }
                if (!finished) {
                    lastError = "手势回调超时（${timeoutMs}ms）"
                    log(lastError!!)
                }
                return ok.get()
            }
            return false
        }
    }

    // ------------------------------------------------------------ 构造

    private fun pathOf(from: PointF, vararg rest: PointF): Path = Path().apply {
        moveTo(from.x, from.y)
        for (p in rest) lineTo(p.x, p.y)
    }

    private fun tapGesture(x: Int, y: Int, durationMs: Long): GestureDescription {
        val path = pathOf(PointF(x.toFloat(), y.toFloat()))
        val stroke = StrokeDescription(path, 0, durationMs.coerceAtLeast(1L))
        return GestureDescription.Builder().addStroke(stroke).build()
    }

    /**
     * 滑动/拖拽手势。
     *
     * @param steps 注入步数（每步 [STEP_MS]）。步数越多越慢、越不容易被 WebView
     *              当成 fling 甩过头。滚动容器一般 20~55，翻页 8~15。
     * @param drag  true 时先按住（长按时长）再拖再抬起，用于拖动悬浮物/滑块。
     */
    private fun swipeGesture(
        fromX: Int, fromY: Int, toX: Int, toY: Int,
        steps: Int, drag: Boolean
    ): GestureDescription {
        val stepCount = steps.coerceAtLeast(2)
        val moveMs = stepCount * STEP_MS
        if (!drag || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            val path = pathOf(PointF(fromX.toFloat(), fromY.toFloat()), PointF(toX.toFloat(), toY.toFloat()))
            return GestureDescription.Builder()
                .addStroke(StrokeDescription(path, 0, moveMs))
                .build()
        }
        // 按住 → 移动 → 松手：分三段续接，模拟真实拖拽
        val holdMs = ViewConfiguration.getLongPressTimeout().toLong()
        val first = StrokeDescription(pathOf(PointF(fromX.toFloat(), fromY.toFloat())), 0, holdMs, true)
        val second = first.continueStroke(
            pathOf(PointF(fromX.toFloat(), fromY.toFloat()), PointF(toX.toFloat(), toY.toFloat())),
            0, moveMs, true
        )
        val third = second.continueStroke(
            pathOf(PointF(toX.toFloat(), toY.toFloat())),
            0, ViewConfiguration.getTapTimeout().toLong(), false
        )
        return GestureDescription.Builder()
            .addStroke(first)
            .addStroke(second)
            .addStroke(third)
            .build()
    }

    // ------------------------------------------------------------ 点击

    /**
     * 点坐标。时长按系统 tapTimeout，这比自定的 60ms 稳。
     *
     * @return 手势是否真的完成（不代表界面一定响应，需要调用方按业务验证）。
     */
    fun tap(svc: AutoAccessibilityService, x: Int, y: Int, durationMs: Long? = null): Boolean {
        val ms = durationMs ?: ViewConfiguration.getTapTimeout().toLong()
        return dispatch(svc, tapGesture(x, y, ms), ms + COMPLETION_SLACK_MS)
    }

    /**
     * 点坐标范围的中点（取**可见**部分的中点，避免点在裁切区域外）。
     */
    fun tapRect(svc: AutoAccessibilityService, rect: Rect, durationMs: Long? = null): Boolean {
        if (rect.width() <= 0 || rect.height() <= 0) return false
        return tap(svc, rect.centerX(), rect.centerY(), durationMs)
    }

    /** 点节点的可见中心。 */
    fun tapNode(svc: AutoAccessibilityService, node: AccessibilityNodeInfo): Boolean {
        val p = A11yNodes.visibleCenter(node, svc) ?: run {
            lastError = "节点没有可见区域"
            return false
        }
        return tap(svc, p.x, p.y)
    }

    // ------------------------------------------------------------ 长按

    /**
     * 长按坐标。
     *
     * @param durationMs 按住时长。「长按说话」按音频长度算（3~6 秒），
     *                   普通长按用 `ViewConfiguration.getLongPressTimeout()` 起步。
     */
    fun longPress(svc: AutoAccessibilityService, x: Int, y: Int, durationMs: Long): Boolean {
        val ms = durationMs.coerceAtLeast(ViewConfiguration.getLongPressTimeout().toLong())
        return dispatch(svc, tapGesture(x, y, ms), ms + COMPLETION_SLACK_MS)
    }

    fun longPressNode(svc: AutoAccessibilityService, node: AccessibilityNodeInfo, durationMs: Long): Boolean {
        val p = A11yNodes.visibleCenter(node, svc) ?: return false
        return longPress(svc, p.x, p.y, durationMs)
    }

    /**
     * 长按并用 [verify] 确认真的生效，最多 [attempts] 次。
     *
     * 长按常用于「长按说话」「长按删除」这类**有业务后果**的动作：手势派发成功
     * 只代表手指按下去了，不代表页面接受了。所以除了 [longPress] 的返回值，
     * 还需要一次业务层面的确认。
     *
     * @param settleMs 松手后等界面反应的时间。
     */
    fun longPressAndVerify(
        svc: AutoAccessibilityService,
        x: Int, y: Int,
        durationMs: Long,
        attempts: Int = 2,
        settleMs: Long = 800,
        verify: (() -> Boolean)? = null
    ): Boolean {
        repeat(attempts.coerceAtLeast(1)) { i ->
            if (longPress(svc, x, y, durationMs)) {
                pause(settleMs)
                if (verify == null || verify()) return true
                lastError = "长按已派发，但第 ${i + 1} 次未通过验证"
            }
        }
        return false
    }

    // ------------------------------------------------------------ 滑动

    fun swipe(
        svc: AutoAccessibilityService,
        fromX: Int, fromY: Int, toX: Int, toY: Int,
        steps: Int = 12,
        drag: Boolean = false
    ): Boolean {
        val gesture = swipeGesture(fromX, fromY, toX, toY, steps, drag)
        return dispatch(svc, gesture, gesture.durationForTimeout())
    }

    /**
     * 全屏向左滑（下一页）。避开上下边缘，避免触发系统手势。
     */
    fun swipeLeftPage(svc: AutoAccessibilityService, steps: Int = 12): Boolean {
        val w = A11yNodes.screenWidth(svc)
        val h = A11yNodes.screenHeight(svc)
        return swipe(
            svc,
            (w * 0.83f).toInt(), (h * 0.45f).toInt(),
            (w * 0.28f).toInt(), (h * 0.45f).toInt(),
            steps
        )
    }

    fun swipeRightPage(svc: AutoAccessibilityService, steps: Int = 12): Boolean {
        val w = A11yNodes.screenWidth(svc)
        val h = A11yNodes.screenHeight(svc)
        return swipe(
            svc,
            (w * 0.28f).toInt(), (h * 0.45f).toInt(),
            (w * 0.83f).toInt(), (h * 0.45f).toInt(),
            steps
        )
    }

    /**
     * 在 [rect] 内部按比例滑动：起止点都是相对 [rect] 的比例（0~1）。
     *
     * 比传绝对坐标好在不受容器位置变化影响 —— 例如「在这张卡片内部翻页」
     * 「在这个滚动容器内部滑一下」，容器挪了位置也不用重新算坐标。
     */
    fun swipeIn(
        svc: AutoAccessibilityService,
        rect: Rect,
        fromX: Float, fromY: Float,
        toX: Float, toY: Float,
        steps: Int = 12,
        drag: Boolean = false
    ): Boolean {
        if (rect.width() <= 0 || rect.height() <= 0) {
            lastError = "swipeIn 的 rect 为空：$rect"
            return false
        }
        return swipe(
            svc,
            rect.left + (rect.width() * fromX).toInt(),
            rect.top + (rect.height() * fromY).toInt(),
            rect.left + (rect.width() * toX).toInt(),
            rect.top + (rect.height() * toY).toInt(),
            steps,
            drag
        )
    }

    /**
     * 向下滚动内容：手指上滑，看到后面的内容。
     *
     * @param region 滚动落点区域，null = 屏幕中部横贯区域（避开标题栏与底部操作条）。
     * @param steps  注入步数。太少 WebView 认不出 scroll、无障碍树也就不会刷新；
     *               滚动容器一般 20~40，长列表想一次翻多屏再加。
     */
    fun scrollForward(
        svc: AutoAccessibilityService,
        region: Rect? = null,
        steps: Int = 24
    ): Boolean {
        val r = region ?: centerBand(svc)
        return swipeIn(svc, r, 0.5f, 0.75f, 0.5f, 0.25f, steps)
    }

    /** 向上滚动内容：手指下滑，回看前面的内容。 */
    fun scrollBackward(
        svc: AutoAccessibilityService,
        region: Rect? = null,
        steps: Int = 24
    ): Boolean {
        val r = region ?: centerBand(svc)
        return swipeIn(svc, r, 0.5f, 0.25f, 0.5f, 0.75f, steps)
    }

    /**
     * 屏幕中部横贯的滚动区域。
     *
     * 上下各留 25%：学习通顶部是标题栏与进度条、底部是操作按钮，滑到那里会
     * 误触按钮或触发下拉刷新。
     */
    private fun centerBand(svc: AutoAccessibilityService): Rect {
        val w = A11yNodes.screenWidth(svc)
        val h = A11yNodes.screenHeight(svc)
        return Rect(
            (w * 0.15f).toInt(), (h * 0.25f).toInt(),
            (w * 0.85f).toInt(), (h * 0.75f).toInt()
        )
    }

    // ------------------------------------------------------------ 微拖刷新

    /**
     * 原地「抖一下」：上下往返拖拽，净位移为 0。
     *
     * 学习通是 WebView 横向轮播，JS 自动翻页后画面已经换了，但无障碍树还停在上一页
     * 的坐标上。实测**轻点不会触发重算，只有 scroll 才会**。所以读取页面前先抖一下。
     *
     * 落点必须避开本应用自己的悬浮窗：拖拽落在悬浮窗上时 WebView 收不到 scroll 事件，
     * 树不会刷新，表现为「读到上一个词 / 检测不到翻页」。
     */
    fun nudgeRefresh(svc: AutoAccessibilityService, dy: Int = 40, durationMs: Long = 160): Boolean {
        val (x, y) = freePoint(svc)
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x, y - dy)
            lineTo(x, y)
        }
        val stroke = StrokeDescription(path, 0, durationMs)
        return dispatch(svc, GestureDescription.Builder().addStroke(stroke).build(), durationMs + COMPLETION_SLACK_MS)
    }

    /**
     * 选一个没有被本应用悬浮窗盖住的手势落点。
     *
     * 候选点按「先下方、后上方；先中间、后两侧」排序 —— 页面主体内容在中部，
     * 底部是操作条，顶部可能是标题栏，这几处都不适合抖动。
     */
    fun freePoint(svc: AutoAccessibilityService): Pair<Float, Float> {
        val w = A11yNodes.screenWidth(svc)
        val h = A11yNodes.screenHeight(svc)
        val ownWindows = ownWindowBounds(svc)
        for (fy in floatArrayOf(0.72f, 0.80f, 0.30f, 0.20f)) {
            for (fx in floatArrayOf(0.5f, 0.25f, 0.75f)) {
                val x = w * fx
                val y = h * fy
                if (ownWindows.none { it.contains(x.toInt(), y.toInt()) }) return x to y
            }
        }
        return w * 0.5f to h * 0.72f
    }

    /** 本应用自己的窗口（悬浮窗）的屏幕范围。 */
    private fun ownWindowBounds(svc: AutoAccessibilityService): List<Rect> =
        runCatching { svc.windows }.getOrElse { emptyList() }
            .mapNotNull { win ->
                if (A11yNodes.pkgOf(win) == svc.packageName) {
                    Rect().also { win.getBoundsInScreen(it) }
                } else null
            }

    /**
     * 这个坐标是不是被本应用自己的悬浮窗盖着。
     *
     * 盖着的后果是点击**静默失效**：手势和 `shell input` 都按屏幕坐标投递，最上层窗口
     * 先收到，落点在自己面板上就由面板吃掉 —— 目标按钮永远点不到，而且没有任何报错。
     * 实测「确认提交」的按钮正好被展开的面板盖住：自动化点不中，用户手点也会误触
     * 面板上的「停止」。
     *
     * 调用方发现 true 时应当先把悬浮窗挪开（见 `OverlayService.moveAwayFrom`）。
     */
    fun ownWindowCovers(svc: AutoAccessibilityService, x: Int, y: Int): Boolean =
        ownWindowBounds(svc).any { it.contains(x, y) }

    // ------------------------------------------------------------ shell 兜底

    /**
     * 用 Shizuku shell 执行 `input tap`（等价于 adb）。
     *
     * 手势被系统拒（例如无障碍服务被断开）时作为最后一级兜底。需要 Shizuku 已授权；
     * 未授权时内部静默失败返回 false。
     */
    fun shellTap(context: Context, x: Int, y: Int): Boolean = runCatching {
        val exec = com.indidevs.android.shellom.integrations.shizuku.ShizukuExecutor(
            autoRequestPermission = false
        )
        kotlinx.coroutines.runBlocking { exec.execute("input tap $x $y") }.isSuccess
    }.getOrElse {
        Log.w(TAG, "shellTap failed", it)
        false
    }

    /**
     * 用 Shizuku shell 执行 `input swipe`（等价于 adb）。
     *
     * 无障碍手势被系统拒绝时的兜底通道。注意 `input` 是**异步**执行的：
     * 返回 true 只代表命令下发成功，不代表手势已经做完，调用方要自己等界面反应。
     *
     * @param durationMs `input swipe` 的总时长。300ms 左右接近人手快速滑动；
     *                   给太长（如 2000ms）会变成「慢慢拖」，多数列表不产生惯性。
     */
    fun shellSwipe(
        context: Context,
        fromX: Int, fromY: Int, toX: Int, toY: Int,
        durationMs: Long = 300
    ): Boolean = runCatching {
        val exec = com.indidevs.android.shellom.integrations.shizuku.ShizukuExecutor(
            autoRequestPermission = false
        )
        val ms = durationMs.coerceAtLeast(1L)
        kotlinx.coroutines.runBlocking {
            exec.execute("input swipe $fromX $fromY $toX $toY $ms")
        }.isSuccess
    }.getOrElse {
        Log.w(TAG, "shellSwipe failed", it)
        false
    }

    // ------------------------------------------------------------ 组合动作

    /**
     * 三级点击：无障碍 ACTION_CLICK → 手势 → shell input tap。
     *
     * 顺序与 ParagraphRunner 一致，因为那是被实测验证过能在学习通 WebView 上生效的
     * 组合。注意 ACTION_CLICK 返回 true **不代表界面响应**（WebView 里的自定义节点
     * 常返回 true 却没动静），所以它只能是第一级尝试、不能当作成功结论。
     *
     * @param verify 可选验证：点击后调用，返回 true 表示这次点击真的生效，
     *               立即返回成功；否则继续降级重试。
     */
    fun click(
        context: Context?,
        svc: AutoAccessibilityService,
        node: AccessibilityNodeInfo,
        levels: Int = 4,
        settleMs: Long = 0,
        verify: (() -> Boolean)? = null
    ): Boolean {
        // 1) 无障碍动作（对节点及其可点击祖先）
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth <= levels) {
            val cur: AccessibilityNodeInfo = n
            if (runCatching { cur.isClickable }.getOrDefault(false)) {
                val ok = runCatching {
                    cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }.getOrDefault(false)
                if (ok) {
                    pause(settleMs)
                    if (verify == null || verify()) return true
                }
            }
            n = runCatching { cur.parent }.getOrNull()
            depth++
        }

        // 2) 手势点可见中心
        val center = A11yNodes.visibleCenter(node, svc)
        if (center != null) {
            if (tap(svc, center.x, center.y)) {
                pause(settleMs)
                if (verify == null || verify()) return true
            }
        }

        // 3) shell 兜底
        val rect = A11yNodes.visibleBounds(node, svc)
        if (context != null && rect.width() > 0 && rect.height() > 0) {
            if (shellTap(context, rect.centerX(), rect.centerY())) {
                pause(settleMs)
                if (verify == null || verify()) return true
            }
        }
        return false
    }

    /**
     * 点「行内链接」：目标文字只是长文本里的一段（如
     * `🎉 你已完成全部练习，点击查看总结评价`），整块 TextView 的 bounds 覆盖了
     * 左边那句标语，直接用中心点会落在标语上。
     *
     * 这里按「目标片段在整段文本里的字符位置」估算它的水平区间，并在区间内
     * 取多个点依次尝试，每点一次都用 [verify] 确认是否真的生效。
     *
     * @param fullText 节点上的完整文本
     * @param link 其中的目标片段
     */
    fun tapInlineLink(
        svc: AutoAccessibilityService,
        node: AccessibilityNodeInfo,
        fullText: String,
        link: String,
        attemptsPerPoint: Int = 1,
        verify: (() -> Boolean)? = null
    ): Boolean {
        val rect = A11yNodes.visibleBounds(node, svc)
        if (rect.width() <= 0 || rect.height() <= 0) return false

        val idx = fullText.indexOf(link)
        if (idx < 0) return tapRect(svc, rect)

        // 按字符占比估算链接的水平区间（对等宽英文不准，但中文基本可用）
        val len = fullText.length.coerceAtLeast(1)
        val startRatio = idx.toFloat() / len
        val endRatio = (idx + link.length).toFloat() / len
        val linkLeft = rect.left + (rect.width() * startRatio).toInt()
        val linkRight = rect.left + (rect.width() * endRatio).toInt()
        val cx = ((linkLeft + linkRight) / 2).coerceIn(rect.left + 1, rect.right - 1)
        val cy = rect.centerY()

        // 区间内多点尝试：中心 → 两端
        val candidates = listOf(
            cx,
            (linkLeft + (linkRight - linkLeft) / 4).coerceIn(rect.left + 1, rect.right - 1),
            (linkLeft + (linkRight - linkLeft) * 3 / 4).coerceIn(rect.left + 1, rect.right - 1),
            linkRight - 2
        ).distinct()

        for (x in candidates) {
            repeat(attemptsPerPoint) {
                if (tap(svc, x, cy, 250)) {
                    pause(1200)
                    if (verify == null || verify()) return true
                }
            }
        }
        return false
    }

    /**
     * 动作之间的等待。
     *
     * 不能用裸 `Thread.sleep`：`stop()` 是靠 `interrupt()` 停流程的，裸 sleep 抛出的
     * `InterruptedException` 会一路打穿业务线程，最后被业务层的 `catch (Throwable)`
     * 记成「运行异常：null」—— 明明是用户点了停止，看起来却像崩溃。
     */
    private fun pause(ms: Long) {
        if (ms <= 0) return
        runCatching { Thread.sleep(ms) }
    }

    // ------------------------------------------------------------ 内部

    /**
     * 估算一个手势从下发到回调的最长耗时。
     * 续接型 stroke 的总时长是各段之和，这里按最大段估算再留余量即可。
     */
    private fun GestureDescription.durationForTimeout(): Long {
        var total = 0L
        for (i in 0 until strokeCount) {
            total = maxOf(total, runCatching { getStroke(i).duration }.getOrDefault(0L))
        }
        // 续接段是串行播放的，按段数放大
        total *= strokeCount.coerceAtLeast(1)
        return total + COMPLETION_SLACK_MS
    }

    private fun log(msg: String) {
        Log.w(TAG, msg)
        LogBus.emit("[手势] $msg")
    }
}
