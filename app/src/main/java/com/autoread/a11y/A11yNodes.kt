package com.autoread.a11y

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.autoread.service.AutoAccessibilityService
/**
 * 定位层：把「在哪棵树上找什么控件」收敛成一组可组合的查询。
 *
 * 设计参考 AutoTask（xjunz）的 `ktx/AccessibilityNodeInfo.kt` 与 `CoroutineUiObject`，
 * 并吸收 AutoRead 三个 Runner 各自踩出来的过滤规则。三条流程原来各有一份
 * `findText / findById / collect / findByDesc`，行为已经分叉，这里统一。
 *
 * 三条原则：
 *  1. **可见性只在匹配时过滤，绝不用于剪枝**。这是实测结论（2026-12-11）：学习通
 *     WebView 的容器节点大量报 `isVisibleToUser=false`，按可见性剪枝会把整棵内容树
 *     剪掉 —— 一个真实页面从 14 个节点剩下 1 个。原三个 Runner 也是只在命中节点上
 *     判可见性、遍历始终走全树，这里保持一致。
 *  2. **屏幕过滤要按场景选**：[ScreenFilter.HORIZONTAL] 用于横向轮播（所有页的节点
 *     同时在树里，只有水平位置能区分当前页）；[ScreenFilter.FULL] 用于普通页面。
 *  3. **多窗口**：对话框、录音面板常常在独立窗口里，`rootInActiveWindow` 拿不到。
 *     `Scope.WINDOWS` 会遍历该包名的所有窗口。
 */
object A11yNodes {

    /** 搜索范围。 */
    enum class Scope {
        /** 只搜活动窗口（最快，但弹窗/独立 Activity 可能搜不到）。 */
        ACTIVE,

        /** 搜该包名的所有窗口，活动窗口优先。 */
        WINDOWS,

        /** 搜所有窗口（含系统弹窗）。 */
        ALL
    }

    /**
     * 屏幕过滤强度。
     *
     * - [NONE]：不做位置过滤，只要求 bounds 有效。
     * - [HORIZONTAL]：只要求水平方向完整落在屏幕内 —— **横向轮播专用**。
     *   学习通单词跟读页里所有词都在同一棵树里，竖直方向的位置没有区分意义，
     *   加竖直约束反而会漏掉内容。
     * - [FULL]：四边都在屏幕内，普通页面/弹窗用。
     */
    enum class ScreenFilter { NONE, HORIZONTAL, FULL }

    /** 多个命中时挑哪一个。 */
    enum class Pick {
        /** 树序第一个（默认）。 */
        FIRST,

        /** 树序最后一个。 */
        LAST,

        /** 屏幕上最靠下的 —— 操作条位于页面底部时用它，能避开顶部的同名提示。 */
        BOTTOM_MOST,

        /** 屏幕上最靠上的。 */
        TOP_MOST,

        /** 面积最大的 —— 从音标/释义里挑出单词时用。 */
        LARGEST
    }

    enum class MatchMode { EXACT, CONTAINS, PREFIX }

    /**
     * 一条查询。[matches] 只看节点自身属性，不做任何遍历，便于复用。
     */
    data class NodeQuery(
        val text: String? = null,
        val textMode: MatchMode = MatchMode.EXACT,
        val desc: String? = null,
        val descMode: MatchMode = MatchMode.EXACT,
        /**
         * 文本候选集合：命中其中任意一条即算匹配（[textMode] 对每一条生效）。
         *
         * 用于「这几种文案哪一个出现过」的判断 —— 逐条调用 [findByText] 会把整棵树
         * 走 N 遍。注意空集合表示「一条都不接受」，与传 null（不限制文本）不同。
         */
        val anyText: Collection<String>? = null,
        val idContains: String? = null,
        val className: String? = null,
        val clickable: Boolean? = null,
        /**
         * 只接受 isVisibleToUser 的节点（默认开启）。
         *
         * **仅用于过滤命中结果，不用于剪枝遍历** —— 见文件头注释。
         * 也有确实不该看的场景：学习通轮播箭头 `Next slide` 的 isVisibleToUser
         * 就是 false，找它时必须传 false。
         */
        val visibleOnly: Boolean = true,
        val screen: ScreenFilter = ScreenFilter.FULL,
        /** 允许搜索的最大深度，防止异常深的自定义 View 卡住。 */
        val maxDepth: Int = 80
    ) {
        fun matches(node: AccessibilityNodeInfo): Boolean {
            if (className != null && !classNameMatches(node.className?.toString(), className)) {
                return false
            }
            if (clickable != null && node.isClickable != clickable) return false
            if (idContains != null &&
                !node.viewIdResourceName.orEmpty().contains(idContains, ignoreCase = true)
            ) {
                return false
            }
            if (text != null) {
                val t = node.text?.toString()?.trim()
                if (t.isNullOrEmpty() || !matchString(t, text, textMode)) return false
            }
            if (anyText != null) {
                val t = node.text?.toString()?.trim()
                if (t.isNullOrEmpty() || anyText.none { matchString(t, it, textMode) }) return false
            }
            if (desc != null) {
                val d = node.contentDescription?.toString()?.trim()
                if (d.isNullOrEmpty() || !matchString(d, desc, descMode)) return false
            }
            return true
        }
    }

    private fun matchString(actual: String, expect: String, mode: MatchMode): Boolean = when (mode) {
        MatchMode.EXACT -> actual == expect
        MatchMode.CONTAINS -> actual.contains(expect)
        MatchMode.PREFIX -> actual.startsWith(expect)
    }

    /**
     * class 名匹配。
     *
     * 节点给的是全限定名（`android.widget.TextView`），而调用方常常只想写
     * `TextView`。这里允许只写简单名 —— 但**必须是完整的一段**，不做模糊包含，
     * 否则 `View` 会命中 `TextView`、`ImageView`、`WebView` 全部。
     */
    private fun classNameMatches(actual: String?, expect: String): Boolean {
        if (actual == null) return false
        if (actual == expect) return true
        return !expect.contains('.') && actual.substringAfterLast('.') == expect
    }

    /** 屏幕上的一个「带文字的节点」，读页面时的通用原料。 */
    data class Entry(
        val text: String,
        val desc: String,
        val id: String,
        val className: String,
        val rect: Rect,
        val clickable: Boolean,
        val node: AccessibilityNodeInfo
    )

    // ------------------------------------------------------------ 屏幕 / 窗口

    /**
     * 真实屏幕尺寸。
     *
     * **不要用 `resources.displayMetrics`**：它返回的是应用可用区域（实测
     * 1156×2368），而 `boundsInScreen` 是**整屏**坐标（1156×2510）。两者差出状态栏
     * 的 142px，用它做「是否在屏幕内」的判断会把底部操作条误判成离屏并丢掉
     * （学习通的「再读一遍」按钮正好落在这一带）。
     *
     * 优先取 `WindowManager.getMaximumWindowMetrics()`（含系统栏）；取不到再退回
     * `displayMetrics` 并补上状态栏高度。
     */
    fun screenSize(svc: AutoAccessibilityService): android.graphics.Point {
        val now = System.currentTimeMillis()
        val hit = cachedSize
        if (hit != null && hit.x > 0 && hit.y > 0 && now - cachedAt < CACHE_TTL_MS) return hit

        var size: android.graphics.Point? = null
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            size = runCatching {
                val wm = svc.getSystemService(android.content.Context.WINDOW_SERVICE)
                    as android.view.WindowManager
                wm.maximumWindowMetrics.bounds
            }.getOrNull()?.let { android.graphics.Point(it.width(), it.height()) }
        }
        if (size == null || size.x <= 0 || size.y <= 0) {
            // 兜底：displayMetrics 不含系统栏，补上状态栏高度补到整屏
            val dm = svc.resources.displayMetrics
            val statusBar = runCatching {
                val id = svc.resources.getIdentifier("status_bar_height", "dimen", "android")
                if (id > 0) svc.resources.getDimensionPixelSize(id) else 0
            }.getOrDefault(0)
            size = android.graphics.Point(dm.widthPixels, dm.heightPixels + statusBar)
        }
        cachedSize = size
        cachedAt = now
        return size
    }

    /** 屏幕尺寸会随旋转/分屏变化，缓存只保留 1 秒。 */
    private const val CACHE_TTL_MS = 1_000L

    @Volatile
    private var cachedSize: android.graphics.Point? = null

    @Volatile
    private var cachedAt: Long = 0L

    fun screenWidth(svc: AutoAccessibilityService): Int = screenSize(svc).x

    fun screenHeight(svc: AutoAccessibilityService): Int = screenSize(svc).y

    fun screenRect(svc: AutoAccessibilityService): Rect =
        Rect(0, 0, screenWidth(svc), screenHeight(svc))

    /** 窗口根节点的包名（窗口可能已被回收，读取统一兜底）。 */
    fun pkgOf(window: android.view.accessibility.AccessibilityWindowInfo): String? =
        runCatching { window.root?.packageName?.toString() }.getOrNull()

    /**
     * 节点所属窗口的 id（-1 表示拿不到）。
     *
     * `AccessibilityNodeInfo.getWindow()` 是可靠的 —— 比拿 `w.root` 和新实例比对
     * 靠谱得多，后者每次读取都是新对象、永远不相等。
     */
    fun windowIdOf(node: AccessibilityNodeInfo): Int =
        runCatching { node.window?.id }.getOrNull() ?: -1

    /**
     * 该包名的所有窗口根节点。
     *
     * 学习通的录音面板、确认弹窗都在独立窗口里，只看 `rootInActiveWindow` 会漏。
     *
     * **注意**：不能拿 `w.root` 和 `rootInActiveWindow` 做引用比较去重 —— 每次读取
     * `root` 都会返回一个新的节点实例，`!==` 永远为真，活动窗口会被遍历两遍
     * （自检里就直接表现为节点数翻倍）。这里按窗口 id 去重。
     */
    fun windowRoots(
        svc: AutoAccessibilityService,
        pkg: String?,
        excludeWindowId: Int = -1
    ): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>(4)
        val windows = runCatching { svc.windows }.getOrElse { return out }
        for (w in windows) {
            if (pkg != null && pkgOf(w) != pkg) continue
            if (excludeWindowId != -1 && w.id == excludeWindowId) continue
            val root = runCatching { w.root }.getOrNull() ?: continue
            out.add(root)
        }
        return out
    }

    /**
     * 取搜索起点。
     *
     * - [Scope.ACTIVE]：活动窗口；活动窗口不是目标包时（悬浮窗/输入法抢焦点）回退到窗口列表。
     * - [Scope.WINDOWS]：目标包的窗口，活动窗口排在最前（同等命中优先取自前台页面）。
     * - [Scope.ALL]：全部窗口 + 活动窗口。
     */
    fun roots(
        svc: AutoAccessibilityService,
        scope: Scope,
        pkg: String? = null
    ): List<AccessibilityNodeInfo> {
        val active = runCatching { svc.rootInActiveWindow }.getOrNull()
        val activePkg = runCatching { active?.packageName?.toString() }.getOrNull()

        when (scope) {
            Scope.ACTIVE -> {
                if (active != null && (pkg == null || activePkg == pkg)) return listOf(active)
                // 活动窗口不是目标包：可能被悬浮窗/输入法抢了焦点，退到窗口列表找
                return windowRoots(svc, pkg)
            }

            Scope.WINDOWS -> {
                val out = ArrayList<AccessibilityNodeInfo>(4)
                if (active != null && (pkg == null || activePkg == pkg)) out.add(active)
                // 活动窗口已加入，其余窗口按窗口 id 排除它，避免节点被数两遍
                val activeId = if (active != null && (pkg == null || activePkg == pkg)) {
                    windowIdOf(active)
                } else -1
                out.addAll(windowRoots(svc, pkg, excludeWindowId = activeId))
                return out
            }

            Scope.ALL -> {
                val out = ArrayList<AccessibilityNodeInfo>(4)
                if (active != null) out.add(active)
                val activeId = if (active != null) windowIdOf(active) else -1
                out.addAll(windowRoots(svc, null, excludeWindowId = activeId))
                return out
            }
        }
    }

    /**
     * 目标包的活动窗口根节点；活动窗口不是它时从窗口列表里补一个。
     *
     * 读取页面前务必用它，而不是直接用 `rootInActiveWindow` —— 悬浮窗抢到焦点时
     * 后者会给出一个空页面。
     */
    fun appRoot(svc: AutoAccessibilityService, pkg: String): AccessibilityNodeInfo? {
        val active = runCatching { svc.rootInActiveWindow }.getOrNull()
        val activePkg = runCatching { active?.packageName?.toString() }.getOrNull()
        if (active != null && activePkg == pkg) return active
        for (root in windowRoots(svc, pkg)) return root
        return active
    }

    /** 该包名当前是否还有窗口在屏幕上。 */
    fun isVisible(svc: AutoAccessibilityService, pkg: String): Boolean {
        val windows = runCatching { svc.windows }.getOrElse { return false }
        return windows.any { pkgOf(it) == pkg }
    }

    // ------------------------------------------------------------ 几何

    /** 按 [filter] 判断节点位置是否合格。 */
    fun passesScreen(node: AccessibilityNodeInfo, svc: AutoAccessibilityService, filter: ScreenFilter): Boolean {
        if (filter == ScreenFilter.NONE) {
            val r = Rect()
            return runCatching { node.getBoundsInScreen(r) }.isSuccess && r.width() > 0 && r.height() > 0
        }
        val r = Rect()
        if (runCatching { node.getBoundsInScreen(r) }.isFailure) return false
        if (r.width() <= 0 || r.height() <= 0) return false
        val w = screenWidth(svc)
        val h = screenHeight(svc)
        if (r.left < 0 || r.right > w) return false
        if (filter == ScreenFilter.FULL && (r.top < 0 || r.bottom > h)) return false
        return true
    }

    /**
     * 节点**可见**部分的边界：与屏幕、所属窗口、最近的滚动祖先依次求交。
     *
     * 直接拿 `getBoundsInScreen` 的中点去点，可能点在被裁掉的区域上（列表里半个
     * 露出来的按钮、滚动容器里滑出屏幕一半的项）。这里对齐 UiObject2 的做法。
     */
    fun visibleBounds(node: AccessibilityNodeInfo, svc: AutoAccessibilityService): Rect {
        val r = Rect()
        runCatching { node.getBoundsInScreen(r) }.onFailure { return r }
        r.intersect(screenRect(svc))

        runCatching { node.window }.getOrNull()?.let { w ->
            val wb = Rect()
            if (runCatching { w.getBoundsInScreen(wb) }.isSuccess) r.intersect(wb)
        }

        var ancestor: AccessibilityNodeInfo? = runCatching { node.parent }.getOrNull()
        var guard = 0
        while (ancestor != null && guard < 60) {
            guard++
            val current: AccessibilityNodeInfo = ancestor
            if (runCatching { current.isScrollable }.getOrDefault(false)) {
                val ar = Rect()
                if (runCatching { current.getBoundsInScreen(ar) }.isSuccess) r.intersect(ar)
                break
            }
            ancestor = runCatching { current.parent }.getOrNull()
        }
        return r
    }

    /** 可见部分的中心点；控件完全不可见时返回 null。 */
    fun visibleCenter(node: AccessibilityNodeInfo, svc: AutoAccessibilityService): android.graphics.Point? {
        val r = visibleBounds(node, svc)
        if (r.width() <= 0 || r.height() <= 0) return null
        return android.graphics.Point(r.centerX(), r.centerY())
    }

    /**
     * 节点是否还有**可见**部分。
     *
     * 优先用它而不是 `isVisibleToUser`：后者在学习通 WebView 上大面积误报 false。
     * 与 [passesScreen] 的区别是这里考虑了**祖先裁剪** —— 列表里滑出屏幕一半的项，
     * `boundsInScreen` 可能仍落在屏幕内，但可见部分已经为 0。
     */
    fun isOnScreen(node: AccessibilityNodeInfo, svc: AutoAccessibilityService): Boolean {
        val r = visibleBounds(node, svc)
        return r.width() > 0 && r.height() > 0
    }

    // ------------------------------------------------------------ 结构

    /**
     * 从节点自身向上找第一个可点击的节点（含自身），最多 [maxLevels] 层。
     *
     * WebView 里真正吃点击的往往是外面几层的容器：拿到的文本节点本身
     * `isClickable=false`，直接对它 `ACTION_CLICK` 返回 false。
     *
     * @return null 表示整条祖先链都不可点击，只能走坐标手势（见 [A11yGestures.click]）。
     */
    fun clickableSelfOrAncestor(
        node: AccessibilityNodeInfo,
        maxLevels: Int = 6
    ): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth <= maxLevels) {
            val n: AccessibilityNodeInfo = cur
            if (runCatching { n.isClickable }.getOrDefault(false)) return n
            cur = runCatching { n.parent }.getOrNull()
            depth++
        }
        return null
    }

    // ------------------------------------------------------------ 查询（单棵树）

    /**
     * 在**指定子树**里查找。读页面、找箭头这类「就认这一棵树」的场景用它，
     * 语义最接近原来的 `collect` / `findTextNode(root, ...)`。
     */
    fun findIn(
        root: AccessibilityNodeInfo?,
        svc: AutoAccessibilityService,
        query: NodeQuery,
        pick: Pick = Pick.FIRST
    ): AccessibilityNodeInfo? {
        val hits = ArrayList<AccessibilityNodeInfo>(4)
        walk(root, 0, query, svc, hits, 500)
        if (hits.isEmpty()) return null
        return when (pick) {
            Pick.FIRST -> hits.first()
            Pick.LAST -> hits.last()
            Pick.BOTTOM_MOST -> hits.maxByOrNull { centerY(it) ?: -1 } ?: hits.first()
            Pick.TOP_MOST -> hits.minByOrNull { centerY(it) ?: Int.MAX_VALUE } ?: hits.first()
            Pick.LARGEST -> hits.maxByOrNull { area(it) } ?: hits.first()
        }
    }

    /**
     * 在**指定子树**里找出全部命中。
     *
     * 需要「这棵树里有几个 xx」时用它 —— [findIn] 只给一个，反复调用会重复遍历。
     *
     * @param limit 命中上限（0 = 内部按 500 封顶）。
     */
    fun findAllIn(
        root: AccessibilityNodeInfo?,
        svc: AutoAccessibilityService,
        query: NodeQuery,
        limit: Int = 0
    ): List<AccessibilityNodeInfo> {
        val cap = if (limit <= 0) 500 else limit.coerceAtMost(500)
        val out = ArrayList<AccessibilityNodeInfo>(8)
        walk(root, 0, query, svc, out, cap)
        return out
    }

    // ------------------------------------------------------------ 查询（跨窗口）

    /** 按 [scope] 在多个窗口里查找。 */
    fun find(
        svc: AutoAccessibilityService,
        query: NodeQuery,
        scope: Scope = Scope.WINDOWS,
        pkg: String? = null,
        pick: Pick = Pick.FIRST
    ): AccessibilityNodeInfo? {
        val hits = collectFromRoots(svc, query, scope, pkg, 500)
        if (hits.isEmpty()) return null
        return when (pick) {
            Pick.FIRST -> hits.first()
            Pick.LAST -> hits.last()
            Pick.BOTTOM_MOST -> hits.maxByOrNull { centerY(it) ?: -1 } ?: hits.first()
            Pick.TOP_MOST -> hits.minByOrNull { centerY(it) ?: Int.MAX_VALUE } ?: hits.first()
            Pick.LARGEST -> hits.maxByOrNull { area(it) } ?: hits.first()
        }
    }

    /** 按文本精确查找。 */
    fun findByText(
        svc: AutoAccessibilityService,
        text: String,
        scope: Scope = Scope.WINDOWS,
        pkg: String? = null,
        pick: Pick = Pick.FIRST
    ): AccessibilityNodeInfo? = find(svc, NodeQuery(text = text), scope, pkg, pick)

    /** 按文本包含查找。 */
    fun findByTextContains(
        svc: AutoAccessibilityService,
        text: String,
        scope: Scope = Scope.WINDOWS,
        pkg: String? = null
    ): AccessibilityNodeInfo? =
        find(svc, NodeQuery(text = text, textMode = MatchMode.CONTAINS), scope, pkg)

    /**
     * 命中 [texts] 中任意一条的节点（只遍历一次树）。
     *
     * 读页面时常要判断「这几种按钮文案哪一个出现了」，逐条 [findByText] 会把整棵树
     * 走 N 遍。默认用 [MatchMode.CONTAINS]，因为页面文案常带空格/标点前后缀。
     *
     * @return 命中集合中的第一个（按树序）；都没出现返回 null。
     */
    fun findAnyText(
        svc: AutoAccessibilityService,
        texts: Collection<String>,
        scope: Scope = Scope.WINDOWS,
        pkg: String? = null,
        mode: MatchMode = MatchMode.CONTAINS
    ): AccessibilityNodeInfo? {
        val candidates = texts.filter { it.isNotBlank() }
        if (candidates.isEmpty()) return null
        return find(svc, NodeQuery(anyText = candidates, textMode = mode), scope, pkg)
    }

    /** 按 class + 文本联合查找（[className] 可只写简单名，如 `TextView`）。 */
    fun findByClassAndText(
        svc: AutoAccessibilityService,
        className: String,
        text: String,
        scope: Scope = Scope.WINDOWS,
        pkg: String? = null,
        mode: MatchMode = MatchMode.EXACT,
        pick: Pick = Pick.FIRST
    ): AccessibilityNodeInfo? = find(
        svc,
        NodeQuery(className = className, text = text, textMode = mode),
        scope,
        pkg,
        pick
    )

    /** 按 contentDescription 查找（轮播的「Next slide」箭头就是 desc）。 */
    fun findByDesc(
        svc: AutoAccessibilityService,
        desc: String,
        scope: Scope = Scope.WINDOWS,
        pkg: String? = null,
        visibleOnly: Boolean = true
    ): AccessibilityNodeInfo? =
        find(svc, NodeQuery(desc = desc, visibleOnly = visibleOnly), scope, pkg)

    /** 按 resource-id 片段查找（WebView 的 DOM id 会映射成 viewIdResourceName）。 */
    fun findById(
        svc: AutoAccessibilityService,
        idContains: String,
        scope: Scope = Scope.WINDOWS,
        pkg: String? = null
    ): AccessibilityNodeInfo? = find(svc, NodeQuery(idContains = idContains), scope, pkg)

    /**
     * 找出全部命中（跨窗口）。
     *
     * @param limit 命中上限（0 = 不限，内部仍以 500 封顶防止病态树打爆内存）。
     */
    fun findAll(
        svc: AutoAccessibilityService,
        query: NodeQuery,
        scope: Scope = Scope.WINDOWS,
        pkg: String? = null,
        limit: Int = 0
    ): List<AccessibilityNodeInfo> {
        val cap = if (limit <= 0) 500 else limit.coerceAtMost(500)
        return collectFromRoots(svc, query, scope, pkg, cap)
    }

    private fun collectFromRoots(
        svc: AutoAccessibilityService,
        query: NodeQuery,
        scope: Scope,
        pkg: String?,
        cap: Int
    ): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>(8)
        for (root in roots(svc, scope, pkg)) {
            walk(root, 0, query, svc, out, cap)
            if (out.size >= cap) break
        }
        return out
    }

    private fun centerY(node: AccessibilityNodeInfo): Int? = runCatching {
        val r = Rect()
        node.getBoundsInScreen(r)
        r.centerY()
    }.getOrNull()

    private fun area(node: AccessibilityNodeInfo): Int = runCatching {
        val r = Rect()
        node.getBoundsInScreen(r)
        r.width() * r.height()
    }.getOrDefault(0)

    private fun walk(
        node: AccessibilityNodeInfo?,
        depth: Int,
        query: NodeQuery,
        svc: AutoAccessibilityService,
        out: MutableList<AccessibilityNodeInfo>,
        cap: Int
    ) {
        if (node == null || depth > query.maxDepth || out.size >= cap) return
        // 注意：这里不做「不可见子树剪枝」。WebView 里 isVisibleToUser 普遍不可信，
        // 剪枝会让内容树整体消失（实测 14 → 1）。可见性只在下面判断命中时用。
        var ok = true
        if (query.visibleOnly) {
            ok = runCatching { node.isVisibleToUser }.getOrDefault(false)
        }
        if (ok && query.screen != ScreenFilter.NONE) {
            ok = passesScreen(node, svc, query.screen)
        }
        if (ok && query.matches(node)) out.add(node)

        val count = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until count) {
            if (out.size >= cap) return
            walk(runCatching { node.getChild(i) }.getOrNull(), depth + 1, query, svc, out, cap)
        }
    }

    // ------------------------------------------------------------ 文本快照

    /**
     * 把一棵子树里的文本收成一张表。读页面时先取一次快照，再在快照上做多次过滤，
     * 比反复遍历无障碍树快一个量级。
     */
    fun entriesOf(
        root: AccessibilityNodeInfo?,
        svc: AutoAccessibilityService,
        screen: ScreenFilter = ScreenFilter.HORIZONTAL,
        visibleOnly: Boolean = true,
        onScreenOnly: Boolean = true,
        includeDesc: Boolean = false,
        maxDepth: Int = 80
    ): List<Entry> {
        val out = ArrayList<Entry>(64)
        val filter = if (onScreenOnly) screen else ScreenFilter.NONE
        collectEntries(root, 0, svc, out, visibleOnly, filter, includeDesc, maxDepth)
        return out
    }

    /**
     * 跨窗口文本快照（[Scope.WINDOWS] 会把弹窗/独立面板一起收进来）。
     *
     * @param scope 搜索范围，页面读取用 [Scope.WINDOWS]。
     */
    fun entries(
        svc: AutoAccessibilityService,
        pkg: String? = null,
        scope: Scope = Scope.WINDOWS,
        screen: ScreenFilter = ScreenFilter.FULL,
        visibleOnly: Boolean = true,
        onScreenOnly: Boolean = true,
        includeDesc: Boolean = false,
        maxDepth: Int = 80
    ): List<Entry> {
        val out = ArrayList<Entry>(64)
        val filter = if (onScreenOnly) screen else ScreenFilter.NONE
        for (root in roots(svc, scope, pkg)) {
            collectEntries(root, 0, svc, out, visibleOnly, filter, includeDesc, maxDepth)
        }
        return out
    }

    private fun collectEntries(
        node: AccessibilityNodeInfo?,
        depth: Int,
        svc: AutoAccessibilityService,
        out: MutableList<Entry>,
        visibleOnly: Boolean,
        screen: ScreenFilter,
        includeDesc: Boolean,
        maxDepth: Int
    ) {
        if (node == null || depth > maxDepth) return

        val text = runCatching { node.text?.toString()?.trim() }.getOrNull().orEmpty()
        val desc = runCatching { node.contentDescription?.toString()?.trim() }.getOrNull().orEmpty()

        if (text.isNotEmpty() || (includeDesc && desc.isNotEmpty())) {
            val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
            if ((!visibleOnly || visible) && passesScreen(node, svc, screen)) {
                val r = Rect()
                if (runCatching { node.getBoundsInScreen(r) }.isSuccess) {
                    out.add(
                        Entry(
                            text = text,
                            desc = desc,
                            id = runCatching { node.viewIdResourceName }.getOrNull().orEmpty(),
                            className = runCatching { node.className?.toString() }.getOrNull().orEmpty(),
                            rect = Rect(r),
                            clickable = runCatching { node.isClickable }.getOrDefault(false),
                            node = node
                        )
                    )
                }
            }
        }

        val count = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until count) {
            collectEntries(
                node = runCatching { node.getChild(i) }.getOrNull(),
                depth = depth + 1,
                svc = svc,
                out = out,
                visibleOnly = visibleOnly,
                screen = screen,
                includeDesc = includeDesc,
                maxDepth = maxDepth
            )
        }
    }

}
