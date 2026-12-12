package com.autoread.ui

import com.autoread.R
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.autoread.audio.TtsEngine
import com.autoread.settings.TaskSettings
import com.autoread.task.TaskRegistry
class WordSettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_task_settings)

        val taskId = intent.getStringExtra(EXTRA_TASK_ID)
        val task = TaskRegistry.tasks.firstOrNull { it.id == taskId } ?: run {
            finish()
            return
        }

        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = task.title
            setNavigationOnClickListener { finish() }
        }
        findViewById<TextView>(R.id.task_title).text = task.title
        findViewById<TextView>(R.id.task_desc).text = task.description

        val provider = findViewById<MaterialAutoCompleteTextView>(R.id.input_tts_provider)
        val providerValues = TtsEngine.PROVIDER_VALUES
        val providerLabels = TtsEngine.PROVIDER_LABELS
        provider.setSimpleItems(providerLabels.toTypedArray())
        val providerIndex = providerValues.indexOf(TaskSettings.wordTtsProvider(this)).coerceAtLeast(0)
        provider.setText(providerLabels[providerIndex], false)
        provider.setOnItemClickListener { _, _, position, _ ->
            TaskSettings.setWordTtsProvider(this, providerValues[position])
            updateHint()
        }

        val overrideSwitch = findViewById<MaterialSwitch>(R.id.switch_tts_override)
        val groupOverride = findViewById<android.view.View>(R.id.group_tts_override)
        var independent = TaskSettings.wordTtsProvider(this) != TtsEngine.PROVIDER_GLOBAL
        overrideSwitch.isChecked = independent
        groupOverride.visibility = if (independent) android.view.View.VISIBLE else android.view.View.GONE
        overrideSwitch.setOnCheckedChangeListener { _, checked ->
            independent = checked
            groupOverride.visibility = if (checked) android.view.View.VISIBLE else android.view.View.GONE
            if (!checked) {
                // 关闭独立设置：恢复跟随全局
                TaskSettings.setWordTtsProvider(this, TtsEngine.PROVIDER_GLOBAL)
                val i = providerValues.indexOf(TtsEngine.PROVIDER_GLOBAL).coerceAtLeast(0)
                provider.setText(providerLabels[i], false)
                updateHint()
            }
        }

        val valueText = findViewById<TextView>(R.id.text_score_value)
        val slider = findViewById<Slider>(R.id.slider_score)
        val current = TaskSettings.minScore(this).toFloat().coerceIn(50f, 100f)
        slider.value = current
        valueText.text = "${current.toInt()} 分"
        slider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                valueText.text = "${value.toInt()} 分"
                TaskSettings.setMinScore(this, value.toDouble())
                updateHint()
            }
        }

        val review = findViewById<MaterialSwitch>(R.id.switch_review)
        review.isChecked = TaskSettings.reviewAfterComplete(this)
        review.setOnCheckedChangeListener { _, checked ->
            TaskSettings.setReviewAfterComplete(this, checked)
            updateHint()
        }

        val autoSubmit = findViewById<MaterialSwitch>(R.id.switch_submit)
        autoSubmit.isChecked = TaskSettings.autoSubmit(this)
        autoSubmit.setOnCheckedChangeListener { _, checked ->
            TaskSettings.setAutoSubmit(this, checked)
            updateHint()
        }

        val skipDemo = findViewById<MaterialSwitch>(R.id.switch_skip_demo)
        skipDemo.isChecked = TaskSettings.skipDemoWait(this)
        skipDemo.setOnCheckedChangeListener { _, checked ->
            TaskSettings.setSkipDemoWait(this, checked)
            updateHint()
        }

        val arrow = findViewById<MaterialAutoCompleteTextView>(R.id.input_arrow_channel)
        val arrowValues = TaskSettings.ArrowClick.entries
        arrow.setSimpleItems(arrowValues.map { it.label }.toTypedArray())
        arrow.setText(TaskSettings.arrowClick(this).label, false)
        arrow.setOnItemClickListener { _, _, position, _ ->
            TaskSettings.setArrowClick(this, arrowValues[position])
            updateHint()
        }

        updateHint()
    }

    private fun updateHint() {
        findViewById<TextView>(R.id.text_hint).text =
            "当前设置：≥${TaskSettings.minScore(this).toInt()} 分视为通过；" +
                (if (TaskSettings.reviewAfterComplete(this)) "完成后继续往后读" else "完成后停止") +
                (if (TaskSettings.autoSubmit(this)) "；完成后自动提交" else "；不自动提交") +
                (if (TaskSettings.skipDemoWait(this)) "；不等示范读音" else "；等示范读音播完") +
                "；翻页用${TaskSettings.arrowClick(this).label}"
    }

    companion object {
        const val EXTRA_TASK_ID = "task_id"
    }
}
