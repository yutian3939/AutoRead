package com.autoread.core
import java.util.concurrent.CopyOnWriteArrayList

/** 全局日志总线：所有流程的日志都汇总到这里，悬浮窗和日志对话框统一订阅。 */
object LogBus {
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val recent = ArrayDeque<String>()

    fun emit(line: String) {
        synchronized(recent) {
            recent.addLast(line)
            while (recent.size > 300) recent.removeFirst()
        }
        listeners.forEach { runCatching { it(line) } }
    }

    fun addListener(listener: (String) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (String) -> Unit) {
        listeners.remove(listener)
    }

    fun recentLines(): List<String> = synchronized(recent) { recent.toList() }
}
