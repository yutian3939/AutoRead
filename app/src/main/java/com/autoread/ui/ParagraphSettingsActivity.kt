package com.autoread.ui

import com.autoread.R
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.autoread.audio.TtsEngine
import com.autoread.settings.TaskSettings
import com.autoread.task.TaskRegistry
/** 学习通「段落朗读」流程设置：改动即保存，无保存按钮。 */
class ParagraphSettingsActivity : AppCompatActivity() {

    private val providerValues = TtsEngine.PROVIDER_VALUES
    private val providerLabels = TtsEngine.PROVIDER_LABELS

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_paragraph_settings)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        val task = TaskRegistry.tasks.firstOrNull { it.id == "chaoxing-paragraph" }
        findViewById<TextView>(R.id.task_title).text = task?.title ?: "学习通 · 段落朗读"
        findViewById<TextView>(R.id.task_desc).text = task?.description.orEmpty()

        val autoSubmit = findViewById<MaterialSwitch>(R.id.switch_auto_submit)
        autoSubmit.isChecked = TaskSettings.paragraphAutoSubmit(this)
        autoSubmit.setOnCheckedChangeListener { _, checked ->
            TaskSettings.setParagraphAutoSubmit(this, checked)
            updateHint()
        }

        val provider = findViewById<MaterialAutoCompleteTextView>(R.id.input_tts_provider)
        provider.setSimpleItems(providerLabels.toTypedArray())
        val saved = TaskSettings.paragraphTtsProvider(this)
        val idx = providerValues.indexOf(saved).coerceAtLeast(0)
        provider.setText(providerLabels[idx], false)

        val overrideSwitch = findViewById<MaterialSwitch>(R.id.switch_tts_override)
        val groupOverride = findViewById<View>(R.id.group_tts_override)
        val independent = saved != TtsEngine.PROVIDER_GLOBAL
        overrideSwitch.isChecked = independent
        groupOverride.visibility = if (independent) View.VISIBLE else View.GONE

        overrideSwitch.setOnCheckedChangeListener { _, checked ->
            groupOverride.visibility = if (checked) View.VISIBLE else View.GONE
            if (!checked) {
                TaskSettings.setParagraphTtsProvider(this, TtsEngine.PROVIDER_GLOBAL)
                val i = providerValues.indexOf(TtsEngine.PROVIDER_GLOBAL).coerceAtLeast(0)
                provider.setText(providerLabels[i], false)
            }
            updateHint()
        }

        provider.setOnItemClickListener { _, _, position, _ ->
            TaskSettings.setParagraphTtsProvider(this, providerValues[position])
            updateHint()
        }

        updateHint()
    }

    private fun updateHint() {
        val follow = TaskSettings.paragraphTtsProvider(this) == TtsEngine.PROVIDER_GLOBAL
        findViewById<TextView>(R.id.text_hint).text =
            "当前设置：自动提交=${if (TaskSettings.paragraphAutoSubmit(this)) "开" else "关"}；" +
                "语音方案${if (follow) "跟随 TTS 全局设置" else "使用本流程独立方案"}。"
    }
}
