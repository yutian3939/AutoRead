package com.autoread

import android.content.Context

// ==== REFACTOR 计划标记（分支 dlx_dev_dev，完整说明见根目录 REFACTOR_PLAN.md）====
// FIXME(FIX-10) 类名是通用的 TaskSettings，实际只服务单词跟读（与 DialogueSettings 并存两套 auto_submit key）
//   → 改名 WordTaskSettings，或按 taskId 分区统一
// TODO(REF-9) getter/setter 样板（每组三行）→ SharedPrefs.kt 的 by stringPref/floatPref/boolPref 委托
// ==== 标记结束 ====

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
