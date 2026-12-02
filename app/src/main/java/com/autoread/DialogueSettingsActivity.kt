package com.autoread

import android.os.Bundle
import android.view.View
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

    private var persistOnExit: (() -> Unit)? = null

    override fun onPause() {
        super.onPause()
        // 离开页面时落盘，等同于保存
        persistOnExit?.invoke()
    }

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
        val providerValues = TtsEngine.PROVIDER_VALUES
        val providerLabels = TtsEngine.PROVIDER_LABELS
        provider.setSimpleItems(providerLabels.toTypedArray())
        provider.setText(
            providerLabels[providerValues.indexOf(DialogueSettings.ttsProvider(this)).coerceAtLeast(0)],
            false
        )
        provider.setOnItemClickListener { _, _, position, _ ->
            DialogueSettings.setTtsProvider(this, providerValues[position])
        }

        val overrideSwitch = findViewById<MaterialSwitch>(R.id.switch_ai_override)
        val groupAi = findViewById<android.view.View>(R.id.group_ai)
        val hasOverride = DialogueSettings.baseUrl(this).isNotBlank() ||
            DialogueSettings.apiKey(this).isNotBlank() ||
            DialogueSettings.model(this).isNotBlank() ||
            DialogueSettings.ttsModel(this).isNotBlank() ||
            DialogueSettings.voice(this).isNotBlank() ||
            DialogueSettings.ttsProvider(this) != TtsEngine.PROVIDER_GLOBAL
        overrideSwitch.isChecked = hasOverride
        groupAi.visibility = if (hasOverride) android.view.View.VISIBLE else android.view.View.GONE
        overrideSwitch.setOnCheckedChangeListener { _, checked ->
            groupAi.visibility = if (checked) android.view.View.VISIBLE else android.view.View.GONE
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

        // 改动即保存（与单词跟读一致，无保存按钮）
        fun persist() {
            DialogueSettings.setPrompt(this, prompt.text?.toString()?.trim().orEmpty())
            DialogueSettings.setRounds(this, slider.value.toInt())
            if (!overrideSwitch.isChecked) {
                // 关闭独立设置：清掉本流程覆盖，全部跟随全局
                DialogueSettings.setBaseUrl(this, "")
                DialogueSettings.setApiKey(this, "")
                DialogueSettings.setModel(this, "")
                DialogueSettings.setTtsModel(this, "")
                DialogueSettings.setVoice(this, "")
                DialogueSettings.setTtsProvider(this, TtsEngine.PROVIDER_GLOBAL)
            } else {
                DialogueSettings.setBaseUrl(this, baseUrl.text?.toString()?.trim().orEmpty())
                DialogueSettings.setApiKey(this, apiKey.text?.toString()?.trim().orEmpty())
                DialogueSettings.setModel(this, model.text?.toString()?.trim().orEmpty())
                DialogueSettings.setTtsModel(this, ttsModel.text?.toString()?.trim().orEmpty())
                DialogueSettings.setVoice(this, voice.text?.toString()?.trim().orEmpty())
                val currentLabel = provider.text?.toString().orEmpty()
                val providerIndex = providerLabels.indexOf(currentLabel)
                if (providerIndex >= 0) {
                    DialogueSettings.setTtsProvider(this, providerValues[providerIndex])
                }
            }
        }

        // 各输入框失焦 / 页面销毁时落盘
        listOf(baseUrl, apiKey, model, prompt, ttsModel, voice).forEach { edit ->
            edit.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) persist() }
        }
        overrideSwitch.setOnCheckedChangeListener { _, checked ->
            groupAi.visibility = if (checked) View.VISIBLE else View.GONE
            persist()
        }
        slider.addOnChangeListener { _, _, fromUser -> if (fromUser) persist() }
        this.persistOnExit = { persist() }

        findViewById<TextView>(R.id.text_hint).text =
            "默认跟随「语言模型」与「TTS」页的全局配置；需要为这个流程单独指定时，打开「其他设置 → 独立设置」。"
    }
}
