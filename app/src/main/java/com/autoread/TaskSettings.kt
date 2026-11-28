package com.autoread

import android.content.Context

/** 每个流程的持久化设置（目前只有单词跟读用）。 */
object TaskSettings {
    private const val PREFS = "autoread_task_settings"
    private const val KEY_MIN_SCORE = "min_score"
    private const val KEY_REVIEW = "review_after_complete"
    private const val KEY_AUTO_SUBMIT = "auto_submit"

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
}
