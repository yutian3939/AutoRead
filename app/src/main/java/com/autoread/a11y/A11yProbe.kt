package com.autoread.a11y
import android.content.Context
import android.graphics.Rect
import android.util.Log
import android.view.ViewConfiguration
import com.autoread.service.AutoAccessibilityService
import com.autoread.core.LogBus
/**
 * 无障碍底层的自检探针：不依赖界面，用广播逐项验证「定位 / 点击 / 长按 / 滑动 / 抖动」。
 *
 *     adb shell am broadcast -n com.autoread/.RunReceiver -a com.autoread.A11Y_PROBE
 *
 * 只读操作（定位、读取快照）在任何页面都能跑；写操作（点击/滑动）会**真的点屏幕**，
 * 所以默认只在页面为 AutoRead 自己时做只读部分，需要动手时明确加参数：
 *
 *     ... -a com.autoread.A11Y_PROBE --ez gestures true
 *
 * 输出走 `AutoRead.Probe` tag，同时进 LogBus（悬浮窗可见）。
 */
object A11yProbe {
    private const val TAG = "AutoRead.Probe"

    /**
     * @param withGestures 是否真的下发点击/滑动（会在屏幕上留下动作）
     * @param pkg 只读扫树的过滤包名，null = 不过滤
     */
    fun run(context: Context, withGestures: Boolean, pkg: String?) {
        Thread({ runInner(context.applicationContext, withGestures, pkg) }, "a11y-probe").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 定点点击探针：在指定坐标上用**每一种**通道各点一次，报告哪个通道真的生效。
     *
     *     adb shell am broadcast -n com.autoread/.service.RunReceiver \
     *       -a com.autoread.A11Y_PROBE --ei tapX 579 --ei tapY 677 --es verifyText 结束
     *
     * 用来判断「WebView 里某控件到底吃哪种点击」：ACTION_CLICK 常返回 true 却没反应，
     * shell input tap 有时也不灵，只有无障碍手势真正派发触摸事件。
     */
    fun tapProbe(context: Context, x: Int, y: Int, verifyText: String?) {
        Thread({
            val svc = AutoAccessibilityService.instance
            if (svc == null) {
                fail("无障碍服务未连接")
                return@Thread
            }
            ok("== 定点点击探针 @($x,$y)，验证文本='$verifyText' ==")

            fun verify(): Boolean {
                if (verifyText.isNullOrBlank()) return true
                return A11yNodes.findByTextContains(
                    svc, verifyText, A11yNodes.Scope.WINDOWS, null
                ) != null
            }

            val before = verify()
            ok("点击前，目标文本存在=$before")

            // 1) 无障碍手势
            val g = A11yGestures.tap(svc, x, y)
            Thread.sleep(1200)
            ok("通道1 无障碍手势 tap=$g，命中=${verify()}")

            // 2) shell input tap
            val s = A11yGestures.shellTap(context, x, y)
            Thread.sleep(1200)
            ok("通道2 shell input tap=$s，命中=${verify()}")

            // 3) 长按手势（部分 WebView 链接只吃长按）
            val l = A11yGestures.longPress(svc, x, y, 600)
            Thread.sleep(1200)
            ok("通道3 长按 600ms=$l，命中=${verify()}")

            ok("== 探针结束 ==")
        }, "a11y-tap-probe").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 节点诊断：按文本找到目标节点，打印它的全部几何/属性，再分别用
     * ACTION_CLICK 与手势点击试，并报告页面是否真的变化。
     *
     *     adb shell am broadcast ... -a com.autoread.A11Y_PROBE --es findText 查看总结评价
     *
     * 用于区分「选错节点」和「选对了但点不动」。
     */
    fun nodeProbe(context: Context, text: String) {
        Thread({
            val svc = AutoAccessibilityService.instance
            if (svc == null) {
                fail("无障碍服务未连接")
                return@Thread
            }
            ok("== 节点诊断：'$text' ==")

            // 分别看单窗口与跨窗口的结果
            val inActive = A11yNodes.find(
                svc,
                A11yNodes.NodeQuery(text = text, textMode = A11yNodes.MatchMode.CONTAINS,
                    screen = A11yNodes.ScreenFilter.HORIZONTAL),
                A11yNodes.Scope.ACTIVE, null
            )
            val inWindows = A11yNodes.find(
                svc,
                A11yNodes.NodeQuery(text = text, textMode = A11yNodes.MatchMode.CONTAINS,
                    screen = A11yNodes.ScreenFilter.HORIZONTAL),
                A11yNodes.Scope.WINDOWS, null
            )
            ok("ACTIVE 命中: ${describe(svc, inActive)}")
            ok("WINDOWS 命中: ${describe(svc, inWindows)}")

            val target = inWindows ?: inActive
            if (target == null) {
                fail("两种范围都没找到")
                return@Thread
            }

            // 可点击祖先链
            var n: android.view.accessibility.AccessibilityNodeInfo? = target
            var depth = 0
            while (n != null && depth <= 5) {
                val r = android.graphics.Rect()
                n.getBoundsInScreen(r)
                ok("  祖先[$depth] cls=${n.className} click=${n.isClickable} bounds=$r")
                n = n.parent
                depth++
            }

            val before = countText(svc, text)
            ok("点击前，含该文本的可见节点数=$before")

            // 1) ACTION_CLICK
            val a11yClick = runCatching {
                target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
            }.getOrDefault(false)
            Thread.sleep(1500)
            ok("ACTION_CLICK 返回=$a11yClick，之后节点数=${countText(svc, text)}")

            // 2) 手势点可见中心
            val c = A11yNodes.visibleCenter(target, svc)
            if (c != null) {
                val g = A11yGestures.tap(svc, c.x, c.y)
                Thread.sleep(1500)
                ok("手势 tap=(${c.x},${c.y}) 返回=$g，之后节点数=${countText(svc, text)}")
            }

            // 3) 250ms 稍长点击（WebView 的链接有时认不出过短的触摸）
            if (c != null) {
                val g2 = A11yGestures.tap(svc, c.x, c.y, 250)
                Thread.sleep(1500)
                ok("手势 tap 250ms 返回=$g2，之后节点数=${countText(svc, text)}")
            }

            ok("== 诊断结束 ==")
        }, "a11y-node-probe").apply {
            isDaemon = true
            start()
        }
    }

    private fun describe(svc: AutoAccessibilityService, node: android.view.accessibility.AccessibilityNodeInfo?): String {
        if (node == null) return "null"
        val r = android.graphics.Rect()
        node.getBoundsInScreen(r)
        return "cls=${node.className} click=${node.isClickable} vis=${node.isVisibleToUser} " +
            "bounds=$r pkg=${node.packageName} win=${A11yNodes.windowIdOf(node)}"
    }

    private fun countText(svc: AutoAccessibilityService, text: String): Int =
        A11yNodes.findAll(
            svc,
            A11yNodes.NodeQuery(text = text, textMode = A11yNodes.MatchMode.CONTAINS,
                screen = A11yNodes.ScreenFilter.HORIZONTAL),
            A11yNodes.Scope.WINDOWS, null
        ).size

    private fun runInner(ctx: Context, withGestures: Boolean, pkg: String?) {
        val svc = AutoAccessibilityService.instance
        if (svc == null) {
            fail("无障碍服务未连接")
            return
        }
        val t0 = System.currentTimeMillis()
        ok("== 无障碍自检开始 ==")
        val size = A11yNodes.screenSize(svc)
        val dm = svc.resources.displayMetrics
        ok("屏幕 ${size.x}x${size.y}（displayMetrics ${dm.widthPixels}x${dm.heightPixels}，" +
            "差 ${size.y - dm.heightPixels}px），density=${dm.density}，SDK=${android.os.Build.VERSION.SDK_INT}")
        if (size.y != dm.heightPixels) {
            ok("注意：displayMetrics 不含系统栏。用 screenSize() 判断「是否在屏幕内」，否则底部控件会被误判离屏")
        }
        ok("tapTimeout=${ViewConfiguration.getTapTimeout()}ms，" +
            "longPressTimeout=${ViewConfiguration.getLongPressTimeout()}ms")

        // 1) 窗口
        val windows = runCatching { svc.windows }.getOrElse { emptyList() }
        ok("窗口数 ${windows.size}：" + windows.joinToString(", ") { w ->
            "${A11yNodes.pkgOf(w) ?: "?"}#${w.type}"
        })

        // 2) 定位
        val tLoc = System.currentTimeMillis()
        val entries = A11yNodes.entries(svc, pkg = pkg, includeDesc = true)
        val locMs = System.currentTimeMillis() - tLoc
        ok("可见文本节点 ${entries.size} 个，耗时 ${locMs}ms" +
            if (pkg != null) "（包名 $pkg）" else "")

        // 对照：不按 isVisibleToUser 剪枝，只按坐标过滤。WebView 的容器节点经常
        // 报 isVisibleToUser=false，剪枝会把整棵内容树剪掉（学习通实测只剩 1 个节点）。
        val tAll = System.currentTimeMillis()
        val allEntries = A11yNodes.entries(
            svc, pkg = pkg, visibleOnly = false, includeDesc = true
        )
        val allMs = System.currentTimeMillis() - tAll
        ok("不剪枝：屏幕内文本节点 ${allEntries.size} 个，耗时 ${allMs}ms")
        if (allEntries.size > entries.size) {
            ok("剪枝丢掉 ${allEntries.size - entries.size} 个节点 —— 这些是 isVisibleToUser=false " +
                "但坐标在屏幕内的节点，读页面时不能指望它")
        }

        // 3) 跨窗口 / 活动窗口对比，验证「活动窗口被抢」的兜底确实有用
        val active = runCatching { svc.rootInActiveWindow }.getOrNull()
        val activePkg = runCatching { active?.packageName?.toString() }.getOrNull()
        val activeEntries = if (active != null) {
            A11yNodes.entries(svc, pkg = activePkg, scope = A11yNodes.Scope.ACTIVE)
        } else emptyList()
        ok("活动窗口 pkg=$activePkg，ACTIVE 范围读到 ${activeEntries.size} 个；" +
            "WINDOWS 范围读到 ${entries.size} 个")
        if (entries.size > activeEntries.size) {
            ok("跨窗口比活动窗口多 ${entries.size - activeEntries.size} 个节点 —— 弹窗/面板在独立窗口里")
        }

        // 4) 各种定位 API 抽测
        if (entries.isNotEmpty()) {
            val sample = entries.first()
            ok("样本 text='${sample.text.take(30)}' desc='${sample.desc.take(20)}' " +
                "cls=${sample.className.substringAfterLast('.')} " +
                "bounds=${sample.rect.left},${sample.rect.top},${sample.rect.right},${sample.rect.bottom}")

            val byText = if (sample.text.isNotEmpty()) {
                A11yNodes.findByText(svc, sample.text, pkg = pkg)
            } else null
            ok("findByText 命中=${byText != null}")

            val byContains = if (sample.text.length >= 2) {
                A11yNodes.findByTextContains(svc, sample.text.take(2), pkg = pkg)
            } else null
            ok("findByTextContains 命中=${byContains != null}")

            val withDesc = entries.firstOrNull { it.desc.isNotEmpty() }
            if (withDesc != null) {
                ok("findByDesc 命中=${A11yNodes.findByDesc(svc, withDesc.desc, pkg = pkg) != null}")
            }
            val withId = entries.firstOrNull { it.id.isNotEmpty() }
            if (withId != null) {
                ok("findById 命中=${A11yNodes.findById(svc, withId.id.substringAfterLast('/'), pkg = pkg) != null}")
            }
            // 位置挑选
            val bottom = A11yNodes.findAll(
                svc,
                A11yNodes.NodeQuery(text = sample.text, textMode = A11yNodes.MatchMode.CONTAINS),
                pkg = pkg
            )
            ok("BOTTOM_MOST 选中 y=${bottom.firstOrNull()?.let { n -> Rect().also { n.getBoundsInScreen(it) }.centerY() }}")

            // 通用查询自检：这些是底层工具（对标 AutoTask 的能力面），
            // 当前流程未必用到，但必须确认它们在真实页面上真的能出结果。
            ok("isOnScreen=${A11yNodes.isOnScreen(sample.node, svc)}")
            ok("clickableSelfOrAncestor=" +
                (A11yNodes.clickableSelfOrAncestor(sample.node)?.className ?: "无可点击祖先"))

            if (sample.text.isNotEmpty()) {
                val anyHit = A11yNodes.findAnyText(
                    svc,
                    listOf("___absent_a___", sample.text.take(2)),
                    pkg = pkg
                )
                ok("findAnyText 命中=${anyHit != null}")
                ok("findAnyText 全不匹配返回 null=" +
                    (A11yNodes.findAnyText(svc, listOf("___absent_a___", "___absent_b___"), pkg = pkg) == null))

                val simpleCls = sample.className.substringAfterLast('.')
                ok("findByClassAndText('$simpleCls') 命中=" +
                    (A11yNodes.findByClassAndText(svc, simpleCls, sample.text, pkg = pkg) != null))

                val treeRoot = A11yNodes.appRoot(svc, sample.node.packageName?.toString().orEmpty())
                if (treeRoot != null) {
                    val inTree = A11yNodes.findAllIn(
                        treeRoot, svc,
                        A11yNodes.NodeQuery(
                            text = sample.text,
                            textMode = A11yNodes.MatchMode.CONTAINS
                        )
                    ).size
                    ok("findAllIn 单子树命中=$inTree，同条件跨窗口命中=${countText(svc, sample.text)}")
                }
            }
        }

        if (!withGestures) {
        ok("（只读模式，未下发手势；加 --ez gestures true 可测点击/滑动）")
            ok("== 自检结束 ${System.currentTimeMillis() - t0}ms ==")
            return
        }

        // 5) 手势：只点自己，绝不点别人的界面
        ok("== 手势自检（会真的触摸屏幕）==")
        val (freeX, freeY) = A11yGestures.freePoint(svc)
        ok("空闲落点 ($freeX,$freeY)，避开本应用悬浮窗")

        ok("nudgeRefresh（原地抖动，净位移 0）…")
        val nudged = A11yGestures.nudgeRefresh(svc)
        ok("nudgeRefresh 结果=$nudged")
        Thread.sleep(300)

        ok("tap 一次 @($freeX,$freeY) …")
        val tapped = A11yGestures.tap(svc, freeX.toInt(), freeY.toInt())
        ok("tap 结果=$tapped")
        Thread.sleep(300)

        ok("longPress 600ms @($freeX,$freeY) …")
        val pressed = A11yGestures.longPress(svc, freeX.toInt(), freeY.toInt(), 600)
        ok("longPress 结果=$pressed")
        Thread.sleep(300)

        ok("swipe 垂直 30 步（在空闲区域小幅滑动，不改页面状态）…")
        val sw = A11yGestures.swipe(
            svc,
            freeX.toInt(), (freeY - 60).toInt(),
            freeX.toInt(), (freeY + 60).toInt(),
            steps = 20
        )
        ok("swipe 结果=$sw")

        ok("scrollForward / scrollBackward（中部区域，会真的滚一下页面）…")
        val fwd = A11yGestures.scrollForward(svc, steps = 12)
        Thread.sleep(400)
        val bwd = A11yGestures.scrollBackward(svc, steps = 12)
        ok("scrollForward=$fwd scrollBackward=$bwd")

        ok("swipeIn（在空闲落点周围按比例滑动）…")
        val band = Rect(
            (freeX - 60).toInt(), (freeY - 60).toInt(),
            (freeX + 60).toInt(), (freeY + 60).toInt()
        )
        ok("swipeIn 结果=${A11yGestures.swipeIn(svc, band, 0.5f, 0.8f, 0.5f, 0.2f, steps = 10)}")

        ok("longPressAndVerify（不传 verify，只看手势是否完成）…")
        ok("longPressAndVerify 结果=" +
            A11yGestures.longPressAndVerify(
                svc, freeX.toInt(), freeY.toInt(), 600,
                attempts = 1, settleMs = 300
            ))

        ok("shellSwipe（Shizuku 兜底通道，异步下发）…")
        ok("shellSwipe 结果=" +
            A11yGestures.shellSwipe(
                ctx, freeX.toInt(), (freeY - 50).toInt(),
                freeX.toInt(), (freeY + 50).toInt()
            ))

        // 串行化验证：连发两个手势，第二个必须排队而不是被丢弃
        ok("串行化验证：连续两次 tap…")
        var successCount = 0
        repeat(2) { i ->
            if (A11yGestures.tap(svc, freeX.toInt(), freeY.toInt())) successCount++
            Log.i(TAG, "连发第 ${i + 1} 次 tap 完成")
        }
        ok("连发 2 次，成功 $successCount 次（应为 2；若为 0/1 说明分发被丢弃）")
        ok("lastError=${A11yGestures.lastError ?: "无"}")

        ok("== 手势自检结束 ${System.currentTimeMillis() - t0}ms ==")
    }

    private fun ok(msg: String) {
        Log.i(TAG, msg)
        LogBus.emit("[自检] $msg")
    }

    private fun fail(msg: String) {
        Log.e(TAG, msg)
        LogBus.emit("[自检] ✗ $msg")
    }
}
