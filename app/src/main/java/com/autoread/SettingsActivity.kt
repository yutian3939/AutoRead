package com.autoread

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.MaterialAutoCompleteTextView

class SettingsActivity : AppCompatActivity() {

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

        val fallbackProvider = findViewById<MaterialAutoCompleteTextView>(R.id.input_fallback_provider)
        fallbackProvider.setSimpleItems(providerLabels.toTypedArray())
        val fallbackIndex =
            providerValues.indexOf(TaskSettings.wordFallbackProvider(this)).coerceAtLeast(0)
        fallbackProvider.setText(providerLabels[fallbackIndex], false)
        fallbackProvider.setOnItemClickListener { _, _, position, _ ->
            TaskSettings.setWordFallbackProvider(this, providerValues[position])
            updateHint()
        }

        val fallbackSwitch = findViewById<MaterialSwitch>(R.id.switch_fallback)
        val groupFallback = findViewById<android.view.View>(R.id.group_fallback)
        fallbackSwitch.isChecked = TaskSettings.wordFallbackEnabled(this)
        groupFallback.visibility =
            if (fallbackSwitch.isChecked) android.view.View.VISIBLE else android.view.View.GONE
        fallbackSwitch.setOnCheckedChangeListener { _, checked ->
            TaskSettings.setWordFallbackEnabled(this, checked)
            groupFallback.visibility =
                if (checked) android.view.View.VISIBLE else android.view.View.GONE
            updateHint()
        }

        val fallbackValueText = findViewById<TextView>(R.id.text_fallback_score_value)
        val fallbackSlider = findViewById<Slider>(R.id.slider_fallback_score)
        val fallbackScore = TaskSettings.wordFallbackScore(this).toFloat().coerceIn(0f, 100f)
        fallbackSlider.value = fallbackScore
        fallbackValueText.text = "低于 ${fallbackScore.toInt()} 分触发"
        fallbackSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                fallbackValueText.text = "低于 ${value.toInt()} 分触发"
                TaskSettings.setWordFallbackScore(this, value.toDouble())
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

        updateHint()
    }

    private fun updateHint() {
        findViewById<TextView>(R.id.text_hint).text =
            "当前设置：≥${TaskSettings.minScore(this).toInt()} 分视为通过；" +
                (if (TaskSettings.reviewAfterComplete(this)) "完成后继续往后读" else "完成后停止") +
                (if (TaskSettings.autoSubmit(this)) "；完成后自动提交" else "；不自动提交") +
                (if (TaskSettings.skipDemoWait(this)) "；不等示范读音" else "；等示范读音播完") +
                fallbackHint()
    }

    private fun fallbackHint(): String {
        if (!TaskSettings.wordFallbackEnabled(this)) return "；兜底语音关闭"
        val provider = TaskSettings.wordFallbackProvider(this)
        if (provider == TtsEngine.PROVIDER_GLOBAL) return "；兜底语音未选渠道（不生效）"
        val score = TaskSettings.wordFallbackScore(this).toInt()
        val min = TaskSettings.minScore(this).toInt()
        if (score <= 0 || score >= min) return "；兜底 $score 分无效（需低于通过阈值 $min 分）"
        val label = TtsEngine.PROVIDER_LABELS[TtsEngine.PROVIDER_VALUES.indexOf(provider)]
        return "；低于 $score 分改用「$label」"
    }

    companion object {
        const val EXTRA_TASK_ID = "task_id"
    }
}
