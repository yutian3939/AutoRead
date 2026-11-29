package com.autoread

import android.content.Context

/** 每个流程的持久化设置（目前只有单词跟读用）。 */
object TaskSettings {
    private const val PREFS = "autoread_task_settings"
    private const val KEY_MIN_SCORE = "min_score"
    private const val KEY_REVIEW = "review_after_complete"
    private const val KEY_AUTO_SUBMIT = "auto_submit"
    private const val KEY_WORD_TTS_PROVIDER = "word_tts_provider"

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

    /** 单词跟读的 TTS 方案；默认 [TtsEngine.PROVIDER_GLOBAL] 表示跟随全局配置。 */
    fun wordTtsProvider(context: Context): String =
        prefs(context).getString(KEY_WORD_TTS_PROVIDER, TtsEngine.PROVIDER_GLOBAL)
            ?: TtsEngine.PROVIDER_GLOBAL

    fun setWordTtsProvider(context: Context, value: String) {
        prefs(context).edit().putString(KEY_WORD_TTS_PROVIDER, value).apply()
    }
}
