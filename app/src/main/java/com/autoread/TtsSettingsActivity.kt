package com.autoread

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

class TtsSettingsActivity : AppCompatActivity() {

    private lateinit var llmBaseUrl: TextInputEditText
    private lateinit var llmApiKey: TextInputEditText
    private lateinit var llmChatModel: TextInputEditText

    private lateinit var provider: MaterialAutoCompleteTextView
    private lateinit var ttsModel: MaterialAutoCompleteTextView
    private lateinit var ttsVoice: MaterialAutoCompleteTextView
    private lateinit var accent: MaterialAutoCompleteTextView

    private lateinit var groupTtsApi: View
    private lateinit var groupVoiceCustom: View
    private lateinit var groupYoudao: View
    private lateinit var groupNote: TextView

    private lateinit var voiceCustomBaseUrl: TextInputEditText
    private lateinit var voiceCustomKey: TextInputEditText
    private lateinit var voiceCustomModel: MaterialAutoCompleteTextView
    private lateinit var voiceCustomVoice: MaterialAutoCompleteTextView

    private lateinit var cloneSwitch: MaterialSwitch
    private lateinit var cloneGroup: View
    private lateinit var cloneAudioLabel: TextView
    private lateinit var cloneTextInput: TextInputEditText
    private lateinit var voiceCustomVoiceLayout: View
    private lateinit var cloneModeView: MaterialAutoCompleteTextView
    private lateinit var cloneProfileLabel: TextView
    private var pendingClonePath = ""
    private var savedCloneAudio = ""

    private val cloneModeValues = listOf(TtsEngine.CLONE_MODE_PROFILE, TtsEngine.CLONE_MODE_REQUEST)
    private val cloneModeLabels = listOf(
        "上传建档（VoiceStudio 克隆）",
        "随请求附带参考音频（其它兼容服务）"
    )
    private var pickedCloneMode = TtsEngine.CLONE_MODE_PROFILE

    private var globalVoices: List<String> = emptyList()
    private var engineVoices: Map<String, List<String>> = emptyMap()
    private var previewTrack: AudioTrack? = null

    private val providerValues = TtsEngine.PROVIDER_VALUES.drop(1)
    private val providerLabels = TtsEngine.PROVIDER_LABELS.drop(1)
    private var pickedProvider = TtsEngine.PROVIDER_FOLLOW

    private val accentValues = listOf(TtsSettings.ACCENT_US, TtsSettings.ACCENT_UK)
    private val accentLabels = listOf("美音（us）", "英音（uk）")
    private var pickedAccent = TtsSettings.ACCENT_US

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_tts_settings)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        llmBaseUrl = findViewById(R.id.input_llm_base_url)
        llmApiKey = findViewById(R.id.input_llm_api_key)
        llmChatModel = findViewById(R.id.input_llm_chat_model)
        provider = findViewById(R.id.input_tts_provider)
        ttsModel = findViewById(R.id.input_tts_model)
        ttsVoice = findViewById(R.id.input_tts_voice)
        accent = findViewById(R.id.input_accent)
        groupTtsApi = findViewById(R.id.group_tts_api)
        groupVoiceCustom = findViewById(R.id.group_voice_custom)
        groupYoudao = findViewById(R.id.group_youdao)
        groupNote = findViewById(R.id.text_group_note)
        voiceCustomBaseUrl = findViewById(R.id.input_voice_custom_base_url)
        voiceCustomKey = findViewById(R.id.input_voice_custom_api_key)
        voiceCustomModel = findViewById(R.id.input_voice_custom_model)
        voiceCustomVoice = findViewById(R.id.input_voice_custom_voice)

        llmBaseUrl.setText(TtsSettings.llmBaseUrl(this))
        llmApiKey.setText(TtsSettings.llmApiKey(this))
        llmChatModel.setText(TtsSettings.llmChatModel(this))

        provider.setSimpleItems(providerLabels.toTypedArray())
        pickedProvider = TtsEngine.normalizeProvider(TtsSettings.provider(this)).let {
            if (it in providerValues) it else TtsEngine.PROVIDER_FOLLOW
        }
        provider.setText(providerLabels[providerValues.indexOf(pickedProvider)], false)
        provider.setOnItemClickListener { _, _, position, _ ->
            pickedProvider = providerValues[position]
            applyProviderVisibility()
        }
        provider.setOnClickListener { provider.showDropDown() }

        ttsModel.setText(TtsSettings.ttsModel(this))
        ttsVoice.setText(TtsSettings.ttsVoice(this))
        ttsModel.setOnClickListener { ttsModel.showDropDown() }
        ttsVoice.setOnClickListener { ttsVoice.showDropDown() }

        voiceCustomBaseUrl.setText(TtsSettings.voiceCustomBaseUrl(this))
        voiceCustomKey.setText(TtsSettings.voiceCustomApiKey(this))
        voiceCustomModel.setText(TtsSettings.voiceCustomModel(this))
        voiceCustomVoice.setText(TtsSettings.voiceCustomVoice(this))
        voiceCustomModel.setOnClickListener { voiceCustomModel.showDropDown() }
        voiceCustomVoice.setOnClickListener { voiceCustomVoice.showDropDown() }

        // 音色与模型相关：换模型后刷新可选音色
        ttsModel.setOnItemClickListener { _, _, _, _ ->
            refreshVoiceOptions(ttsModel.text?.toString().orEmpty(), ttsVoice)
        }
        voiceCustomModel.setOnItemClickListener { _, _, _, _ ->
            refreshVoiceOptions(
                voiceCustomModel.text?.toString().orEmpty(),
                voiceCustomVoice
            )
        }

        accent.setSimpleItems(accentLabels.toTypedArray())
        pickedAccent = if (TtsSettings.accent(this) == TtsSettings.ACCENT_UK) {
            TtsSettings.ACCENT_UK
        } else {
            TtsSettings.ACCENT_US
        }
        accent.setText(accentLabels[accentValues.indexOf(pickedAccent)], false)
        accent.setOnItemClickListener { _, _, position, _ ->
            pickedAccent = accentValues[position]
        }

        cloneSwitch = findViewById(R.id.switch_clone)
        cloneGroup = findViewById(R.id.group_clone)
        cloneAudioLabel = findViewById(R.id.text_clone_audio)
        cloneTextInput = findViewById(R.id.input_clone_text)
        pendingClonePath = TtsSettings.cloneAudioPath(this)
        cloneSwitch.isChecked = TtsSettings.cloneEnabled(this)
        cloneGroup.visibility = if (cloneSwitch.isChecked) View.VISIBLE else View.GONE
        voiceCustomVoiceLayout = voiceCustomVoice.parent as View
        // 克隆时音色由参考音频决定，音色选择没有意义，直接隐藏
        voiceCustomVoiceLayout.visibility = if (cloneSwitch.isChecked) View.GONE else View.VISIBLE
        cloneSwitch.setOnCheckedChangeListener { _, checked ->
            cloneGroup.visibility = if (checked) View.VISIBLE else View.GONE
            voiceCustomVoiceLayout.visibility = if (checked) View.GONE else View.VISIBLE
        }
        cloneTextInput.setText(TtsSettings.cloneText(this))
        savedCloneAudio = TtsSettings.cloneAudioPath(this)

        cloneModeView = findViewById(R.id.input_clone_mode)
        cloneProfileLabel = findViewById(R.id.text_clone_profile)
        cloneModeView.setSimpleItems(cloneModeLabels.toTypedArray())
        pickedCloneMode = TtsSettings.cloneMode(this).let {
            if (it in cloneModeValues) it else TtsEngine.CLONE_MODE_PROFILE
        }
        cloneModeView.setText(cloneModeLabels[cloneModeValues.indexOf(pickedCloneMode)], false)
        cloneModeView.setOnItemClickListener { _, _, position, _ ->
            pickedCloneMode = cloneModeValues[position]
            updateCloneProfileLabel()
        }
        updateCloneLabel()
        updateCloneProfileLabel()

        findViewById<MaterialButton>(R.id.btn_clone_build).setOnClickListener {
            buildCloneProfile()
        }

        findViewById<MaterialButton>(R.id.btn_clone_delete).setOnClickListener {
            val id = TtsSettings.cloneProfileId(this)
            if (id.isBlank()) {
                Toast.makeText(this, "还没有已建档案", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val base = voiceCustomBaseUrl.text?.toString()?.trim().orEmpty()
            if (base.isEmpty()) {
                Toast.makeText(this, "请先填自定义语音接口的 Base URL", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val key = voiceCustomKey.text?.toString()?.trim().orEmpty()
            Thread {
                val ok = TtsEngine.deleteCloneProfile(base, key, id)
                runOnUiThread {
                    if (ok) {
                        TtsSettings.setCloneProfileId(this, "")
                        updateCloneProfileLabel()
                        Toast.makeText(this, "已删除档案 $id", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "删除失败，看 AutoRead.Tts 日志", Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }

        val pickAudio = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            val copied = runCatching { copyCloneAudio(uri) }.getOrNull()
            if (copied == null) {
                Toast.makeText(this, "复制音频失败", Toast.LENGTH_SHORT).show()
            } else {
                pendingClonePath = copied.absolutePath
                updateCloneLabel()
            }
        }

        findViewById<MaterialButton>(R.id.btn_clone_audio).setOnClickListener {
            pickAudio.launch("audio/*")
        }

        findViewById<MaterialButton>(R.id.btn_clone_transcribe).setOnClickListener {
            transcribeCloneText()
        }

        applyProviderVisibility()

        findViewById<MaterialButton>(R.id.btn_fetch_catalog).setOnClickListener {
            fetchCatalogInto(
                llmBaseUrl.text?.toString()?.trim().orEmpty(),
                llmApiKey.text?.toString()?.trim().orEmpty(),
                ttsModel,
                ttsVoice
            )
        }

        findViewById<MaterialButton>(R.id.btn_fetch_voice_catalog).setOnClickListener {
            fetchCatalogInto(
                voiceCustomBaseUrl.text?.toString()?.trim().orEmpty(),
                voiceCustomKey.text?.toString()?.trim().orEmpty(),
                voiceCustomModel,
                voiceCustomVoice
            )
        }

        findViewById<MaterialButton>(R.id.btn_test_llm).setOnClickListener {
            val base = llmBaseUrl.text?.toString()?.trim().orEmpty()
            if (base.isEmpty()) {
                Toast.makeText(this, "请先填语言模型的 Base URL", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val key = llmApiKey.text?.toString()?.trim().orEmpty()
            val model = llmChatModel.text?.toString()?.trim().orEmpty()
            Toast.makeText(this, "正在测试语言模型…", Toast.LENGTH_SHORT).show()
            Thread {
                val result = testChat(base, key, model)
                runOnUiThread { Toast.makeText(this, result, Toast.LENGTH_LONG).show() }
            }.start()
        }

        findViewById<MaterialButton>(R.id.btn_preview).setOnClickListener {
            if (previewTrack != null) {
                stopPreview()
                Toast.makeText(this, "已停止试听", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val text = findViewById<TextInputEditText>(R.id.input_preview_text)
                .text?.toString()?.trim().orEmpty()
                .ifEmpty { "Hello, this is a voice test." }
            val config = currentTtsConfig()
            Toast.makeText(this, "正在合成试听…", Toast.LENGTH_SHORT).show()
            Thread {
                val pcm = TtsEngine.synthesize(this, text, config)
                if (pcm == null || pcm.isEmpty()) {
                    runOnUiThread {
                        Toast.makeText(this, "合成失败，查看 AutoRead.Tts 日志", Toast.LENGTH_LONG)
                            .show()
                    }
                    return@Thread
                }
                playPreview(pcm)
            }.start()
        }

        findViewById<MaterialButton>(R.id.btn_test_tts).setOnClickListener {
            val config = currentTtsConfig()
            Toast.makeText(this, "正在测试语音模型（会实际合成一句）…", Toast.LENGTH_SHORT).show()
            Thread {
                val pcm = TtsEngine.synthesize(this, "ok", config)
                runOnUiThread {
                    val msg = if (pcm != null && pcm.isNotEmpty()) {
                        "语音模型连通正常（${pcm.size} 采样）"
                    } else {
                        "语音模型调用失败：检查 Base URL（形如 http://IP:端口/v1）与 PIN，" +
                            "详见 AutoRead.Tts 日志"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }.start()
        }

        findViewById<MaterialButton>(R.id.btn_save).setOnClickListener {
            TtsSettings.setLlmBaseUrl(this, llmBaseUrl.text?.toString()?.trim().orEmpty())
            TtsSettings.setLlmApiKey(this, llmApiKey.text?.toString()?.trim().orEmpty())
            TtsSettings.setLlmChatModel(this, llmChatModel.text?.toString()?.trim().orEmpty())
            TtsSettings.setProvider(this, pickedProvider)
            TtsSettings.setTtsModel(this, ttsModel.text?.toString()?.trim().orEmpty())
            TtsSettings.setTtsVoice(this, ttsVoice.text?.toString()?.trim().orEmpty())
            TtsSettings.setVoiceCustomBaseUrl(
                this,
                voiceCustomBaseUrl.text?.toString()?.trim().orEmpty()
            )
            TtsSettings.setVoiceCustomApiKey(
                this,
                voiceCustomKey.text?.toString()?.trim().orEmpty()
            )
            TtsSettings.setVoiceCustomModel(
                this,
                voiceCustomModel.text?.toString()?.trim().orEmpty()
            )
            TtsSettings.setVoiceCustomVoice(
                this,
                voiceCustomVoice.text?.toString()?.trim().orEmpty()
            )
            TtsSettings.setCloneEnabled(this, cloneSwitch.isChecked)
            // 换了参考音频就让旧档案失效，下次合成重新建档
            if (pendingClonePath != savedCloneAudio) TtsSettings.setCloneProfileId(this, "")
            TtsSettings.setCloneAudioPath(this, pendingClonePath)
            TtsSettings.setCloneMode(this, pickedCloneMode)
            TtsSettings.setCloneText(this, cloneTextInput.text?.toString()?.trim().orEmpty())
            TtsSettings.setAccent(this, pickedAccent)
            Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
            finish()
        }

        findViewById<TextView>(R.id.text_hint).text =
            "语音方案选「跟随语言模型」时复用上面语言模型的 Base URL 与 API Key，适合对话与语音同一个服务；" +
                "选「自定义语音接口」时是独立地址与 Key，不会跟随语言模型（用于对话和语音在不同服务的情况）。" +
                "注意：VoiceStudio 的 omnivoice 没有默认音色，音色要填档案名（如 DLX）或档案 id，否则会随机。"
    }

    private fun transcribeCloneText() {
        val path = pendingClonePath
        if (path.isBlank() || !File(path).exists()) {
            Toast.makeText(this, "请先选择参考音频", Toast.LENGTH_SHORT).show()
            return
        }
        val base = voiceCustomBaseUrl.text?.toString()?.trim().orEmpty()
        if (base.isEmpty()) {
            Toast.makeText(this, "请先填自定义语音接口的 Base URL", Toast.LENGTH_SHORT).show()
            return
        }
        val config = TtsEngine.Config(
            provider = TtsEngine.PROVIDER_VOICE_CUSTOM,
            baseUrl = base,
            apiKey = voiceCustomKey.text?.toString()?.trim().orEmpty(),
            model = "whisper-1",
            voice = "",
            accent = pickedAccent
        )
        Toast.makeText(this, "正在识别参考文本…", Toast.LENGTH_SHORT).show()
        Thread {
            val text = TtsEngine.transcribe(File(path), config)
            runOnUiThread {
                if (text.isNullOrBlank()) {
                    Toast.makeText(this, "识别失败，可手动填写", Toast.LENGTH_LONG).show()
                } else {
                    cloneTextInput.setText(text)
                }
            }
        }.start()
    }

    /** 播放 48k 单声道 PCM16（合成结果就是这种格式）。 */
    private fun playPreview(pcm: ShortArray) {
        stopPreview()
        val sampleRate = 48000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(8192)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        previewTrack = track
        runCatching { track.play() }
        var offset = 0
        while (offset < pcm.size && previewTrack === track) {
            val n = track.write(pcm, offset, minOf(4096, pcm.size - offset))
            if (n <= 0) break
            offset += n
        }
        if (previewTrack === track) {
            val remainMs = ((pcm.size - offset) * 1000L) / sampleRate
            if (remainMs > 0) runCatching { Thread.sleep(remainMs + 200) }
            previewTrack = null
        }
        runCatching { track.stop() }
        runCatching { track.release() }
    }

    private fun stopPreview() {
        val track = previewTrack ?: return
        previewTrack = null
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.stop() }
        runCatching { track.release() }
    }

    override fun onDestroy() {
        stopPreview()
        super.onDestroy()
    }

    /** 上传参考音频创建 voice 档案（VoiceStudio 克隆：POST /profiles）。 */
    private fun buildCloneProfile() {
        val path = pendingClonePath
        if (path.isBlank() || !File(path).exists()) {
            Toast.makeText(this, "请先选择参考音频", Toast.LENGTH_SHORT).show()
            return
        }
        val base = voiceCustomBaseUrl.text?.toString()?.trim().orEmpty()
        if (base.isEmpty()) {
            Toast.makeText(this, "请先填自定义语音接口的 Base URL", Toast.LENGTH_SHORT).show()
            return
        }
        val config = TtsEngine.Config(
            provider = TtsEngine.PROVIDER_VOICE_CUSTOM,
            baseUrl = base,
            apiKey = voiceCustomKey.text?.toString()?.trim().orEmpty(),
            model = voiceCustomModel.text?.toString()?.trim().orEmpty(),
            voice = voiceCustomVoice.text?.toString()?.trim().orEmpty(),
            accent = pickedAccent,
            cloneAudio = path,
            cloneText = cloneTextInput.text?.toString()?.trim().orEmpty(),
            cloneMode = TtsEngine.CLONE_MODE_PROFILE
        )
        Toast.makeText(this, "正在上传参考音频建档…", Toast.LENGTH_SHORT).show()
        Thread {
            val id = TtsEngine.createCloneProfile(this, config)
            runOnUiThread {
                if (id.isNullOrBlank()) {
                    Toast.makeText(this, "建档失败，看 AutoRead.Tts 日志", Toast.LENGTH_LONG).show()
                } else {
                    // 建档成功后直接把它设为音色，避免又落到随机音色
                    voiceCustomVoice.setText(id)
                    Toast.makeText(this, "已建档并设为音色：$id", Toast.LENGTH_LONG).show()
                }
                updateCloneProfileLabel()
            }
        }.start()
    }

    private fun updateCloneProfileLabel() {
        cloneProfileLabel.text = if (pickedCloneMode == TtsEngine.CLONE_MODE_PROFILE) {
            val id = TtsSettings.cloneProfileId(this)
            if (id.isBlank()) {
                "未建档（首次合成时会自动上传建档；也可在 VoiceStudio 的 Voice profiles 里查看/管理）"
            } else {
                "已建档：$id（VoiceStudio 的 Voice profiles 里也能看到）"
            }
        } else {
            "注意：VoiceStudio 会忽略 ref_audio，音色变成引擎默认且每次可能不同；" +
                "只有 GPT-SoVITS / fish-speech 这类服务才支持该方式"
        }
    }

    /** 只显示当前语音方案用得到的字段。 */
    private fun applyProviderVisibility() {
        val current = pickedProvider
        val useApi = current == TtsEngine.PROVIDER_FOLLOW || current == TtsEngine.PROVIDER_AUTO
        groupTtsApi.visibility = if (useApi) View.VISIBLE else View.GONE
        groupVoiceCustom.visibility =
            if (current == TtsEngine.PROVIDER_VOICE_CUSTOM) View.VISIBLE else View.GONE
        groupYoudao.visibility = when (current) {
            TtsEngine.PROVIDER_YOUDAO, TtsEngine.PROVIDER_AUTO -> View.VISIBLE
            else -> View.GONE
        }

        val note = when (current) {
            TtsEngine.PROVIDER_BAIDU -> "百度翻译的免费发音接口，国内可直连，无需接口配置。"
            TtsEngine.PROVIDER_GOOGLE -> "Google 翻译语音，通常需要代理，无需接口配置。"
            else -> null
        }
        groupNote.text = note.orEmpty()
        groupNote.visibility = if (note == null) View.GONE else View.VISIBLE
    }

    /** 把用户选的参考音频复制到应用私有目录，避免原文件被移走后失效。 */
    private fun copyCloneAudio(uri: Uri): File {
        val dir = File(filesDir, "clone").apply { mkdirs() }
        dir.listFiles()?.forEach { runCatching { it.delete() } }
        val ext = when (contentResolver.getType(uri)) {
            "audio/mpeg", "audio/mp3" -> "mp3"
            "audio/wav", "audio/x-wav" -> "wav"
            "audio/ogg" -> "ogg"
            "audio/flac", "audio/x-flac" -> "flac"
            else -> "m4a"
        }
        val target = File(dir, "ref_audio.$ext")
        contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { input.copyTo(it) }
        } ?: error("无法读取所选音频")
        return target
    }

    private fun updateCloneLabel() {
        val file = pendingClonePath.takeIf { it.isNotBlank() }?.let { File(it) }
        cloneAudioLabel.text = if (file != null && file.exists() && file.length() > 0) {
            "${file.name}（${file.length() / 1024} KB）"
        } else {
            "未选择（建议 5–15 秒清晰人声）"
        }
    }

    private fun fetchCatalogInto(
        base: String,
        key: String,
        modelView: MaterialAutoCompleteTextView,
        voiceView: MaterialAutoCompleteTextView
    ) {
        if (base.isEmpty()) {
            Toast.makeText(this, "请先填 Base URL", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "正在获取语音模型与音色…", Toast.LENGTH_SHORT).show()
        Thread {
            val catalog = runCatching { fetchCatalog(base, key) }.getOrNull()
            runOnUiThread {
                if (catalog == null) {
                    Toast.makeText(
                        this,
                        "获取失败：检查 Base URL / API Key / PIN",
                        Toast.LENGTH_LONG
                    ).show()
                    return@runOnUiThread
                }
                globalVoices = catalog.second
                engineVoices = catalog.third
                if (catalog.first.isNotEmpty()) {
                    modelView.setSimpleItems(catalog.first.toTypedArray())
                }
                refreshVoiceOptions(modelView.text?.toString().orEmpty(), voiceView)
                val msg = if (catalog.first.isEmpty()) {
                    "没有获取到 TTS 模型，检查一下接口"
                } else if (catalog.second.isEmpty()) {
                    "已获取 ${catalog.first.size} 个模型；该接口没有音色列表，音色请手填"
                } else {
                    "已获取 ${catalog.first.size} 个模型 / ${catalog.second.size} 个音色，" +
                        "选好模型后音色候选会随之变化"
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    /** 音色与语音模型相关：有该模型的预设音色就优先展示，再拼上通用音色。 */
    private fun refreshVoiceOptions(model: String, voiceView: MaterialAutoCompleteTextView) {
        val engine = engineVoices[model].orEmpty()
        val list = (engine + globalVoices).distinct()
        if (list.isNotEmpty()) voiceView.setSimpleItems(list.toTypedArray())
    }

    /** 从接口拉取语音模型、音色，以及「模型 → 音色」的对应关系。 */
    private fun fetchCatalog(
        baseUrl: String,
        apiKey: String
    ): Triple<List<String>, List<String>, Map<String, List<String>>> {
        val modelsBody = httpGet(TtsEngine.endpoint(baseUrl, "models"), apiKey)
        val modelsArr = JSONObject(modelsBody).getJSONArray("data")
        val models = ArrayList<String>()
        for (i in 0 until modelsArr.length()) {
            val item = modelsArr.getJSONObject(i)
            val kind = item.optJSONObject("voicestudio")?.optString("kind").orEmpty()
            if (kind.isEmpty() || kind == "tts") models.add(item.getString("id"))
        }

        val voices = ArrayList<String>()
        val perModel = HashMap<String, List<String>>()
        // /audio/voices 是扩展端点（OpenAI 官方没有），拿不到就只丢音色候选，模型照常可用
        val voicesBody = runCatching {
            httpGet(TtsEngine.endpoint(baseUrl, "audio/voices"), apiKey)
        }.getOrNull()
        if (voicesBody != null) {
            runCatching {
                val root = JSONObject(voicesBody)
                val voicesArr = root.getJSONArray("voices")
                for (i in 0 until voicesArr.length()) {
                    val item = voicesArr.getJSONObject(i)
                    val id = item.optString("voice_id").ifEmpty { item.optString("id") }
                    val name = item.optString("name")
                    // 档案用名字更可读（VoiceStudio 支持按名字寻址），其它用 id
                    val display =
                        if (item.optString("type") == "profile" && name.isNotEmpty()) name else id
                    if (display.isNotEmpty()) voices.add(display)
                }

                root.optJSONArray("engines")?.let { enginesArr ->
                    for (i in 0 until enginesArr.length()) {
                        val engine = enginesArr.getJSONObject(i)
                        val id = engine.optString("id")
                        if (id.isEmpty()) continue
                        val list = ArrayList<String>()
                        engine.optJSONArray("preset_voices")?.let { presets ->
                            for (k in 0 until presets.length()) {
                                val voiceName = presets.optString(k)
                                if (voiceName.isNotEmpty()) list.add(voiceName)
                            }
                        }
                        val defaultVoice = engine.optString("default_voice")
                        if (defaultVoice.isNotEmpty() && defaultVoice !in list) list.add(defaultVoice)
                        if (list.isNotEmpty()) perModel[id] = list
                    }
                }
            }
        }
        return Triple(models, voices, perModel)
    }

    private fun httpGet(url: String, apiKey: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 15000
            requestMethod = "GET"
            if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
        }
        val code = conn.responseCode
        if (code !in 200..299) error("HTTP $code")
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    /** 语言模型连通性：真发一次极短的 /chat/completions。 */
    private fun testChat(baseUrl: String, apiKey: String, model: String): String = runCatching {
        val conn = (URL(TtsEngine.endpoint(baseUrl, "chat/completions"))
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 30000
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
        }
        val body = JSONObject()
            .put("model", model.ifBlank { TtsSettings.DEFAULT_CHAT_MODEL })
            .put(
                "messages",
                org.json.JSONArray().put(
                    JSONObject().put("role", "user").put("content", "ping")
                )
            )
            .put("max_tokens", 1)
            .toString()
        conn.outputStream.use { it.write(body.toByteArray()) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code in 200..299) {
            "语言模型连通正常（HTTP $code）"
        } else {
            "语言模型返回 HTTP $code：${text.take(120)}"
        }
    }.getOrElse {
        "语言模型连接失败：${it.message}"
    }

    /** 当前语音方案实际会用的配置，供「测试语音模型」使用。 */
    private fun currentTtsConfig(): TtsEngine.Config = when (pickedProvider) {
        TtsEngine.PROVIDER_FOLLOW, TtsEngine.PROVIDER_AUTO -> TtsEngine.Config(
            provider = pickedProvider,
            baseUrl = llmBaseUrl.text?.toString()?.trim().orEmpty(),
            apiKey = llmApiKey.text?.toString()?.trim().orEmpty(),
            model = ttsModel.text?.toString()?.trim().orEmpty(),
            voice = ttsVoice.text?.toString()?.trim().orEmpty(),
            accent = pickedAccent
        )
        TtsEngine.PROVIDER_VOICE_CUSTOM -> TtsEngine.Config(
            provider = TtsEngine.PROVIDER_VOICE_CUSTOM,
            baseUrl = voiceCustomBaseUrl.text?.toString()?.trim().orEmpty(),
            apiKey = voiceCustomKey.text?.toString()?.trim().orEmpty(),
            model = voiceCustomModel.text?.toString()?.trim().orEmpty(),
            voice = voiceCustomVoice.text?.toString()?.trim().orEmpty(),
            accent = pickedAccent,
            cloneAudio = if (cloneSwitch.isChecked) pendingClonePath else "",
            cloneText = cloneTextInput.text?.toString()?.trim().orEmpty(),
            cloneMode = pickedCloneMode,
            cloneProfileId = TtsSettings.cloneProfileId(this)
        )
        else -> TtsEngine.Config(
            provider = pickedProvider,
            baseUrl = "",
            apiKey = "",
            model = "",
            voice = "",
            accent = pickedAccent
        )
    }
}
