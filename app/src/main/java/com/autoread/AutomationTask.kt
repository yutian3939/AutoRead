package com.autoread

import android.content.Context

// ==== REFACTOR 计划标记（分支 dlx_dev_dev，完整说明见根目录 REFACTOR_PLAN.md）====
// FIXME(FIX-4) 31-32 行注释错位：前一条 KDoc「学习通『单词跟读』流程，底层复用现有的 Runner」
//   挂在 ChaoxingDialogueTask 上，中间还夹了个空 KDoc → 移到 ChaoxingWordTask 上方并删空注释
// 说明：本文件的 AutomationTask 接口 + TaskRegistry 是项目中唯一做对了的复用点
// ==== 标记结束 ====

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
    val tasks: List<AutomationTask> = listOf(
        ChaoxingWordTask,
        ChaoxingDialogueTask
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
