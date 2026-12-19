package com.autoread.settings
import android.content.Context
import com.autoread.audio.TtsEngine
/** 每个流程的持久化设置（目前只有单词跟读用）。 */
object TaskSettings {
    /** 读到新词后等示范读音播完的时长（与 TTS 合成时间重叠计算）。 */
    const val WORD_DEMO_WAIT_MS = 1_500L

    private const val PREFS = "autoread_task_settings"
    private const val KEY_MIN_SCORE = "min_score"
    private const val KEY_REVIEW = "review_after_complete"
    private const val KEY_AUTO_SUBMIT = "auto_submit"
    private const val KEY_SKIP_DEMO_WAIT = "skip_demo_wait"
    private const val KEY_WORD_TTS_PROVIDER = "word_tts_provider"
    private const val KEY_ARROW_CHANNEL = "arrow_click_channel"
    private const val KEY_WORD_RETRY_COUNT = "word_retry_count"
    private const val KEY_WORD_ALT_PROVIDER = "word_alt_tts_provider"
    private const val KEY_WORD_ALT_ON_RETRY = "word_alt_on_retry"
    private const val KEY_WORD_ALT_RETRY_START = "word_alt_retry_start"
    private const val KEY_WORD_ALT_ON_LOW_SCORE = "word_alt_on_low_score"
    private const val KEY_WORD_ALT_LOW_SCORE = "word_alt_low_score_threshold"
    private const val KEY_PARA_TTS_PROVIDER = "para_tts_provider"
    private const val KEY_PARA_TAIL_SECONDS = "para_tail_seconds"
    private const val KEY_PARA_AUTO_UPLOAD = "para_auto_upload"
    private const val KEY_PARA_CONFIRM_REPLACE = "para_confirm_replace"
    private const val KEY_PARA_AUTO_SUBMIT = "para_auto_submit"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun minScore(context: Context): Double =
        prefs(context).getFloat(KEY_MIN_SCORE, 80f).toDouble()

    fun setMinScore(context: Context, value: Double) {
        prefs(context).edit().putFloat(KEY_MIN_SCORE, value.toFloat()).apply()
    }

    fun reviewAfterComplete(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REVIEW, false)

    fun setReviewAfterComplete(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_REVIEW, value).apply()
    }

    fun autoSubmit(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_SUBMIT, false)

    fun setAutoSubmit(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SUBMIT, value).apply()
    }

    /**
     * 是否在读到新词时等待示范读音播完。
     *
     * 学习通进新词会先播放一遍示范读音，读完之前长按录音会被判无效，
     * 所以默认等满 [WORD_DEMO_WAIT_MS]（与 TTS 合成时间重叠）。
     * 关掉后立刻就读，适合网络很慢、或示范其实早就播完的场景。
     */
    fun skipDemoWait(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SKIP_DEMO_WAIT, false)

    fun setSkipDemoWait(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_SKIP_DEMO_WAIT, value).apply()
    }

    /** 单词跟读的 TTS 方案；默认 [TtsEngine.PROVIDER_GLOBAL] 表示跟随全局配置。 */
    fun wordTtsProvider(context: Context): String =
        prefs(context).getString(KEY_WORD_TTS_PROVIDER, TtsEngine.PROVIDER_GLOBAL)
            ?: TtsEngine.PROVIDER_GLOBAL

    fun setWordTtsProvider(context: Context, value: String) {
        prefs(context).edit().putString(KEY_WORD_TTS_PROVIDER, value).apply()
    }

    // ------------------------------------------------------------ 单词跟读 · 翻页

    /** 翻页箭头**优先**使用的点击方式（见 `WordRunner.ArrowChannel`）。 */
    enum class ArrowClick(val id: String, val label: String) {
        /** 自动：无障碍动作优先，无效再手势、shell。 */
        AUTO("auto", "自动（无障碍动作优先）"),

        /** 无障碍 `ACTION_CLICK` 优先。 */
        ACTION("action", "无障碍点击优先"),

        /** 真实手势点击优先。Android 17 机型的箭头常只认它。 */
        GESTURE("gesture", "手势点击优先"),

        /** Shizuku `input tap` 优先。 */
        SHELL("shell", "shell 点击优先");

        companion object {
            fun of(id: String?): ArrowClick = entries.firstOrNull { it.id == id } ?: AUTO
        }
    }

    /**
     * 翻页箭头的点击方式。
     *
     * 之所以做成设置而不是固定「三通道逐级试」：逐级试在无障碍点击生效的机型上
     * 一次就中（很快），但在只认触摸的机型上每翻一页都要多试一次、多等两秒多。
     * 选错只是慢，不会失效 —— 选中的通道仍排在前面，其余通道继续兜底。
     */
    fun arrowClick(context: Context): ArrowClick =
        ArrowClick.of(prefs(context).getString(KEY_ARROW_CHANNEL, ArrowClick.AUTO.id))

    fun setArrowClick(context: Context, value: ArrowClick) {
        prefs(context).edit().putString(KEY_ARROW_CHANNEL, value.id).apply()
    }


    // ------------------------------------------------------------ 段落朗读

    /** 段落朗读的 TTS 方案；默认跟随全局。 */
    fun paragraphTtsProvider(context: Context): String =
        prefs(context).getString(KEY_PARA_TTS_PROVIDER, TtsEngine.PROVIDER_GLOBAL)
            ?: TtsEngine.PROVIDER_GLOBAL

    fun setParagraphTtsProvider(context: Context, value: String) {
        prefs(context).edit().putString(KEY_PARA_TTS_PROVIDER, value).apply()
    }

    /** 录音尾部余量（秒）：音频播完后多录一会儿，避免尾音被截断。 */
    fun paragraphTailSeconds(context: Context): Int =
        prefs(context).getInt(KEY_PARA_TAIL_SECONDS, 2).coerceIn(0, 10)

    fun setParagraphTailSeconds(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_PARA_TAIL_SECONDS, value.coerceIn(0, 10)).apply()
    }

    fun paragraphAutoUpload(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PARA_AUTO_UPLOAD, true)

    fun setParagraphAutoUpload(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_PARA_AUTO_UPLOAD, value).apply()
    }

    /** 上传后自动点掉「确认替换」弹窗。 */
    fun paragraphConfirmReplace(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PARA_CONFIRM_REPLACE, true)

    fun setParagraphConfirmReplace(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_PARA_CONFIRM_REPLACE, value).apply()
    }


    fun paragraphAutoSubmit(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PARA_AUTO_SUBMIT, false)

    fun setParagraphAutoSubmit(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_PARA_AUTO_SUBMIT, value).apply()
    }

    // ------------------------------------------------------------ 单词跟读 · 重读与备用渠道

    /** 同一词最多尝试次数（含首读），范围 1~10，默认 3。 */
    fun wordRetryCount(context: Context): Int =
        prefs(context).getInt(KEY_WORD_RETRY_COUNT, 3).coerceIn(1, 10)

    fun setWordRetryCount(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_WORD_RETRY_COUNT, value.coerceIn(1, 10)).apply()
    }

    /** 备用语音渠道（[TtsEngine.PROVIDER_VALUES] 之一）；空字符串表示未选择。 */
    fun wordAltProvider(context: Context): String =
        prefs(context).getString(KEY_WORD_ALT_PROVIDER, "") ?: ""

    fun setWordAltProvider(context: Context, value: String) {
        prefs(context).edit().putString(KEY_WORD_ALT_PROVIDER, value).apply()
    }

    /** 从第几次尝试起改用备用渠道（2..10，含该次，默认 2；实际生效取与重读上限的较小值）。 */
    fun wordAltRetryStart(context: Context): Int =
        prefs(context).getInt(KEY_WORD_ALT_RETRY_START, 2).coerceIn(2, 10)

    fun setWordAltRetryStart(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_WORD_ALT_RETRY_START, value.coerceIn(2, 10)).apply()
    }

    /** 第 2~N 次重读时是否改用备用渠道。 */
    fun wordAltOnRetry(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WORD_ALT_ON_RETRY, false)

    fun setWordAltOnRetry(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_WORD_ALT_ON_RETRY, value).apply()
    }

    /** 上次得分低于 [wordAltLowScore] 时是否改用备用渠道。 */
    fun wordAltOnLowScore(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WORD_ALT_ON_LOW_SCORE, false)

    fun setWordAltOnLowScore(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_WORD_ALT_ON_LOW_SCORE, value).apply()
    }

    /** 低分阈值 M（低于它视为低分），范围 50~100，默认 60。 */
    fun wordAltLowScore(context: Context): Double =
        prefs(context).getFloat(KEY_WORD_ALT_LOW_SCORE, 60f).toDouble().coerceIn(50.0, 100.0)

    fun setWordAltLowScore(context: Context, value: Double) {
        prefs(context).edit().putFloat(KEY_WORD_ALT_LOW_SCORE, value.toFloat().coerceIn(50f, 100f)).apply()
    }
}
