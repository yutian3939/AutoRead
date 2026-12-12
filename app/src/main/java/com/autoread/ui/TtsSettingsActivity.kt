package com.autoread.ui

import com.autoread.R
import android.content.ClipData
import android.content.ClipboardManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import com.autoread.audio.TtsEngine
import com.autoread.settings.TtsSettings
class TtsSettingsActivity : DockActivity() {

    private lateinit var provider: MaterialAutoCompleteTextView
    private lateinit var ttsModel: MaterialAutoCompleteTextView
    private lateinit var ttsVoice: MaterialAutoCompleteTextView
    private lateinit var accent: MaterialAutoCompleteTextView

    private lateinit var groupTtsApi: View
    private lateinit var groupVoiceCustom: View
    private lateinit var groupYoudao: View
    private lateinit var groupNote: TextView
    private lateinit var providerDesc: TextView
    private lateinit var groupTemplate: android.view.View
    private lateinit var tmplMethod: MaterialAutoCompleteTextView
    private lateinit var tmplUrl: TextInputEditText
    private lateinit var tmplHeaders: TextInputEditText
    private lateinit var tmplBody: TextInputEditText
    private lateinit var tmplVoice: TextInputEditText
    private lateinit var previewText: TextInputEditText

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
    private val PREVIEW_SENTENCE = "Hello, this is a voice test."
    private val PREVIEW_WORD = "hello"
    private val providerLabels = TtsEngine.PROVIDER_LABELS.drop(1)
    private var pickedProvider = TtsEngine.PROVIDER_FOLLOW

    private val accentValues = listOf(TtsSettings.ACCENT_US, TtsSettings.ACCENT_UK)
    private val accentLabels = listOf("美音（us）", "英音（uk）")
    private var pickedAccent = TtsSettings.ACCENT_US

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_tts_settings)

        findViewById<DockBar>(R.id.dock).select(DockBar.Tab.TTS)

        provider = findViewById(R.id.input_tts_provider)
        ttsModel = findViewById(R.id.input_tts_model)
        ttsVoice = findViewById(R.id.input_tts_voice)
        accent = findViewById(R.id.input_accent)
        groupTtsApi = findViewById(R.id.group_tts_api)
        groupVoiceCustom = findViewById(R.id.group_voice_custom)
        groupYoudao = findViewById(R.id.group_youdao)
        groupNote = findViewById(R.id.text_group_note)
        providerDesc = findViewById(R.id.text_provider_desc)
        groupTemplate = findViewById(R.id.group_template)
        tmplMethod = findViewById(R.id.input_tmpl_method)
        tmplUrl = findViewById(R.id.input_tmpl_url)
        tmplHeaders = findViewById(R.id.input_tmpl_headers)
        tmplBody = findViewById(R.id.input_tmpl_body)
        tmplVoice = findViewById(R.id.input_tmpl_voice)
        tmplVoice.setText(TtsSettings.ttsVoice(this))
        tmplMethod.setSimpleItems(arrayOf("POST", "GET"))
        tmplMethod.setText(TtsSettings.tmplMethod(this), false)
        tmplMethod.setOnItemClickListener { _, _, position, _ ->
            TtsSettings.setTmplMethod(this, arrayOf("POST", "GET")[position])
        }
        tmplUrl.setText(TtsSettings.tmplUrl(this))
        tmplHeaders.setText(TtsSettings.tmplHeaders(this))
        tmplBody.setText(TtsSettings.tmplBody(this))
        findViewById<MaterialButton>(R.id.btn_tmpl_preset_gptsovits).setOnClickListener {
            tmplMethod.setText("POST", false)
            TtsSettings.setTmplMethod(this, "POST")
            tmplUrl.setText(
                "http://192.168.31.57:9880/tts"
            )
            tmplHeaders.setText("{" + '"' + "Content-Type" + '"' + ": " + '"' + "application/json" + '"' + "}")
            tmplBody.setText(
                "{" +
                    '"' + "text" + '"' + ": " + '"' + "{{text}}" + '"' + ", " +
                    '"' + "text_lang" + '"' + ": " + '"' + "en" + '"' + ", " +
                    '"' + "ref_audio_path" + '"' + ": " + '"' + "D:/ai/GPT-SoVITS-v2pro-20250604-nvidia50/参考音频.wav" + '"' + ", " +
                    '"' + "prompt_text" + '"' + ": " + '"' + "参考音频里说的话" + '"' + ", " +
                    '"' + "prompt_lang" + '"' + ": " + '"' + "en" + '"' + "}"
            )
            applyPresetVoice()
            Toast.makeText(this, "已填入 GPT-SoVITS 模板，请把参考音频路径改成你自己的", Toast.LENGTH_LONG).show()
        }
        findViewById<MaterialButton>(R.id.btn_tmpl_preset_qwen).setOnClickListener {
            tmplMethod.setText("POST", false)
            TtsSettings.setTmplMethod(this, "POST")
            tmplUrl.setText("http://192.168.31.57:8000/api/tts")
            tmplHeaders.setText("{" + '"' + "Content-Type" + '"' + ": " + '"' + "application/json" + '"' + "}")
            tmplBody.setText(
                "{" +
                    '"' + "voice" + '"' + ": " + '"' + "{{voice}}" + '"' + ", " +
                    '"' + "text" + '"' + ": " + '"' + "{{text}}" + '"' + ", " +
                    '"' + "language" + '"' + ": " + '"' + "Auto" + '"' + ", " +
                    '"' + "batch_size" + '"' + ": 6, " +
                    '"' + "gap_scale" + '"' + ": 1.0" +
                    "}"
            )
            applyPresetVoice()
            Toast.makeText(this, "已填入 Qwen3-TTS 模板，音色名改成服务端 voices/ 里的名字", Toast.LENGTH_LONG).show()
        }

        findViewById<MaterialButton>(R.id.btn_tmpl_preset_voicestudio).setOnClickListener {
            tmplMethod.setText("POST", false)
            TtsSettings.setTmplMethod(this, "POST")
            tmplUrl.setText(
                "http://电脑IP:3901/v1/audio/speech?pin=你的PIN"
            )
            // Content-Type 代码会自动补，这里留空即可；共享端口若要求 Key，就填在「接口 Key」里
            tmplHeaders.setText("")
            tmplBody.setText(
                "{" +
                    '"' + "model" + '"' + ": " + '"' + "tts-1" + '"' + ", " +
                    '"' + "input" + '"' + ": " + '"' + "{{text}}" + '"' + ", " +
                    '"' + "voice" + '"' + ": " + '"' + "{{voice}}" + '"' + ", " +
                    '"' + "response_format" + '"' + ": " + '"' + "mp3" + '"' +
                    "}"
            )
            tmplVoice.setText("default")
            Toast.makeText(
                this,
                "已填入 VoiceStudio 模板：把 IP:端口 和 PIN 换成你自己的；" +
                    "音色填档案名（如 DLX）或 default。" +
                    "模板只做合成，克隆请用「VoiceStudio 语音接口」方案",
                Toast.LENGTH_LONG
            ).show()
        }

        previewText = findViewById(R.id.input_preview_text)
        voiceCustomBaseUrl = findViewById(R.id.input_voice_custom_base_url)
        voiceCustomKey = findViewById(R.id.input_voice_custom_api_key)
        voiceCustomModel = findViewById(R.id.input_voice_custom_model)
        voiceCustomVoice = findViewById(R.id.input_voice_custom_voice)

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
                Toast.makeText(this, "请先填 VoiceStudio 接口的 Base URL", Toast.LENGTH_SHORT).show()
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
            if (isDeepSeekFollow()) {
                applyDeepSeekVoices()
                Toast.makeText(this, "DeepSeek 音色固定为 stella（女）/ tide（男）", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            fetchCatalogInto(
                TtsSettings.llmBaseUrl(this),
                TtsSettings.llmApiKey(this),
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

        findViewById<MaterialButton>(R.id.btn_preview).setOnClickListener {
            if (previewTrack != null) {
                stopPreview()
                Toast.makeText(this, "已停止试听", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val text = previewText.text?.toString()?.trim().orEmpty()
                .ifEmpty { if (pickedProvider == TtsEngine.PROVIDER_YOUDAO) PREVIEW_WORD else PREVIEW_SENTENCE }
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

        findViewById<MaterialButton>(R.id.btn_export_cfg).setOnClickListener {
            val json = buildConfigJson().toString(2)
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("AutoRead TTS 配置", json))
            Toast.makeText(this, "配置已复制到剪贴板（${json.length} 字符）", Toast.LENGTH_LONG).show()
        }

        findViewById<MaterialButton>(R.id.btn_import_cfg).setOnClickListener {
            val cm = getSystemService(ClipboardManager::class.java)
            val raw = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty().trim()
            if (raw.isEmpty()) {
                Toast.makeText(this, "剪贴板是空的", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            runCatching { JSONObject(raw) }
                .onSuccess { obj ->
                    applyConfigJson(obj)
                    persistAll()
                    Toast.makeText(this, "配置已导入并保存", Toast.LENGTH_LONG).show()
                }
                .onFailure {
                    Toast.makeText(this, "导入失败：不是有效的配置 JSON", Toast.LENGTH_LONG).show()
                }
        }

        findViewById<MaterialButton>(R.id.btn_save).setOnClickListener {
            persistAll()
            Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
        }

        findViewById<TextView>(R.id.text_hint).text =
            "「试听」用当前方案合成并播放；「测试」只做一次合成检查；「保存」写入本机配置；" +
                "「导出配置 / 导入配置」用剪贴板搬运整份设置。"
    }

    /** 当前界面上的 TTS 配置（含自定义模板），导出/导入共用这一份 JSON。 */
    private fun buildConfigJson(): JSONObject = JSONObject()
        .put("type", "autoread-tts")
        .put("version", 1)
        .put("provider", pickedProvider)
        .put("model", ttsModel.text?.toString()?.trim().orEmpty())
        .put("voice", ttsVoice.text?.toString()?.trim().orEmpty())
        .put("accent", pickedAccent)
        .put("customBaseUrl", voiceCustomBaseUrl.text?.toString()?.trim().orEmpty())
        .put("customApiKey", voiceCustomKey.text?.toString()?.trim().orEmpty())
        .put("customModel", voiceCustomModel.text?.toString()?.trim().orEmpty())
        .put("customVoice", voiceCustomVoice.text?.toString()?.trim().orEmpty())
        .put("templateMethod", tmplMethod.text?.toString()?.trim()?.uppercase().orEmpty())
        .put("templateUrl", tmplUrl.text?.toString()?.trim().orEmpty())
        .put("templateHeaders", tmplHeaders.text?.toString()?.trim().orEmpty())
        .put("templateBody", tmplBody.text?.toString()?.trim().orEmpty())
        .put("templateVoice", tmplVoice.text?.toString()?.trim().orEmpty())
        .put("cloneEnabled", cloneSwitch.isChecked)
        .put("cloneMode", pickedCloneMode)
        .put("cloneText", cloneTextInput.text?.toString()?.trim().orEmpty())

    private fun applyConfigJson(o: JSONObject) {
        val providers = TtsEngine.PROVIDER_VALUES
        val labels = TtsEngine.PROVIDER_LABELS
        val p = o.optString("provider")
        if (p.isNotBlank()) {
            pickedProvider = p
            val i = providers.indexOf(p)
            if (i >= 0) provider.setText(labels[i], false)
        }
        o.optString("model").takeIf { it.isNotBlank() }?.let { ttsModel.setText(it) }
        o.optString("voice").takeIf { it.isNotBlank() }?.let { ttsVoice.setText(it) }
        if (o.has("accent")) pickedAccent = o.optInt("accent", pickedAccent)
        o.optString("customBaseUrl").takeIf { it.isNotEmpty() }?.let { voiceCustomBaseUrl.setText(it) }
        o.optString("customApiKey").takeIf { it.isNotEmpty() }?.let { voiceCustomKey.setText(it) }
        o.optString("customModel").takeIf { it.isNotEmpty() }?.let { voiceCustomModel.setText(it) }
        o.optString("customVoice").takeIf { it.isNotEmpty() }?.let { voiceCustomVoice.setText(it) }
        o.optString("templateMethod").takeIf { it.isNotBlank() }?.let { tmplMethod.setText(it, false) }
        o.optString("templateUrl").takeIf { it.isNotEmpty() }?.let { tmplUrl.setText(it) }
        o.optString("templateHeaders").takeIf { it.isNotEmpty() }?.let { tmplHeaders.setText(it) }
        o.optString("templateBody").takeIf { it.isNotEmpty() }?.let { tmplBody.setText(it) }
        o.optString("templateVoice").takeIf { it.isNotEmpty() }?.let { tmplVoice.setText(it) }
        if (o.has("cloneEnabled")) cloneSwitch.isChecked = o.optBoolean("cloneEnabled")
        o.optString("cloneMode").takeIf { it.isNotBlank() }?.let { pickedCloneMode = it }
        o.optString("cloneText").takeIf { it.isNotEmpty() }?.let { cloneTextInput.setText(it) }
        applyProviderVisibility()
        accent.setText(accentLabels.getOrElse(accentValues.indexOf(pickedAccent)) { accentLabels[0] }, false)
        cloneGroup.visibility = if (cloneSwitch.isChecked) View.VISIBLE else View.GONE
        voiceCustomVoiceLayout.visibility = if (cloneSwitch.isChecked) View.GONE else View.VISIBLE
    }

    /** 把界面上的所有 TTS 配置写进本地设置。 */
    private fun persistAll() {
        TtsSettings.setProvider(this, pickedProvider)
        TtsSettings.setTtsModel(this, ttsModel.text?.toString()?.trim().orEmpty())
        TtsSettings.setTtsVoice(this, ttsVoice.text?.toString()?.trim().orEmpty())
        TtsSettings.setVoiceCustomBaseUrl(this, voiceCustomBaseUrl.text?.toString()?.trim().orEmpty())
        TtsSettings.setVoiceCustomApiKey(this, voiceCustomKey.text?.toString()?.trim().orEmpty())
        TtsSettings.setVoiceCustomModel(this, voiceCustomModel.text?.toString()?.trim().orEmpty())
        TtsSettings.setVoiceCustomVoice(this, voiceCustomVoice.text?.toString()?.trim().orEmpty())
        TtsSettings.setCloneEnabled(this, cloneSwitch.isChecked)
        if (pendingClonePath != savedCloneAudio) TtsSettings.setCloneProfileId(this, "")
        TtsSettings.setCloneAudioPath(this, pendingClonePath)
        TtsSettings.setCloneMode(this, pickedCloneMode)
        TtsSettings.setCloneText(this, cloneTextInput.text?.toString()?.trim().orEmpty())
        TtsSettings.setAccent(this, pickedAccent)
        TtsSettings.setTtsVoice(this, tmplVoice.text?.toString()?.trim().orEmpty())
        TtsSettings.setTmplUrl(this, tmplUrl.text?.toString()?.trim().orEmpty())
        TtsSettings.setTmplHeaders(this, tmplHeaders.text?.toString()?.trim().orEmpty())
        TtsSettings.setTmplBody(this, tmplBody.text?.toString()?.trim().orEmpty())
        val tmplMethodText = tmplMethod.text?.toString()?.trim()?.uppercase().orEmpty()
        TtsSettings.setTmplMethod(this, if (tmplMethodText == "GET") "GET" else "POST")
    }

    private fun transcribeCloneText() {
        val path = pendingClonePath
        if (path.isBlank() || !File(path).exists()) {
            Toast.makeText(this, "请先选择参考音频", Toast.LENGTH_SHORT).show()
            return
        }
        val base = voiceCustomBaseUrl.text?.toString()?.trim().orEmpty()
        if (base.isEmpty()) {
            Toast.makeText(this, "请先填 VoiceStudio 接口的 Base URL", Toast.LENGTH_SHORT).show()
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
            Toast.makeText(this, "请先填 VoiceStudio 接口的 Base URL", Toast.LENGTH_SHORT).show()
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
    /** 方案切换时只显示与该方案相关的参数；底部试听/测试/保存固定不变。 */
    private fun applyProviderVisibility() {
        val current = pickedProvider
        val useApi = current == TtsEngine.PROVIDER_FOLLOW || current == TtsEngine.PROVIDER_AUTO
        groupTtsApi.visibility = if (useApi) View.VISIBLE else View.GONE
        groupVoiceCustom.visibility =
            if (current == TtsEngine.PROVIDER_VOICE_CUSTOM) View.VISIBLE else View.GONE
        groupYoudao.visibility =
            if (current == TtsEngine.PROVIDER_YOUDAO) View.VISIBLE else View.GONE
        groupTemplate.visibility =
            if (current == TtsEngine.PROVIDER_TEMPLATE) View.VISIBLE else View.GONE

        providerDesc.text = when (current) {
            TtsEngine.PROVIDER_FOLLOW -> "复用「语言模型」页里的 Base URL / Key 调 /audio/speech。"
            TtsEngine.PROVIDER_AUTO -> "先尝试接口 /audio/speech，失败自动回退百度，再回退 Google。"
            TtsEngine.PROVIDER_VOICE_CUSTOM -> "独立的语音接口地址与 Key，支持上传参考音频做声音克隆。"
            TtsEngine.PROVIDER_BAIDU -> "百度翻译的免费发音接口，国内可直连，无需任何配置。"
            TtsEngine.PROVIDER_GOOGLE -> "Google 翻译语音，通常需要代理，无需任何配置。"
            TtsEngine.PROVIDER_YOUDAO -> "有道真人发音，短单词效果最好，可选美音 / 英音。"
            TtsEngine.PROVIDER_TEMPLATE ->
                "自己填写请求：方法 / URL / 请求头 / 请求体，占位符 {{text}}、{{text_url}}、{{text_base64}}、{{voice}}、{{model}}、{{apiKey}}；响应直接当音频解码。"
            else -> ""
        }

        val deepSeekFollow = isDeepSeekFollow()
        if (deepSeekFollow) applyDeepSeekVoices()
        val note = when (current) {
            TtsEngine.PROVIDER_FOLLOW ->
                if (deepSeekFollow) {
                    "跟随语言模型用的是 DeepSeek 的 /tools/tts，音色可选 stella（女声）/ tide（男声），「语音模型」字段不生效。"
                } else null
            TtsEngine.PROVIDER_VOICE_CUSTOM ->
                "VoiceStudio 的 omnivoice 没有默认音色，音色要填档案名（如 DLX）或档案 id，否则会随机。"
            TtsEngine.PROVIDER_YOUDAO ->
                "有道接口适合单词 / 短词组，长句子可能合成失败或只读出开头，试听建议用单词。"
            else -> null
        }
        groupNote.text = note.orEmpty()
        groupNote.visibility = if (note == null) View.GONE else View.VISIBLE

        applyPreviewSample(current)
    }

    /** 预设只把明显无效的默认音色（空 / alloy）替换成示例音色。 */
    private fun applyPresetVoice() {
        val v = tmplVoice.text?.toString()?.trim().orEmpty()
        if (v.isEmpty() || v.equals("alloy", ignoreCase = true)) tmplVoice.setText("demo")
    }

    private fun isDeepSeekFollow(): Boolean =
        pickedProvider == TtsEngine.PROVIDER_FOLLOW &&
            TtsSettings.llmBaseUrl(this).contains("deepseek", ignoreCase = true)

    /** DeepSeek TTS 只有 stella / tide 两个音色。 */
    private fun applyDeepSeekVoices() {
        val voices = listOf("stella", "tide")
        ttsVoice.setSimpleItems(voices.toTypedArray())
        if (ttsVoice.text?.toString()?.trim()?.lowercase() !in voices) {
            ttsVoice.setText("stella", false)
        }
    }

    /** 有道只适合单词：切到有道时把示例句换成单词，切回来再换回句子（用户自己改过的不动）。 */
    private fun applyPreviewSample(provider: String) {
        if (!::previewText.isInitialized) return
        val current = previewText.text?.toString()?.trim().orEmpty()
        val untouched = current.isEmpty() || current == PREVIEW_SENTENCE || current == PREVIEW_WORD
        if (!untouched) return
        previewText.setText(
            if (provider == TtsEngine.PROVIDER_YOUDAO) PREVIEW_WORD else PREVIEW_SENTENCE
        )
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

    /** 当前语音方案实际会用的配置，供「测试语音模型」使用。 */
    private fun currentTtsConfig(): TtsEngine.Config = when (pickedProvider) {
        TtsEngine.PROVIDER_FOLLOW, TtsEngine.PROVIDER_AUTO -> TtsEngine.Config(
            provider = pickedProvider,
            baseUrl = TtsSettings.llmBaseUrl(this),
            apiKey = TtsSettings.llmApiKey(this),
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
        TtsEngine.PROVIDER_TEMPLATE -> TtsEngine.Config(
            provider = TtsEngine.PROVIDER_TEMPLATE,
            baseUrl = "",
            apiKey = "",
            model = ttsModel.text?.toString()?.trim().orEmpty(),
            voice = tmplVoice.text?.toString()?.trim().orEmpty(),
            accent = pickedAccent,
            tmplMethod = tmplMethod.text?.toString()?.trim()?.uppercase().orEmpty().ifEmpty { "POST" },
            tmplUrl = tmplUrl.text?.toString()?.trim().orEmpty(),
            tmplHeaders = tmplHeaders.text?.toString()?.trim().orEmpty(),
            tmplBody = tmplBody.text?.toString()?.trim().orEmpty()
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
