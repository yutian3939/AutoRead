package com.autoread.a11y

import android.content.Context
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.autoread.core.LogBus
import com.autoread.service.AutoAccessibilityService

/**
 * 一次自动化运行的活动上下文：日志前缀 + 存活谓词 + 可中止的休眠，
 * 外加几个「跑流程时反复要用」的等待/读取/重绑工具。
 *
 * 三个 Runner 原来各有一份 `sleep` / `log`，行为还不一致（只有 Runner 的 sleep
 * 处理中断，另两个被打断会抛出 InterruptedException 打穿流程）。这里统一：
 *
 *  - [sleep] 可被 `Thread.interrupt()` 立刻打断（`stop()` 就是这么做的），并返回
 *    是否睡完 —— 调用方据此决定要不要继续下一步，而不是傻等下一轮；
 *  - [alive] 为 false 时休眠立即返回，不再空转；
 *  - [waitUntil] / [awaitService] 是所有「轮询等某状态出现」的统一实现。
 */
class A11ySession(
    val context: Context,
    /** 日志前缀（logcat tag）。 */
    val tag: String,
    /** 流程是否还在运行。中断后所有等待立即返回。 */
    private val alive: () -> Boolean
) {
    fun isAlive(): Boolean = alive()

    fun log(msg: String) {
        Log.i(tag, msg)
        LogBus.emit("[${tag.removePrefix("AutoRead.")}] $msg")
    }

    // ------------------------------------------------------------ 等待

    /**
     * 可中止休眠。
     *
     * 不做「切成小段轮询」是因为 `stop()` 用的是 interrupt，切段反而会让停止
     * 在最长的等待里延后。
     *
     * @return true 正常睡完；false 被打断或流程已停止（调用方应尽快退出）。
     */
    fun sleep(ms: Long): Boolean {
        if (ms <= 0) return true
        if (!isAlive()) return false
        return try {
            Thread.sleep(ms)
            true
        } catch (_: InterruptedException) {
            // 停止时被打断：立刻返回。不重新置位中断标记 —— 否则后续 sleep
            // 会立刻返回，等同于忙等。
            false
        }
    }

    /**
     * 轮询等待条件成立。
     *
     * 典型用法是「等录音面板出现」「等分数写回页面」「等页面切走」。
     *
     * @param intervalMs 轮询间隔。太短会拖慢无障碍树刷新（每次取树都是 IPC），
     *                   一般 150~300ms。
     * @return 条件成立 true；超时或被停止 false（被停止时不看条件，一律 false）。
     */
    fun waitUntil(timeoutMs: Long, intervalMs: Long = 200, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (isAlive()) {
            if (predicate()) return true
            val remain = deadline - System.currentTimeMillis()
            if (remain <= 0) return false
            // 最后一段不要睡过头，否则超时判定会被拉长一个 interval
            if (!sleep(minOf(intervalMs, remain))) return false
        }
        return false
    }

    /**
     * 等无障碍服务连上。
     *
     * 注意它只保证「服务实例存在」，不保证目标应用的窗口已经出现 —— 后者要用
     * [waitUntil] 配 [A11yNodes.isVisible] 判断。
     *
     * @return 连上的服务实例；超时为 null。
     */
    fun awaitService(timeoutMs: Long = 15_000, pollMs: Long = 200): AutoAccessibilityService? {
        waitUntil(timeoutMs, pollMs) { AutoAccessibilityService.instance != null }
        return AutoAccessibilityService.instance
    }

    // ------------------------------------------------------------ 读取

    /**
     * 目标包的窗口根节点；不传 [pkg] 时用活动窗口。
     *
     * 每次调用都重新取 —— 页面刷新后旧节点引用会失效，长期持有没有意义。
     * 传了 [pkg] 时走 [A11yNodes.appRoot]，会自动绕开抢焦点的悬浮窗。
     */
    fun root(pkg: String? = null): AccessibilityNodeInfo? {
        val svc = AutoAccessibilityService.instance ?: return null
        return if (pkg == null) {
            runCatching { svc.rootInActiveWindow }.getOrNull()
        } else {
            A11yNodes.appRoot(svc, pkg)
        }
    }

    /**
     * 读一次页面文本快照。读页面的标准入口：先取一次快照，再在快照上做多次过滤，
     * 比反复遍历无障碍树快一个量级。
     *
     * @param scope  [A11yNodes.Scope.WINDOWS] 会把弹窗/录音面板一起收进来。
     * @param screen 横向轮播页用 [A11yNodes.ScreenFilter.HORIZONTAL]，普通页面用 FULL。
     */
    fun snapshot(
        pkg: String? = null,
        scope: A11yNodes.Scope = A11yNodes.Scope.WINDOWS,
        screen: A11yNodes.ScreenFilter = A11yNodes.ScreenFilter.FULL,
        visibleOnly: Boolean = true,
        includeDesc: Boolean = false
    ): List<A11yNodes.Entry> {
        val svc = AutoAccessibilityService.instance ?: return emptyList()
        return A11yNodes.entries(
            svc,
            pkg = pkg,
            scope = scope,
            screen = screen,
            visibleOnly = visibleOnly,
            includeDesc = includeDesc
        )
    }

    companion object {
        private const val BIND_TAG = "AutoRead.A11y"

        /** 重绑节流：4 秒。跨流程共享，避免两条流程各自节流、互相对打。 */
        private const val REBIND_THROTTLE_MS = 4_000L

        @Volatile
        private var lastRebindAt = 0L

        /**
         * 通过 Shizuku 把无障碍服务「摘掉再挂上」。
         *
         * MIUI/HyperOS 上 `settings put secure enabled_accessibility_services` 写成功
         * 系统也不会重新绑定，必须让列表里的值**真的变化一次**（先移除、再写回）。
         * 之前这条路写在 `WordRunner` 里，`ParagraphRunner` 反向调用它 —— 底层工具
         * 挂在业务类上属于分层倒挂，这里挪回 a11y 层。
         *
         * 4 秒内重复调用直接返回 false（已节流，不是失败）。
         *
         * @return 这次是否真的执行了重绑并且命令成功。
         */
        fun ensureAccessibility(context: Context): Boolean {
            val now = System.currentTimeMillis()
            if (now - lastRebindAt < REBIND_THROTTLE_MS) return false
            lastRebindAt = now

            val expected = context.packageName + "/" + AutoAccessibilityService::class.java.name
            val cr = context.contentResolver
            val current = Settings.Secure.getString(
                cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            // 保留其它已启用的无障碍服务，只动自己这一项
            val others = current.split(':').filter { it.isNotBlank() && it != expected }
            val off = others.joinToString(":")
            val on = if (off.isBlank()) expected else "$off:$expected"

            val exec = com.indidevs.android.shellom.integrations.shizuku.ShizukuExecutor(
                autoRequestPermission = false
            )
            val ok = runCatching {
                kotlinx.coroutines.runBlocking {
                    exec.execute("settings put secure enabled_accessibility_services '$off'")
                }
                // 让系统真的观察到一次「关闭」，300ms 是实测能触发重绑的下限附近
                Thread.sleep(300)
                kotlinx.coroutines.runBlocking {
                    val a = exec.execute("settings put secure enabled_accessibility_services '$on'")
                    val b = exec.execute("settings put secure accessibility_enabled 1")
                    a.isSuccess && b.isSuccess
                }
            }.getOrElse {
                Log.w(BIND_TAG, "重绑无障碍失败", it)
                false
            }
            val msg = "通过 Shizuku 重绑无障碍 ok=$ok"
            Log.i(BIND_TAG, msg)
            LogBus.emit("[A11y] $msg")
            return ok
        }
    }
}
