package com.autoread.ui

import com.autoread.R
import android.os.Bundle
import android.widget.Toast
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject
import com.autoread.audio.TtsEngine
import com.autoread.settings.TtsSettings
/** 语言模型（对话）配置页。TTS 的「跟随语言模型」方案也会复用这里的 Base URL / Key。 */
class LlmSettingsActivity : DockActivity() {

    private lateinit var baseUrl: TextInputEditText
    private lateinit var apiKey: TextInputEditText
    private lateinit var chatModel: TextInputEditText
    private lateinit var temperature: TextInputEditText
    private lateinit var maxTokens: TextInputEditText
    private lateinit var thinkingSwitch: MaterialSwitch
    private lateinit var reasoning: MaterialAutoCompleteTextView
    private val effortValues = listOf("low", "high", "max")
    private val effortLabels = listOf("低 low（默认）", "高 high", "最高 max")
    private var pickedEffort = "high"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_llm_settings)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        findViewById<DockBar>(R.id.dock).select(DockBar.Tab.LLM)

        baseUrl = findViewById(R.id.input_llm_base_url)
        apiKey = findViewById(R.id.input_llm_api_key)
        chatModel = findViewById(R.id.input_llm_chat_model)

        baseUrl.setText(TtsSettings.llmBaseUrl(this))
        apiKey.setText(TtsSettings.llmApiKey(this))
        chatModel.setText(TtsSettings.llmChatModel(this))
        temperature = findViewById(R.id.input_llm_temperature)
        maxTokens = findViewById(R.id.input_llm_max_tokens)
        thinkingSwitch = findViewById(R.id.switch_llm_thinking)
        reasoning = findViewById(R.id.input_llm_reasoning)

        temperature.setText(TtsSettings.llmTemperature(this).toString())
        maxTokens.setText(TtsSettings.llmMaxTokens(this).toString())
        thinkingSwitch.isChecked = TtsSettings.llmThinking(this)
        pickedEffort = TtsSettings.llmReasoningEffort(this)
        reasoning.setSimpleItems(effortLabels.toTypedArray())
        reasoning.setText(effortLabels[effortValues.indexOf(pickedEffort)], false)
        reasoning.setOnItemClickListener { _, _, position, _ -> pickedEffort = effortValues[position] }
        reasoning.setOnClickListener { reasoning.showDropDown() }
        reasoning.isEnabled = thinkingSwitch.isChecked
        thinkingSwitch.setOnCheckedChangeListener { _, checked -> reasoning.isEnabled = checked }

        findViewById<MaterialButton>(R.id.btn_save_llm).setOnClickListener {
            save()
            Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
        }

        findViewById<MaterialButton>(R.id.btn_test_llm).setOnClickListener {
            save()
            val base = baseUrl.text?.toString()?.trim().orEmpty()
            if (base.isEmpty()) {
                Toast.makeText(this, "请先填 Base URL", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Toast.makeText(this, "正在测试语言模型…", Toast.LENGTH_SHORT).show()
            Thread {
                val result = testChat(
                    base,
                    apiKey.text?.toString()?.trim().orEmpty(),
                    chatModel.text?.toString()?.trim().orEmpty()
                )
                runOnUiThread { Toast.makeText(this, result, Toast.LENGTH_LONG).show() }
            }.start()
        }

        findViewById<android.widget.TextView>(R.id.text_llm_hint).text =
            "默认使用 DeepSeek（api.deepseek.com/v1 + deepseek-flash），填写 API Key 即可。" +
                "思考模式默认开启（reasoning_effort 默认 low）；思考模式下 temperature 不生效。" +
                "DeepSeek 不提供 /audio/speech，TTS 默认走「自动」方案（接口失败会回退百度）。"
    }

    override fun onPause() {
        save()
        super.onPause()
    }

    private fun save() {
        if (!::baseUrl.isInitialized) return
        TtsSettings.setLlmBaseUrl(this, baseUrl.text?.toString()?.trim().orEmpty())
        TtsSettings.setLlmApiKey(this, apiKey.text?.toString()?.trim().orEmpty())
        TtsSettings.setLlmChatModel(this, chatModel.text?.toString()?.trim().orEmpty())
        TtsSettings.setLlmTemperature(
            this,
            temperature.text?.toString()?.trim()?.toFloatOrNull() ?: TtsSettings.DEFAULT_TEMPERATURE
        )
        TtsSettings.setLlmMaxTokens(
            this,
            maxTokens.text?.toString()?.trim()?.toIntOrNull() ?: 0
        )
        TtsSettings.setLlmThinking(this, thinkingSwitch.isChecked)
        TtsSettings.setLlmReasoningEffort(this, pickedEffort)
    }

    /** 真发一次极短的 /chat/completions 来验证连通性。 */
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
                JSONArray().put(JSONObject().put("role", "user").put("content", "ping"))
            )
            .put("max_tokens", 1)
        if (TtsSettings.llmThinking(this)) {
            body.put("thinking", JSONObject().put("type", "enabled"))
            body.put("reasoning_effort", pickedEffort)
        } else {
            body.put("thinking", JSONObject().put("type", "disabled"))
        }
        val bodyString = body.toString()
        conn.outputStream.use { it.write(bodyString.toByteArray()) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        when {
            code in 200..299 -> "语言模型连通正常（HTTP $code）"
            code == 401 || code == 403 -> "鉴权失败（HTTP $code）：检查 API Key"
            else -> "语言模型返回 HTTP $code：${text.take(120)}"
        }
    }.getOrElse {
        "语言模型连接失败：${it.message}"
    }
}
