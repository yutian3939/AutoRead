package com.autoread.audio
import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONObject
import com.autoread.core.LogBus
import com.autoread.settings.TtsSettings
/**
 * 统一的语音合成出口：按配置选择方案并输出虚拟麦需要的 48k / mono / PCM16。
 *
 * 方案优先级由调用方决定：功能内单独选了 TTS 方案就用该功能自己的字段，
 * 否则使用 [TtsSettings] 的全局配置。
 */
object TtsEngine {
    private const val TAG = "AutoRead.Tts"

    const val PROVIDER_GLOBAL = "global"

    /** 跟随语言模型：复用 /chat/completions 那套 Base URL / Key；DeepSeek 走 /tools/tts，其它走 /audio/speech。 */
    const val PROVIDER_FOLLOW = "follow"

    /** VoiceStudio 语音接口：单独的 Base URL / Key，支持随请求附带参考音频做声音克隆。 */
    const val PROVIDER_VOICE_CUSTOM = "custom"

    /** 自定义模板：由用户填写完整的 HTTP 请求模板（方法 / URL / 请求头 / 请求体）。 */
    const val PROVIDER_TEMPLATE = "tmpl"

    const val PROVIDER_AUTO = "auto"
    const val PROVIDER_BAIDU = "baidu"
    const val PROVIDER_GOOGLE = "google"
    const val PROVIDER_YOUDAO = "youdao"

    /** 与 [PROVIDER_LABELS] 一一对应。 */
    val PROVIDER_VALUES = listOf(
        PROVIDER_GLOBAL,
        PROVIDER_FOLLOW,
        PROVIDER_VOICE_CUSTOM,
        PROVIDER_TEMPLATE,
        PROVIDER_AUTO,
        PROVIDER_BAIDU,
        PROVIDER_GOOGLE,
        PROVIDER_YOUDAO
    )

    val PROVIDER_LABELS = listOf(
        "使用全局配置（默认）",
        "跟随语言模型（/audio/speech 或 DeepSeek /tools/tts）",
        "VoiceStudio 语音接口（声音克隆）",
        "自定义模板（自己写请求）",
        "自动（跟随语言模型 → 有道 → 百度 → Google）",
        "百度翻译（国内可用，免费）",
        "Google 翻译（需代理）",
        "有道发音（单词最准）"
    )

    /** 方案值 → 界面文案；未知值原样返回。 */
    fun labelOf(provider: String): String =
        PROVIDER_LABELS.getOrNull(PROVIDER_VALUES.indexOf(provider)) ?: provider

    /** 兼容旧值：早期把接口拆成 openai / api，现在统一为「跟随语言模型」。 */
    fun normalizeProvider(value: String?): String {
        val v = value?.trim().orEmpty()
        return when (v) {
            "api", "openai" -> PROVIDER_FOLLOW
            else -> v
        }
    }

    /** 克隆方式：随请求带 ref_audio + ref_text（GPT-SoVITS / fish 等兼容服务）。 */
    const val CLONE_MODE_REQUEST = "request"

    /** 克隆方式：先上传参考音频建 voice 档案，再以其 id 作为 voice（VoiceStudio）。 */
    const val CLONE_MODE_PROFILE = "profile"

    data class Config(
        val provider: String,
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val voice: String,
        val accent: Int,
        val source: String = "全局配置",
        /** 语音克隆的参考音频（本地文件路径），空表示不克隆。 */
        val cloneAudio: String = "",
        /** 参考音频对应的文字，可为空。 */
        val cloneText: String = "",
        /** 克隆方式，见 [CLONE_MODE_REQUEST] / [CLONE_MODE_PROFILE]。 */
        val cloneMode: String = CLONE_MODE_REQUEST,
        /** 服务端档案模式下已建好的 voice profile id。 */
        val cloneProfileId: String = "",
        /** 自定义模板：请求方法（GET / POST）。 */
        val tmplMethod: String = "POST",
        /** 自定义模板：URL，支持 {{text}} / {{text_url}} / {{voice}} / {{model}} / {{apiKey}}。 */
        val tmplUrl: String = "",
        /** 自定义模板：请求头，JSON 对象或每行 Key: Value。 */
        val tmplHeaders: String = "",
        /** 自定义模板：请求体（POST 时发送），同样支持占位符。 */
        val tmplBody: String = ""
    ) {
        /** 用于音频缓存文件名，区分不同方案/模型/音色/克隆样本。 */
        val cacheTag: String
            get() {
                val cloneTag = when {
                    cloneMode == CLONE_MODE_PROFILE && cloneProfileId.isNotBlank() -> "p$cloneProfileId"
                    cloneAudio.isBlank() -> "none"
                    else -> "c" + (cloneAudio.hashCode().toUInt().toString(16))
                }
                val tmplTag = if (provider == PROVIDER_TEMPLATE) {
                    "_t" + (tmplUrl.hashCode().toUInt().toString(16))
                } else ""
                val raw = "${provider}_${voice.ifBlank { "default" }}_" +
                    "${model.ifBlank { "m" }}_a${accent}_$cloneTag$tmplTag"
                return raw.replace(Regex("[^A-Za-z0-9_-]"), "_")
            }
    }

    /**
     * 合并出最终配置：provider 为空或为 [PROVIDER_GLOBAL] 时完全使用全局配置；
     * 否则以传入选中的 provider 为准，该方案未填的字段回落到全局同名字段。
     */
    fun resolve(
        context: Context,
        provider: String?,
        baseUrl: String? = null,
        apiKey: String? = null,
        model: String? = null,
        voice: String? = null
    ): Config {
        val picked = normalizeProvider(provider)
        val useGlobal = picked.isEmpty() || picked == PROVIDER_GLOBAL
        val effective = if (useGlobal) {
            normalizeProvider(TtsSettings.provider(context)).ifEmpty { PROVIDER_AUTO }
        } else {
            picked
        }
        val global = TtsSettings.configFor(context, effective)
        if (useGlobal) return global
        return global.copy(
            provider = effective,
            baseUrl = baseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: global.baseUrl,
            apiKey = apiKey?.trim()?.takeIf { it.isNotEmpty() } ?: global.apiKey,
            model = model?.trim()?.takeIf { it.isNotEmpty() } ?: global.model,
            voice = voice?.trim()?.takeIf { it.isNotEmpty() } ?: global.voice,
            source = "功能独立配置"
        )
    }

    fun synthesize(context: Context, text: String, config: Config): ShortArray? {
        val input = text.trim()
        if (input.isEmpty()) return null
        val pcm = when (config.provider) {
            PROVIDER_FOLLOW -> {
                log("TTS 方案：跟随语言模型（${config.source}）")
                apiTts(context, input, config)
            }
            PROVIDER_VOICE_CUSTOM -> {
                log("TTS 方案：VoiceStudio 语音接口（${config.source}）")
                apiTts(context, input, config)
            }
            PROVIDER_TEMPLATE -> {
                log("TTS 方案：自定义模板（${config.source}）")
                templateTts(context, input, config)
            }
            PROVIDER_BAIDU -> {
                log("TTS 方案：百度翻译（${config.source}）")
                baiduTts(input)
            }
            PROVIDER_GOOGLE -> {
                log("TTS 方案：Google 翻译（${config.source}）")
                googleTts(input)
            }
            PROVIDER_YOUDAO -> {
                log("TTS 方案：有道发音（${config.source}）")
                youdaoTts(input, config.accent)
            }
            else -> {
                log("TTS 方案：自动（${config.source}）")
                autoTts(context, input, config)
            }
        }
        return pcm?.let { normalizeVolume(it) }
    }

    /**
     * 音量归一化：合成出来的音频经常偏小（例如 Qwen3-TTS 的 RMS 只有 -22 dBFS），
     * 这里把偏小的片段抬到 -16 dBFS 左右，峰值限制在 0.98，避免削波。
     */
    private fun normalizeVolume(pcm: ShortArray): ShortArray {
        if (pcm.isEmpty()) return pcm
        var sum = 0.0
        var peak = 0
        for (s in pcm) {
            val v = s.toInt()
            sum += v.toDouble() * v
            if (kotlin.math.abs(v) > peak) peak = kotlin.math.abs(v)
        }
        if (peak == 0) return pcm
        val rms = kotlin.math.sqrt(sum / pcm.size)
        if (rms <= 0.0) return pcm
        val target = 32768.0 * Math.pow(10.0, -16.0 / 20.0)
        if (rms >= target) return pcm
        var gain = target / rms
        val maxGain = (0.98 * 32767.0) / peak
        gain = gain.coerceAtMost(maxGain).coerceAtMost(10.0)
        if (gain <= 1.01) return pcm
        val out = ShortArray(pcm.size) { i ->
            (pcm[i].toInt() * gain).toInt().coerceIn(-32768, 32767).toShort()
        }
        val beforeDb = 20 * kotlin.math.log10(rms / 32768.0)
        val afterDb = beforeDb + 20 * kotlin.math.log10(gain)
        log("音量归一化：${"%.1f".format(beforeDb)} → ${"%.1f".format(afterDb)} dBFS（x${"%.2f".format(gain)}）")
        return out
    }

    /** 单个词优先有道真人音，句子优先接口 → 百度 → Google，最后再退到有道。 */
    private fun autoTts(context: Context, text: String, config: Config): ShortArray? {
        val isWord = !text.contains(' ') && text.length <= 24
        // 没配 Base URL 就跳过接口，免得每次都白等一轮超时
        val apiFirst = if (config.baseUrl.isNotBlank()) apiTts(context, text, config) else null
        return if (isWord) {
            youdaoTts(text, config.accent)
                ?: apiFirst
                ?: baiduTts(text)
                ?: googleTts(text)
        } else {
            apiFirst
                ?: baiduTts(text)
                ?: googleTts(text)
                ?: youdaoTts(text, config.accent)
        }
    }

    /**
     * 容错：去掉尾部斜杠；只有 host:port（没有路径）时补 `/v1`；保留 query（如 `?pin=`）。
     * 这样用户填 `http://ip:3901/?pin=x` 也能正确拼成 `/v1/audio/speech?pin=x`。
     */
    fun normalizeBaseUrl(raw: String): String {
        val v = raw.trim()
        if (v.isEmpty()) return v
        val q = v.indexOf('?')
        var base = (if (q >= 0) v.substring(0, q) else v).trimEnd('/')
        val query = if (q >= 0) v.substring(q + 1) else ""
        val hostPart = base.substringAfter("://", base)
        if (!hostPart.contains('/')) base = "$base/v1"
        return if (query.isEmpty()) base else "$base?$query"
    }

    /** 允许 Base URL 自带 query（例如局域网共享的 `?pin=123456`），拼路径时保留它。 */
    fun endpoint(baseUrl: String, path: String): String {
        val raw = normalizeBaseUrl(baseUrl)
        val q = raw.indexOf('?')
        val base = (if (q >= 0) raw.substring(0, q) else raw).trimEnd('/')
        val query = if (q >= 0) raw.substring(q + 1) else ""
        val url = "$base/$path"
        return if (query.isEmpty()) url else "$url?$query"
    }

    /** 服务根地址（去掉结尾的 /v1，保留 query），用于 /health 这类根路径探测。 */
    fun rootEndpoint(baseUrl: String, path: String): String {
        val raw = normalizeBaseUrl(baseUrl)
        val q = raw.indexOf('?')
        var base = (if (q >= 0) raw.substring(0, q) else raw).trimEnd('/')
        val query = if (q >= 0) raw.substring(q + 1) else ""
        if (base.endsWith("/v1")) base = base.dropLast(3).trimEnd('/')
        val url = "$base/$path"
        return if (query.isEmpty()) url else "$url?$query"
    }

    private fun apiTts(context: Context, text: String, config: Config): ShortArray? {
        // DeepSeek 的语音接口是 /tools/tts，参数与 OpenAI 的 /audio/speech 不同，自动切换
        if (config.baseUrl.contains("deepseek", ignoreCase = true)) {
            return deepSeekTts(text, config)
        }
        if (config.baseUrl.isBlank()) {
            log("接口 TTS 未配置 Base URL，请到「模型配置」里填写")
            return null
        }
        return runCatching {
            val url = URL(endpoint(config.baseUrl, "audio/speech"))
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                // 本地 / 局域网服务通常不校验 Key，留空就不带 Authorization
                if (config.apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${config.apiKey}")
                }
            }
            val body = JSONObject()
                .put("model", config.model.ifBlank { TtsSettings.DEFAULT_TTS_MODEL })
                .put("input", text)
                .put("voice", resolveVoice(context, config))
                .put("response_format", "mp3")
            if (config.cloneMode == CLONE_MODE_REQUEST) attachClone(body, config)
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                log("tts 接口 HTTP $code：${err.take(160)}")
                if (code == 401 || code == 403) {
                    log("鉴权失败或该地址不提供语音服务：检查「VoiceStudio 语音接口」的 Base URL / Key / PIN")
                }
                return null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            decodeMp3(bytes, "tts")
        }.getOrElse {
            log("tts 请求失败：${it.message}")
            null
        }
    }

    /**
     * 自定义模板：按用户填写的「方法 / URL / 请求头 / 请求体」发请求，响应按音频解码。
     *
     * 占位符：{{text}} 原文、{{text_url}} URL 编码、{{text_base64}} Base64（UTF-8）、
     * {{voice}}、{{model}}、{{apiKey}}。
     */
    private fun templateTts(context: Context, text: String, config: Config): ShortArray? = runCatching {
        val urlText = renderTemplate(config.tmplUrl, text, config).trim()
        if (urlText.isEmpty()) {
            log("自定义模板：URL 为空")
            return null
        }
        val method = config.tmplMethod.trim().uppercase().ifEmpty { "POST" }
        val url = URL(urlText)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            // 段落朗读这类长文本，本地 TTS 首次合成要重编译，可能要几分钟
            readTimeout = 240000
            requestMethod = method
        }
        val headers = parseHeaders(config.tmplHeaders)
        headers.forEach { (k, v) -> conn.setRequestProperty(k, renderTemplate(v, text, config)) }
        if (headers.keys.none { it.equals("Content-Type", true) }) {
            conn.setRequestProperty("Content-Type", "application/json")
        }
        if (config.apiKey.isNotBlank() && headers.keys.none { it.equals("Authorization", true) }) {
            conn.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
        }
        val rawBody = renderTemplate(config.tmplBody, text, config)
        val body = if (rawBody.trimStart().startsWith("{") || rawBody.trimStart().startsWith("[")) {
            // 用户常直接粘贴 Windows 路径（D:\ai\...），JSON 里 \a 这种是非法转义，会导致 422，这里自动补成 \\
            val fixed = repairJsonEscapes(rawBody)
            if (fixed != rawBody) log("自定义模板：请求体里的反斜杠已自动转义（JSON）")
            fixed
        } else rawBody
        if (method != "GET" && body.isNotEmpty()) {
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toByteArray()) }
        }
        log("自定义模板：$method $urlText（请求体 ${body.length} 字符）")
        val code = conn.responseCode
        if (code !in 200..299) {
            val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
            log("自定义模板 HTTP $code：${err.take(200)}")
            return null
        }
        val bytes = conn.inputStream.use { it.readBytes() }
        if (bytes.isEmpty()) {
            log("自定义模板：响应为空")
            return null
        }
        val isJson = bytes.size > 1 && bytes[0].toInt() == 0x7B // "{"
        if (isJson) {
            log("自定义模板：响应是 JSON，不是音频：${String(bytes).take(160)}")
            return null
        }
        log("自定义模板：收到音频 ${bytes.size} 字节")
        decodeMp3(bytes, "tmpl")
    }.getOrElse {
        log("自定义模板请求失败：${it.message}")
        null
    }

    /**
     * 修复 JSON 里的非法转义：只保留 \" \\ \/ \b \f \n \r \t \uXXXX，
     * 其它（如 Windows 路径 D:\ai 的 \a）补成双反斜杠。合法 JSON 原样返回。
     */
    private fun repairJsonEscapes(s: String): String {
        val sb = StringBuilder(s.length + 16)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\' || i + 1 >= s.length) {
                sb.append(c)
                i++
                continue
            }
            val next = s[i + 1]
            when {
                next in "\"\\/bfnrt" -> {
                    sb.append(c).append(next)
                    i += 2
                }
                next == 'u' && i + 5 < s.length &&
                    s.substring(i + 2, i + 6).all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' } -> {
                    sb.append(s, i, i + 6)
                    i += 6
                }
                else -> {
                    sb.append("\\\\")
                    i++
                }
            }
        }
        return sb.toString()
    }

    private fun renderTemplate(template: String, text: String, config: Config): String =
        template
            .replace("{{text_url}}", java.net.URLEncoder.encode(text, "UTF-8"))
            .replace("{{text_base64}}", android.util.Base64.encodeToString(text.toByteArray(), android.util.Base64.NO_WRAP))
            .replace("{{text}}", text)
            .replace("{{voice}}", config.voice)
            .replace("{{model}}", config.model)
            .replace("{{apiKey}}", config.apiKey)

    /** 请求头：优先按 JSON 对象解析，失败则按每行 Key: Value。 */
    private fun parseHeaders(raw: String): Map<String, String> {
        val s = raw.trim()
        if (s.isEmpty()) return emptyMap()
        runCatching {
            val obj = JSONObject(s)
            val out = LinkedHashMap<String, String>()
            obj.keys().forEach { k -> out[k] = obj.optString(k) }
            return out
        }
        val out = LinkedHashMap<String, String>()
        s.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            val i = line.indexOf(':')
            if (i > 0) out[line.substring(0, i).trim()] = line.substring(i + 1).trim()
        }
        return out
    }

    private val DEEPSEEK_VOICES = setOf("stella", "tide")

    /**
     * DeepSeek 语音合成：POST {base}/tools/tts，返回 24kHz / 16bit / 单声道 PCM。
     * 文档：https://api-docs.deepseek.com/zh-cn/guides/tts
     */
    private fun deepSeekTts(text: String, config: Config): ShortArray? = runCatching {
        val voice = config.voice.trim().lowercase().takeIf { it in DEEPSEEK_VOICES } ?: "stella"
        if (voice != config.voice.trim().lowercase()) {
            log("DeepSeek TTS：音色 \"${config.voice}\" 不可用，改用 $voice")
        }
        val url = URL(endpoint(config.baseUrl, "tools/tts"))
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 60000
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (config.apiKey.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${config.apiKey}")
            }
        }
        val body = JSONObject()
            .put("text", text)
            .put("voice_id", voice)
            .put("format", "pcm")
            .put("filter_markdown", true)
            .toString()
        conn.outputStream.use { it.write(body.toByteArray()) }
        val code = conn.responseCode
        if (code !in 200..299) {
            val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
            log("DeepSeek TTS HTTP $code：${err.take(160)}")
            return null
        }
        val bytes = conn.inputStream.use { it.readBytes() }
        if (bytes.size < 2) {
            log("DeepSeek TTS 返回空音频")
            return null
        }
        log("DeepSeek TTS：${bytes.size} 字节 PCM（24kHz），音色 $voice")
        val pcm24k = ShortArray(bytes.size / 2) { i ->
            ((bytes[2 * i].toInt() and 0xFF) or (bytes[2 * i + 1].toInt() shl 8)).toShort()
        }
        resample24kTo48k(pcm24k)
    }.getOrElse {
        log("DeepSeek TTS 请求失败：${it.message}")
        null
    }

    /** 24kHz → 48kHz 线性插值（DeepSeek TTS 固定 24k）。 */
    private fun resample24kTo48k(src: ShortArray): ShortArray {
        val out = ShortArray(src.size * 2)
        for (i in src.indices) {
            val a = src[i].toInt()
            val b = if (i + 1 < src.size) src[i + 1].toInt() else a
            out[2 * i] = a.toShort()
            out[2 * i + 1] = ((a + b) / 2).toShort()
        }
        return out
    }

    /** 语音克隆：把参考音频以 base64 放进 ref_audio，参考文本放 ref_text。 */
    private fun attachClone(body: JSONObject, config: Config) {
        if (config.cloneAudio.isBlank()) return
        val file = File(config.cloneAudio)
        if (!file.exists() || file.length() == 0L) {
            log("克隆参考音频不存在：${config.cloneAudio}")
            return
        }
        val bytes = runCatching { file.readBytes() }.getOrElse {
            log("读取克隆参考音频失败：${it.message}")
            return
        }
        body.put("ref_audio", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
        if (config.cloneText.isNotBlank()) body.put("ref_text", config.cloneText.trim())
        log("克隆参考音频：${file.name}（${bytes.size} 字节），参考文本 ${config.cloneText.length} 字")
    }

    /** profile 模式：用已建档案的 id 当 voice；还没有就先上传参考音频建档。 */
    private fun resolveVoice(context: Context, config: Config): String {
        if (config.cloneMode != CLONE_MODE_PROFILE || config.cloneAudio.isBlank()) {
            return config.voice
        }
        val saved = config.cloneProfileId.ifBlank { TtsSettings.cloneProfileId(context) }
        if (saved.isNotBlank()) return saved
        return createCloneProfile(context, config) ?: config.voice
    }

    /**
     * 上传参考音频创建 voice 档案（VoiceStudio: POST /profiles，multipart）。
     * 成功后把 id 存进设置，后续合成直接拿它当 voice。
     */
    fun createCloneProfile(context: Context, config: Config): String? {
        val file = File(config.cloneAudio)
        if (!file.exists()) {
            log("建档失败：参考音频不存在")
            return null
        }
        if (config.baseUrl.isBlank()) {
            log("建档失败：未配置 Base URL")
            return null
        }
        return runCatching {
            val boundary = "----autoread${System.currentTimeMillis()}"
            val conn = (URL(rootEndpoint(config.baseUrl, "profiles"))
                .openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 300000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                if (config.apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${config.apiKey}")
                }
            }
            conn.outputStream.use { out ->
                fun field(name: String, value: String) {
                    out.write("--$boundary\r\n".toByteArray())
                    out.write("Content-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray())
                    out.write("$value\r\n".toByteArray())
                }
                field("name", "autoread-${System.currentTimeMillis()}")
                field("kind", "clone")
                if (config.cloneText.isNotBlank()) field("ref_text", config.cloneText)
                out.write("--$boundary\r\n".toByteArray())
                out.write(
                    ("Content-Disposition: form-data; name=\"ref_audio\"; " +
                        "filename=\"${file.name}\"\r\n").toByteArray()
                )
                out.write("Content-Type: application/octet-stream\r\n\r\n".toByteArray())
                out.write(file.readBytes())
                out.write("\r\n--$boundary--\r\n".toByteArray())
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                log("建档 HTTP $code：${text.take(160)}")
                return null
            }
            val id = JSONObject(text).optString("id")
            if (id.isBlank()) {
                log("建档返回里没有 id：${text.take(120)}")
                return null
            }
            TtsSettings.setCloneProfileId(context, id)
            log("克隆档案已创建：$id")
            id
        }.getOrElse {
            log("建档失败：${it.message}")
            null
        }
    }

    /** 删除已建的 voice 档案（DELETE /profiles/{id}），404 视为已不存在。 */
    fun deleteCloneProfile(baseUrl: String, apiKey: String, id: String): Boolean = runCatching {
        val conn = (URL(rootEndpoint(baseUrl, "profiles/$id"))
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 20000
            requestMethod = "DELETE"
            if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
        }
        val code = conn.responseCode
        if (code in 200..299 || code == 404) {
            log("已删除档案 $id（HTTP $code）")
            true
        } else {
            val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            log("删除档案 HTTP $code：${err.take(120)}")
            false
        }
    }.getOrElse {
        log("删除档案失败：${it.message}")
        false
    }

    /**
     * 参考音频自动转写：POST /v1/audio/transcriptions（multipart，model=whisper-1）。
     */
    fun transcribe(audioFile: File, config: Config): String? {
        if (config.baseUrl.isBlank()) {
            log("转写失败：未配置 Base URL")
            return null
        }
        return runCatching {
            val boundary = "----autoread${System.currentTimeMillis()}"
            val url = URL(endpoint(config.baseUrl, "audio/transcriptions"))
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 120000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                if (config.apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${config.apiKey}")
                }
            }
            val modelField = config.model.ifBlank { "whisper-1" }
            conn.outputStream.use { out ->
                fun part(text: String) = out.write(text.toByteArray())
                part("--$boundary\r\n")
                part("Content-Disposition: form-data; name=\"model\"\r\n\r\n")
                part("$modelField\r\n")
                part("--$boundary\r\n")
                part("Content-Disposition: form-data; name=\"file\"; filename=\"${audioFile.name}\"\r\n")
                part("Content-Type: application/octet-stream\r\n\r\n")
                out.write(audioFile.readBytes())
                part("\r\n--$boundary--\r\n")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                log("转写 HTTP $code：${text.take(160)}")
                return null
            }
            val result = JSONObject(text).optString("text").trim()
            if (result.isEmpty()) {
                log("转写返回为空")
                null
            } else {
                log("参考文本识别完成：${result.take(40)}…")
                result
            }
        }.getOrElse {
            log("转写失败：${it.message}")
            null
        }
    }

    private fun baiduTts(text: String): ShortArray? = synthesizeByChunks(text, "btts") { chunk ->
        val q = URLEncoder.encode(chunk, "UTF-8")
        "https://fanyi.baidu.com/gettts?lan=en&text=$q&spd=3&source=web"
    }

    private fun googleTts(text: String): ShortArray? = synthesizeByChunks(text, "gtts") { chunk ->
        val q = URLEncoder.encode(chunk, "UTF-8")
        "https://translate.google.com/translate_tts?ie=UTF-8&q=$q&tl=en&client=tw-ob"
    }

    private fun youdaoTts(text: String, accent: Int): ShortArray? = synthesizeByChunks(text, "ytts") { chunk ->
        val q = URLEncoder.encode(chunk, "UTF-8")
        "https://dict.youdao.com/dictvoice?audio=$q&type=$accent"
    }

    /** 免费 GET 接口：按句切分后逐段下载、解码再拼接。 */
    private fun synthesizeByChunks(
        text: String,
        prefix: String,
        urlOf: (String) -> String
    ): ShortArray? = runCatching {
        val parts = ArrayList<ShortArray>()
        for (chunk in splitForTts(text)) {
            val conn = (URL(urlOf(chunk)).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 20000
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                log("$prefix HTTP $code")
                return null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            parts.add(decodeMp3(bytes, prefix))
        }
        if (parts.isEmpty()) return null
        val total = parts.sumOf { it.size }
        val out = ShortArray(total)
        var pos = 0
        for (part in parts) {
            System.arraycopy(part, 0, out, pos, part.size)
            pos += part.size
        }
        out
    }.getOrElse {
        log("$prefix 合成失败：${it.message}")
        null
    }

    private fun decodeMp3(bytes: ByteArray, prefix: String): ShortArray {
        val file = File(System.getProperty("java.io.tmpdir"), "${prefix}_${System.currentTimeMillis()}.mp3")
        file.writeBytes(bytes)
        val pcm = WordAudio.decodeFileToPcm48k(file)
        runCatching { file.delete() }
        return pcm
    }

    private fun splitForTts(text: String): List<String> {
        val sentences = text.split(Regex("""(?<=[.!?])\s+"""))
        val chunks = ArrayList<String>()
        val sb = StringBuilder()
        for (sentence in sentences) {
            if (sb.isNotEmpty() && sb.length + sentence.length > 150) {
                chunks.add(sb.toString())
                sb.setLength(0)
            }
            if (sentence.length > 150) {
                chunks.add(sentence.take(150))
            } else {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(sentence)
            }
        }
        if (sb.isNotEmpty()) chunks.add(sb.toString())
        return if (chunks.isEmpty()) listOf(text.take(150)) else chunks
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        LogBus.emit(msg)
    }
}
