package com.autoread

import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.slider.Slider
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText

class DialogueSettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_dialogue_settings)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        val baseUrl = findViewById<TextInputEditText>(R.id.input_base_url)
        val apiKey = findViewById<TextInputEditText>(R.id.input_api_key)
        val model = findViewById<TextInputEditText>(R.id.input_model)
        val prompt = findViewById<TextInputEditText>(R.id.input_prompt)
        val ttsModel = findViewById<TextInputEditText>(R.id.input_tts_model)
        val voice = findViewById<TextInputEditText>(R.id.input_voice)
        val provider = findViewById<MaterialAutoCompleteTextView>(R.id.input_tts_provider)
        val providerValues = listOf("auto", "api", "baidu", "google")
        val providerLabels = listOf(
            "自动（接口 → 百度 → Google）",
            "仅接口 /audio/speech",
            "百度翻译（国内可用，免费）",
            "Google 翻译（需代理）"
        )
        provider.setSimpleItems(providerLabels.toTypedArray())
        provider.setText(
            providerLabels[providerValues.indexOf(DialogueSettings.ttsProvider(this)).coerceAtLeast(0)],
            false
        )
        provider.setOnItemClickListener { _, _, position, _ ->
            DialogueSettings.setTtsProvider(this, providerValues[position])
        }

        val endSwitch = findViewById<MaterialSwitch>(R.id.switch_end)
        endSwitch.isChecked = DialogueSettings.autoSubmit(this)
        endSwitch.setOnCheckedChangeListener { _, checked ->
            DialogueSettings.setAutoSubmit(this, checked)
        }

        val roundsText = findViewById<TextView>(R.id.text_rounds)
        val slider = findViewById<Slider>(R.id.slider_rounds)

        baseUrl.setText(DialogueSettings.baseUrl(this))
        apiKey.setText(DialogueSettings.apiKey(this))
        model.setText(DialogueSettings.model(this))
        prompt.setText(DialogueSettings.prompt(this))
        ttsModel.setText(DialogueSettings.ttsModel(this))
        voice.setText(DialogueSettings.voice(this))

        val rounds = DialogueSettings.rounds(this).coerceIn(1, 20)
        slider.value = rounds.toFloat()
        roundsText.text = "$rounds 轮"
        slider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) roundsText.text = "${value.toInt()} 轮"
        }

        findViewById<MaterialButton>(R.id.btn_save).setOnClickListener {
            DialogueSettings.setBaseUrl(this, baseUrl.text?.toString()?.trim().orEmpty())
            DialogueSettings.setApiKey(this, apiKey.text?.toString()?.trim().orEmpty())
            DialogueSettings.setModel(this, model.text?.toString()?.trim().orEmpty())
            DialogueSettings.setPrompt(this, prompt.text?.toString()?.trim().orEmpty())
            DialogueSettings.setTtsModel(this, ttsModel.text?.toString()?.trim().orEmpty())
            DialogueSettings.setVoice(this, voice.text?.toString()?.trim().orEmpty())
            DialogueSettings.setRounds(this, slider.value.toInt())
            val currentLabel = provider.text?.toString().orEmpty()
            val providerIndex = providerLabels.indexOf(currentLabel)
            if (providerIndex >= 0) {
                DialogueSettings.setTtsProvider(this, providerValues[providerIndex])
            }
            Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
            finish()
        }

        findViewById<TextView>(R.id.text_hint).text =
            "回复会通过 /chat/completions 生成，语音通过 /audio/speech 合成；" +
                "若服务商不支持 /audio/speech，可改用支持 TTS 的兼容网关。"
    }
}
