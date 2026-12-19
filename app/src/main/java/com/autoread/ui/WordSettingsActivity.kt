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

        val retryValue = findViewById<TextView>(R.id.text_retry_value)
        val retrySlider = findViewById<Slider>(R.id.slider_retry)
        val retryCurrent = TaskSettings.wordRetryCount(this).toFloat()
        retrySlider.value = retryCurrent
        retryValue.text = "${retryCurrent.toInt()} 次"

        val altRetryStartValue = findViewById<TextView>(R.id.text_alt_retry_start_value)
        val altRetryStartSlider = findViewById<Slider>(R.id.slider_alt_retry_start)
        // 起始次数上限跟随「最多尝试次数」：N=3 时 K 只能取 2~3
        fun applyRetryStartBounds(n: Int) {
            val maxStart = n.coerceAtLeast(2)
            val saved = TaskSettings.wordAltRetryStart(this)
            val clamped = saved.coerceIn(2, maxStart)
            if (clamped != saved) TaskSettings.setWordAltRetryStart(this, clamped)
            // Slider 要求 valueTo > valueFrom(=2)，N<3 时滑轨至少铺到 3 并禁用
            val sliderMax = maxStart.coerceAtLeast(3).toFloat()
            if (altRetryStartSlider.value > sliderMax) altRetryStartSlider.value = sliderMax
            altRetryStartSlider.valueTo = sliderMax
            altRetryStartSlider.value = clamped.toFloat()
            altRetryStartSlider.isEnabled = n >= 2
            altRetryStartValue.text = "第 ${altRetryStartSlider.value.toInt()} 次"
        }
        applyRetryStartBounds(TaskSettings.wordRetryCount(this))
        altRetryStartSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                altRetryStartValue.text = "第 ${value.toInt()} 次"
                TaskSettings.setWordAltRetryStart(this, value.toInt())
                updateHint()
            }
        }
        retrySlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                retryValue.text = "${value.toInt()} 次"
                TaskSettings.setWordRetryCount(this, value.toInt())
                applyRetryStartBounds(value.toInt())
                updateHint()
            }
        }

        val altProvider = findViewById<MaterialAutoCompleteTextView>(R.id.input_alt_tts_provider)
        val altLabels = listOf("未选择") + TtsEngine.PROVIDER_LABELS
        altProvider.setSimpleItems(altLabels.toTypedArray())
        altProvider.setText(altProviderLabel(), false)
        altProvider.setOnItemClickListener { _, _, position, _ ->
            val value = if (position == 0) "" else TtsEngine.PROVIDER_VALUES[position - 1]
            TaskSettings.setWordAltProvider(this, value)
            updateHint()
        }

        val altRetry = findViewById<MaterialSwitch>(R.id.switch_alt_retry)
        altRetry.isChecked = TaskSettings.wordAltOnRetry(this)
        altRetry.setOnCheckedChangeListener { _, checked ->
            TaskSettings.setWordAltOnRetry(this, checked)
            updateHint()
        }

        val altLow = findViewById<MaterialSwitch>(R.id.switch_alt_low_score)
        altLow.isChecked = TaskSettings.wordAltOnLowScore(this)
        altLow.setOnCheckedChangeListener { _, checked ->
            TaskSettings.setWordAltOnLowScore(this, checked)
            updateHint()
        }

        val lowValue = findViewById<TextView>(R.id.text_alt_low_score_value)
        val lowSlider = findViewById<Slider>(R.id.slider_alt_low_score)
        val lowCurrent = TaskSettings.wordAltLowScore(this).toFloat()
        lowSlider.value = lowCurrent
        lowValue.text = "${lowCurrent.toInt()} 分"
        lowSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                lowValue.text = "${value.toInt()} 分"
                TaskSettings.setWordAltLowScore(this, value.toDouble())
                updateHint()
            }
        }

        updateHint()
    }

    private fun altProviderLabel(): String {
        val saved = TaskSettings.wordAltProvider(this)
        return if (saved.isBlank()) "未选择" else TtsEngine.labelOf(saved)
    }

    private fun updateHint() {
        findViewById<TextView>(R.id.text_hint).text =
            "当前设置：≥${TaskSettings.minScore(this).toInt()} 分视为通过；" +
                (if (TaskSettings.reviewAfterComplete(this)) "完成后继续往后读" else "完成后停止") +
                (if (TaskSettings.autoSubmit(this)) "；完成后自动提交" else "；不自动提交") +
                (if (TaskSettings.skipDemoWait(this)) "；不等示范读音" else "；等示范读音播完") +
                "；翻页用${TaskSettings.arrowClick(this).label}" +
                "；最多尝试 ${TaskSettings.wordRetryCount(this)} 次" +
                "；备用渠道=${altProviderLabel()}" +
                "（重读切换=${if (TaskSettings.wordAltOnRetry(this)) "开" else "关"}，第" +
                minOf(TaskSettings.wordAltRetryStart(this), TaskSettings.wordRetryCount(this)).coerceAtLeast(2) +
                "次起）" +
                (if (TaskSettings.wordAltOnLowScore(this)) {
                    "（低于 ${TaskSettings.wordAltLowScore(this).toInt()} 分启用）"
                } else "（低分重读关闭）")
    }

    companion object {
        const val EXTRA_TASK_ID = "task_id"
    }
}
