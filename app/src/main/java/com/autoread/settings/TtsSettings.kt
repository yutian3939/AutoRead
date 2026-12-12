package com.autoread.settings
import android.content.Context
import com.autoread.audio.TtsEngine
/**
 * 全局模型配置：
 * - 语言模型（对话 /chat/completions）：Base URL、API Key、对话模型
 * - 语音模型（TTS）：方案（默认「跟随语言模型」，即复用同一套 Base URL / Key）+ 语音模型、音色、克隆
 *
 * 各功能页里留空即跟随这里，填了才以功能自己的为准。
 */
object TtsSettings {
    private const val PREFS = "autoread_tts_global"
    private const val KEY_PROVIDER = "provider"
    private const val KEY_ACCENT = "accent"

    private const val KEY_LLM_BASE_URL = "llm_base_url"
    private const val KEY_LLM_API_KEY = "llm_api_key"
    private const val KEY_LLM_CHAT_MODEL = "llm_chat_model"
    private const val KEY_LLM_TEMPERATURE = "llm_temperature"
    private const val KEY_LLM_MAX_TOKENS = "llm_max_tokens"
    private const val KEY_LLM_THINKING = "llm_thinking"
    private const val KEY_LLM_REASONING_EFFORT = "llm_reasoning_effort"

    private const val KEY_TTS_MODEL = "tts_model"
    private const val KEY_TTS_VOICE = "tts_voice"

    private const val KEY_VOICE_CUSTOM_BASE_URL = "voice_custom_base_url"
    private const val KEY_TMPL_METHOD = "tmpl_method"
    private const val KEY_TMPL_URL = "tmpl_url"
    private const val KEY_TMPL_HEADERS = "tmpl_headers"
    private const val KEY_TMPL_BODY = "tmpl_body"
    private const val KEY_VOICE_CUSTOM_API_KEY = "voice_custom_api_key"
    private const val KEY_VOICE_CUSTOM_MODEL = "voice_custom_model"
    private const val KEY_VOICE_CUSTOM_VOICE = "voice_custom_voice"
    private const val KEY_CLONE_MODE = "clone_mode"
    private const val KEY_CLONE_PROFILE_ID = "clone_profile_id"

    private const val KEY_CLONE_ENABLED = "clone_enabled"
    private const val KEY_CLONE_AUDIO = "clone_audio"
    private const val KEY_CLONE_TEXT = "clone_text"

    // 早期版本把 OpenAI 与通用接口分成两套，这里做一次读取回退，避免旧值丢失
    private const val LEGACY_CUSTOM_BASE_URL = "custom_base_url"
    private const val LEGACY_CUSTOM_API_KEY = "custom_api_key"
    private const val LEGACY_CUSTOM_CHAT_MODEL = "custom_chat_model"
    private const val LEGACY_CUSTOM_MODEL = "custom_model"
    private const val LEGACY_CUSTOM_VOICE = "custom_voice"
    private const val LEGACY_OPENAI_BASE_URL = "openai_base_url"
    private const val LEGACY_OPENAI_API_KEY = "openai_api_key"
    private const val LEGACY_OPENAI_CHAT_MODEL = "openai_chat_model"
    private const val LEGACY_OPENAI_MODEL = "openai_model"
    private const val LEGACY_OPENAI_VOICE = "openai_voice"

    const val DEFAULT_BASE_URL = "https://api.deepseek.com/v1"
    const val DEFAULT_CHAT_MODEL = "deepseek-flash"
    /** 旧版本可能存下来的默认模型：gpt-4o-mini 是更早的默认，deepseek-chat 已下线。 */
    private val LEGACY_CHAT_MODELS = setOf("gpt-4o-mini", "deepseek-chat")

    const val DEFAULT_TEMPERATURE = 0.7f
    const val DEFAULT_REASONING_EFFORT = "low"
    val REASONING_EFFORTS = listOf("low", "high", "max")
    const val DEFAULT_TTS_MODEL = "tts-1"
    const val DEFAULT_VOICE = "alloy"
    const val ACCENT_US = 2
    const val ACCENT_UK = 1

    /** 对话模型配置：Base URL / Key 与语音共用。 */
    data class ChatConfig(val baseUrl: String, val apiKey: String, val model: String, val source: String)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 新键写过（哪怕写空）就以新键为准，只有从未写过时才回退到旧键。 */
    private fun ownOrLegacy(context: Context, key: String, vararg legacyKeys: String): String {
        val p = prefs(context)
        if (p.contains(key)) return p.getString(key, "").orEmpty()
        for (legacy in legacyKeys) {
            val value = p.getString(legacy, null)
            if (!value.isNullOrBlank()) return value
        }
        return ""
    }

    fun provider(context: Context): String =
        prefs(context).getString(KEY_PROVIDER, TtsEngine.PROVIDER_AUTO)
            ?: TtsEngine.PROVIDER_AUTO

    fun setProvider(context: Context, value: String) {
        prefs(context).edit().putString(KEY_PROVIDER, value).apply()
    }

    fun accent(context: Context): Int = prefs(context).getInt(KEY_ACCENT, ACCENT_US)

    fun setAccent(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_ACCENT, value).apply()
    }

    // ------------------------------------------------------------ 语言模型

    fun llmBaseUrl(context: Context): String = TtsEngine.normalizeBaseUrl(
        ownOrLegacy(
            context,
            KEY_LLM_BASE_URL,
            LEGACY_CUSTOM_BASE_URL,
            LEGACY_OPENAI_BASE_URL
        )
    ).ifEmpty { DEFAULT_BASE_URL }

    fun setLlmBaseUrl(context: Context, value: String) {
        prefs(context).edit().putString(KEY_LLM_BASE_URL, TtsEngine.normalizeBaseUrl(value)).apply()
    }

    fun llmApiKey(context: Context): String = ownOrLegacy(
        context,
        KEY_LLM_API_KEY,
        LEGACY_CUSTOM_API_KEY,
        LEGACY_OPENAI_API_KEY
    )

    fun setLlmApiKey(context: Context, value: String) {
        prefs(context).edit().putString(KEY_LLM_API_KEY, value).apply()
    }

    fun llmChatModel(context: Context): String {
        val stored = ownOrLegacy(
            context,
            KEY_LLM_CHAT_MODEL,
            LEGACY_CUSTOM_CHAT_MODEL,
            LEGACY_OPENAI_CHAT_MODEL
        )
        if (stored.isEmpty()) return DEFAULT_CHAT_MODEL
        // 旧版本把默认值 gpt-4o-mini 存进了配置；没自定义 Base URL 时跟随新的默认模型
        val baseStored = ownOrLegacy(
            context,
            KEY_LLM_BASE_URL,
            LEGACY_CUSTOM_BASE_URL,
            LEGACY_OPENAI_BASE_URL
        )
        val onDefaultBase = baseStored.isEmpty() ||
            TtsEngine.normalizeBaseUrl(baseStored) == DEFAULT_BASE_URL
        if (stored in LEGACY_CHAT_MODELS && onDefaultBase) {
            return DEFAULT_CHAT_MODEL
        }
        return stored
    }

    fun setLlmChatModel(context: Context, value: String) {
        prefs(context).edit().putString(KEY_LLM_CHAT_MODEL, value).apply()
    }

    // ------------------------------------------------------------ 自定义模板

    fun tmplMethod(context: Context): String =
        prefs(context).getString(KEY_TMPL_METHOD, "POST") ?: "POST"

    fun setTmplMethod(context: Context, value: String) {
        prefs(context).edit().putString(KEY_TMPL_METHOD, value).apply()
    }

    fun tmplUrl(context: Context): String =
        prefs(context).getString(KEY_TMPL_URL, "") ?: ""

    fun setTmplUrl(context: Context, value: String) {
        prefs(context).edit().putString(KEY_TMPL_URL, value).apply()
    }

    fun tmplHeaders(context: Context): String =
        prefs(context).getString(KEY_TMPL_HEADERS, "") ?: ""

    fun setTmplHeaders(context: Context, value: String) {
        prefs(context).edit().putString(KEY_TMPL_HEADERS, value).apply()
    }

    fun tmplBody(context: Context): String =
        prefs(context).getString(KEY_TMPL_BODY, "") ?: ""

    fun setTmplBody(context: Context, value: String) {
        prefs(context).edit().putString(KEY_TMPL_BODY, value).apply()
    }

    // ------------------------------------------------------------ 生成参数

    fun llmTemperature(context: Context): Float =
        prefs(context).getFloat(KEY_LLM_TEMPERATURE, DEFAULT_TEMPERATURE)

    fun setLlmTemperature(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_LLM_TEMPERATURE, value.coerceIn(0f, 2f)).apply()
    }

    /** 0 表示不传，交给服务端默认。 */
    fun llmMaxTokens(context: Context): Int =
        prefs(context).getInt(KEY_LLM_MAX_TOKENS, 0)

    fun setLlmMaxTokens(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_LLM_MAX_TOKENS, value.coerceAtLeast(0)).apply()
    }

    fun llmThinking(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LLM_THINKING, true)

    fun setLlmThinking(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_LLM_THINKING, value).apply()
    }

    fun llmReasoningEffort(context: Context): String {
        val v = prefs(context).getString(KEY_LLM_REASONING_EFFORT, DEFAULT_REASONING_EFFORT)
        return if (v in REASONING_EFFORTS) v!! else DEFAULT_REASONING_EFFORT
    }

    fun setLlmReasoningEffort(context: Context, value: String) {
        prefs(context).edit().putString(KEY_LLM_REASONING_EFFORT, value).apply()
    }

    // ------------------------------------------------------------ 语音模型

    fun ttsModel(context: Context): String = ownOrLegacy(
        context,
        KEY_TTS_MODEL,
        LEGACY_CUSTOM_MODEL,
        LEGACY_OPENAI_MODEL
    ).ifEmpty { DEFAULT_TTS_MODEL }

    fun setTtsModel(context: Context, value: String) {
        prefs(context).edit().putString(KEY_TTS_MODEL, value).apply()
    }

    fun ttsVoice(context: Context): String = ownOrLegacy(
        context,
        KEY_TTS_VOICE,
        LEGACY_CUSTOM_VOICE,
        LEGACY_OPENAI_VOICE
    ).ifEmpty { DEFAULT_VOICE }

    fun setTtsVoice(context: Context, value: String) {
        prefs(context).edit().putString(KEY_TTS_VOICE, value).apply()
    }

    // ------------------------------------------------------------ VoiceStudio 语音接口（含克隆）

    /** VoiceStudio 语音接口完全独立，不会复用语言模型的地址；留空表示未配置。 */
    fun voiceCustomBaseUrl(context: Context): String = TtsEngine.normalizeBaseUrl(
        ownOrLegacy(context, KEY_VOICE_CUSTOM_BASE_URL, LEGACY_CUSTOM_BASE_URL)
    )

    fun setVoiceCustomBaseUrl(context: Context, value: String) {
        prefs(context).edit()
            .putString(KEY_VOICE_CUSTOM_BASE_URL, TtsEngine.normalizeBaseUrl(value)).apply()
    }

    /** 同样独立，不会复用语言模型的 Key。 */
    fun voiceCustomApiKey(context: Context): String =
        ownOrLegacy(context, KEY_VOICE_CUSTOM_API_KEY, LEGACY_CUSTOM_API_KEY)

    fun setVoiceCustomApiKey(context: Context, value: String) {
        prefs(context).edit().putString(KEY_VOICE_CUSTOM_API_KEY, value).apply()
    }

    fun voiceCustomModel(context: Context): String = ownOrLegacy(
        context,
        KEY_VOICE_CUSTOM_MODEL,
        LEGACY_CUSTOM_MODEL
    ).ifEmpty { DEFAULT_TTS_MODEL }

    fun setVoiceCustomModel(context: Context, value: String) {
        prefs(context).edit().putString(KEY_VOICE_CUSTOM_MODEL, value).apply()
    }

    fun voiceCustomVoice(context: Context): String = ownOrLegacy(
        context,
        KEY_VOICE_CUSTOM_VOICE,
        LEGACY_CUSTOM_VOICE
    ).ifEmpty { DEFAULT_VOICE }

    fun setVoiceCustomVoice(context: Context, value: String) {
        prefs(context).edit().putString(KEY_VOICE_CUSTOM_VOICE, value).apply()
    }

    /** 克隆方式：profile（先上传建档再用 id，VoiceStudio 用这条）或 request（随请求带 ref_audio）。 */
    fun cloneMode(context: Context): String =
        prefs(context).getString(KEY_CLONE_MODE, TtsEngine.CLONE_MODE_PROFILE)
            ?: TtsEngine.CLONE_MODE_PROFILE

    fun setCloneMode(context: Context, value: String) {
        prefs(context).edit().putString(KEY_CLONE_MODE, value).apply()
    }

    fun cloneProfileId(context: Context): String =
        prefs(context).getString(KEY_CLONE_PROFILE_ID, "") ?: ""

    fun setCloneProfileId(context: Context, value: String) {
        prefs(context).edit().putString(KEY_CLONE_PROFILE_ID, value).apply()
    }

    // ------------------------------------------------------------ 语音克隆

    fun cloneEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CLONE_ENABLED, false)

    fun setCloneEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_CLONE_ENABLED, value).apply()
    }

    fun cloneAudioPath(context: Context): String =
        prefs(context).getString(KEY_CLONE_AUDIO, "") ?: ""

    fun setCloneAudioPath(context: Context, value: String) {
        prefs(context).edit().putString(KEY_CLONE_AUDIO, value).apply()
    }

    fun cloneText(context: Context): String =
        prefs(context).getString(KEY_CLONE_TEXT, "") ?: ""

    fun setCloneText(context: Context, value: String) {
        prefs(context).edit().putString(KEY_CLONE_TEXT, value).apply()
    }

    fun cloneAudioFile(context: Context): java.io.File? {
        val path = cloneAudioPath(context)
        if (path.isBlank()) return null
        val file = java.io.File(path)
        return if (file.exists() && file.length() > 0) file else null
    }

    // ------------------------------------------------------------ 解析

    /** 取某个 TTS 方案的全局字段；「跟随语言模型」复用语言模型的 Base URL / Key。 */
    fun configFor(context: Context, provider: String): TtsEngine.Config {
        val accent = accent(context)
        val cloneAudio = if (cloneEnabled(context)) cloneAudioPath(context) else ""
        val cloneText = cloneText(context)
        val baseUrl = llmBaseUrl(context)
        val apiKey = llmApiKey(context)
        val model = ttsModel(context)
        val voice = ttsVoice(context)
        return when (provider) {
            TtsEngine.PROVIDER_FOLLOW, TtsEngine.PROVIDER_AUTO -> TtsEngine.Config(
                provider = provider,
                baseUrl = baseUrl,
                apiKey = apiKey,
                model = model,
                voice = voice,
                accent = accent
            )
            TtsEngine.PROVIDER_TEMPLATE -> TtsEngine.Config(
                provider = provider,
                baseUrl = "",
                apiKey = "",
                model = model,
                voice = voice,
                accent = accent,
                tmplMethod = tmplMethod(context),
                tmplUrl = tmplUrl(context),
                tmplHeaders = tmplHeaders(context),
                tmplBody = tmplBody(context)
            )
            // VoiceStudio 语音接口支持声音克隆
            TtsEngine.PROVIDER_VOICE_CUSTOM -> TtsEngine.Config(
                provider = provider,
                baseUrl = voiceCustomBaseUrl(context),
                apiKey = voiceCustomApiKey(context),
                model = voiceCustomModel(context),
                voice = voiceCustomVoice(context),
                accent = accent,
                cloneAudio = cloneAudio,
                cloneText = cloneText,
                cloneMode = cloneMode(context),
                cloneProfileId = cloneProfileId(context)
            )
            else -> TtsEngine.Config(
                provider = provider,
                baseUrl = "",
                apiKey = "",
                model = "",
                voice = "",
                accent = accent
            )
        }
    }

    /**
     * 对话模型配置：默认用全局语言模型字段，
     * 功能页里填了值就用功能自己的，留空回落到全局。
     */
    fun chatConfigFor(
        context: Context,
        overrideBaseUrl: String?,
        overrideApiKey: String?,
        overrideModel: String?
    ): ChatConfig {
        val globalBase = llmBaseUrl(context)
        val globalKey = llmApiKey(context)
        val globalModel = llmChatModel(context)

        val base = overrideBaseUrl?.trim().orEmpty()
        val key = overrideApiKey?.trim().orEmpty()
        val model = overrideModel?.trim().orEmpty()
        val independent = base.isNotEmpty() || key.isNotEmpty() || model.isNotEmpty()
        return ChatConfig(
            baseUrl = base.ifEmpty { globalBase },
            apiKey = key.ifEmpty { globalKey },
            model = model.ifEmpty { globalModel },
            source = if (independent) "功能独立配置" else "全局配置"
        )
    }
}
