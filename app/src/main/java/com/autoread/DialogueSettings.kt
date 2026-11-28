package com.autoread

import android.content.Context

// TODO(REF-9) 本文件 92 行里约 55 行是 getter/setter 样板（9 组），新增配置项要写三处
//   → SharedPrefs.kt 的 by stringPref/floatPref/intPref/boolPref 委托
// 完整说明见根目录 REFACTOR_PLAN.md

/** 情景对话流程的设置（OpenAI 兼容接口）。 */
object DialogueSettings {
    private const val PREFS = "autoread_dialogue"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_MODEL = "model"
    private const val KEY_PROMPT = "prompt"
    private const val KEY_ROUNDS = "rounds"
    private const val KEY_TTS_MODEL = "tts_model"
    private const val KEY_VOICE = "voice"
    private const val KEY_TTS_PROVIDER = "tts_provider"
    private const val KEY_AUTO_SUBMIT = "auto_submit"

    const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
    const val DEFAULT_MODEL = "gpt-4o-mini"
    const val DEFAULT_PROMPT =
        "你是一个英语口语对话助手。页面给出了情景说明和对方的最后一句英文，" +
            "请用自然口语化的英文回复一句（1-3 句），只输出英文回复本身，不要解释、不要加引号。"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun baseUrl(context: Context): String =
        prefs(context).getString(KEY_BASE_URL, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL

    fun setBaseUrl(context: Context, value: String) {
        prefs(context).edit().putString(KEY_BASE_URL, value).apply()
    }

    fun apiKey(context: Context): String =
        prefs(context).getString(KEY_API_KEY, "") ?: ""

    fun setApiKey(context: Context, value: String) {
        prefs(context).edit().putString(KEY_API_KEY, value).apply()
    }

    fun model(context: Context): String =
        prefs(context).getString(KEY_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL

    fun setModel(context: Context, value: String) {
        prefs(context).edit().putString(KEY_MODEL, value).apply()
    }

    fun prompt(context: Context): String =
        prefs(context).getString(KEY_PROMPT, DEFAULT_PROMPT) ?: DEFAULT_PROMPT

    fun setPrompt(context: Context, value: String) {
        prefs(context).edit().putString(KEY_PROMPT, value).apply()
    }

    fun rounds(context: Context): Int = prefs(context).getInt(KEY_ROUNDS, 3)

    fun setRounds(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_ROUNDS, value).apply()
    }

    fun ttsModel(context: Context): String =
        prefs(context).getString(KEY_TTS_MODEL, "tts-1") ?: "tts-1"

    fun setTtsModel(context: Context, value: String) {
        prefs(context).edit().putString(KEY_TTS_MODEL, value).apply()
    }

    fun autoSubmit(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_SUBMIT, false)

    fun setAutoSubmit(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SUBMIT, value).apply()
    }

    fun ttsProvider(context: Context): String =
        prefs(context).getString(KEY_TTS_PROVIDER, "auto") ?: "auto"

    fun setTtsProvider(context: Context, value: String) {
        prefs(context).edit().putString(KEY_TTS_PROVIDER, value).apply()
    }

    fun voice(context: Context): String =
        prefs(context).getString(KEY_VOICE, "alloy") ?: "alloy"

    fun setVoice(context: Context, value: String) {
        prefs(context).edit().putString(KEY_VOICE, value).apply()
    }
}
