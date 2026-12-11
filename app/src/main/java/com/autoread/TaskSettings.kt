package com.autoread

import android.content.Context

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
    private const val KEY_WORD_FALLBACK_ENABLED = "word_fallback_enabled"
    private const val KEY_WORD_FALLBACK_SCORE = "word_fallback_score"
    private const val KEY_WORD_FALLBACK_PROVIDER = "word_fallback_provider"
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

    /**
     * 兜底语音：某个词评分低于 [wordFallbackScore] 时，临时改用 [wordFallbackProvider]
     * 渠道重新合成发音重读；下一个词仍用默认渠道。
     */
    fun wordFallbackEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WORD_FALLBACK_ENABLED, false)

    fun setWordFallbackEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_WORD_FALLBACK_ENABLED, value).apply()
    }

    fun wordFallbackScore(context: Context): Double =
        prefs(context).getFloat(KEY_WORD_FALLBACK_SCORE, 50f).toDouble()

    fun setWordFallbackScore(context: Context, value: Double) {
        prefs(context).edit().putFloat(KEY_WORD_FALLBACK_SCORE, value.toFloat()).apply()
    }

    /** 兜底语音渠道；[TtsEngine.PROVIDER_GLOBAL] 表示没选具体渠道，兜底不生效。 */
    fun wordFallbackProvider(context: Context): String =
        prefs(context).getString(KEY_WORD_FALLBACK_PROVIDER, TtsEngine.PROVIDER_GLOBAL)
            ?: TtsEngine.PROVIDER_GLOBAL

    fun setWordFallbackProvider(context: Context, value: String) {
        prefs(context).edit().putString(KEY_WORD_FALLBACK_PROVIDER, value).apply()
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
}
