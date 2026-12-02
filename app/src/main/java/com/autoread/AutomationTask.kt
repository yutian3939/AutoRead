package com.autoread

import android.content.Context

/**
 * 一条可执行的自动化流程。后续新增流程（其它学习平台、签到、通知清理等）
 * 只需要实现本接口并注册到 [TaskRegistry]。
 */
interface AutomationTask {
    val id: String
    val title: String
    val description: String

    fun isRunning(): Boolean
    fun start(context: Context)
    fun stop()

    fun addLogListener(listener: (String) -> Unit)
    fun removeLogListener(listener: (String) -> Unit)
    fun recentLogs(): List<String> = emptyList()
}

/** 流程注册表：UI 只依赖这里，新增流程时改一行即可。 */
object TaskRegistry {
    /** 主页选定任务后发出，用于同步悬浮窗。 */
    const val ACTION_TASK_CHANGED = "com.autoread.TASK_CHANGED"
    const val EXTRA_TASK_ID = "task_id"

    val tasks: List<AutomationTask> = listOf(
        ChaoxingWordTask,
        ChaoxingDialogueTask,
        ChaoxingParagraphTask
    )
}

/** 学习通「单词跟读」流程，底层复用现有的 Runner。 */
/** 学习通「情景对话」流程：AI 生成英文回复，TTS 注入麦克风。 */
object ChaoxingDialogueTask : AutomationTask {
    override val id: String = "chaoxing-dialogue"
    override val title: String = "学习通 · 情景对话"
    override val description: String =
        "读取情景与对方发言，调用 OpenAI 兼容接口生成英文回复，TTS 注入麦克风后长按说话"

    override fun isRunning(): Boolean = DialogueRunner.isRunning()

    override fun start(context: Context) {
        DialogueRunner.start(context)
    }

    override fun stop() {
        DialogueRunner.stop()
    }

    override fun addLogListener(listener: (String) -> Unit) = LogBus.addListener(listener)

    override fun removeLogListener(listener: (String) -> Unit) = LogBus.removeListener(listener)

    override fun recentLogs(): List<String> = LogBus.recentLines()
}

object ChaoxingWordTask : AutomationTask {
    override val id: String = "chaoxing-word"
    override val title: String = "学习通 · 单词跟读"
    override val description: String = "读取当前单词、注入发音、长按录音；低于阈值重读，达到阈值等自动翻页（阈值可在设置里改）"

    override fun isRunning(): Boolean = Runner.isRunning()

    override fun start(context: Context) {
        Runner.start(context, dryRun = false)
    }

    override fun stop() {
        Runner.stop()
    }

    override fun addLogListener(listener: (String) -> Unit) = Runner.addLogListener(listener)

    override fun removeLogListener(listener: (String) -> Unit) = Runner.removeLogListener(listener)

    override fun recentLogs(): List<String> = Runner.recentLogLines()
}

/** 学习通「段落朗读」：整段 TTS 注入录音，录完点「上传」，智能测评/提交留给用户。 */
object ChaoxingParagraphTask : AutomationTask {
    override val id: String = "chaoxing-paragraph"
    override val title: String = "学习通 · 段落朗读"
    override val description: String =
        "读取整段英文，TTS 注入麦克风录完整段后自动「上传」，可按需自动「提交」"

    override fun isRunning(): Boolean = ParagraphRunner.isRunning()

    override fun start(context: Context) {
        ParagraphRunner.start(context)
    }

    override fun stop() {
        ParagraphRunner.stop()
    }

    override fun addLogListener(listener: (String) -> Unit) = ParagraphRunner.addLogListener(listener)

    override fun removeLogListener(listener: (String) -> Unit) = ParagraphRunner.removeLogListener(listener)

    override fun recentLogs(): List<String> = ParagraphRunner.recentLogLines()
}
