package com.autoread

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider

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

        updateHint()
    }

    private fun updateHint() {
        findViewById<TextView>(R.id.text_hint).text =
            "当前设置：≥${TaskSettings.minScore(this).toInt()} 分视为通过；" +
                (if (TaskSettings.reviewAfterComplete(this)) "完成后回读低分词" else "完成后停止") +
                (if (TaskSettings.autoSubmit(this)) "；完成后自动提交" else "；不自动提交")
    }

    companion object {
        const val EXTRA_TASK_ID = "task_id"
    }
}
