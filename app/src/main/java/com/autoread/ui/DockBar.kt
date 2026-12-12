package com.autoread.ui

import com.autoread.R
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.util.AttributeSet
import android.view.LayoutInflater
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * 底部 dock：主页 / 语言模型 / TTS / 关于。
 *
 * 各页面在布局里 include 同一个 view_dock，并在 onCreate 里调用 select(Tab.X)；
 * 点击后以 REORDER_TO_FRONT + SINGLE_TOP 打开目标页面，避免堆栈越叠越深。
 */
class DockBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    enum class Tab { HOME, LLM, TTS, ABOUT }

    private data class Item(val icon: ImageView, val label: TextView)

    private val items = LinkedHashMap<Tab, Item>()

    init {
        orientation = HORIZONTAL
        LayoutInflater.from(context).inflate(R.layout.view_dock, this, true)

        items[Tab.HOME] = Item(
            findViewById(R.id.dock_home_icon),
            findViewById(R.id.dock_home_label)
        )
        items[Tab.LLM] = Item(
            findViewById(R.id.dock_llm_icon),
            findViewById(R.id.dock_llm_label)
        )
        items[Tab.TTS] = Item(
            findViewById(R.id.dock_tts_icon),
            findViewById(R.id.dock_tts_label)
        )
        items[Tab.ABOUT] = Item(
            findViewById(R.id.dock_about_icon),
            findViewById(R.id.dock_about_label)
        )

        findViewById<LinearLayout>(R.id.dock_home).setOnClickListener { open(Tab.HOME) }
        findViewById<LinearLayout>(R.id.dock_llm).setOnClickListener { open(Tab.LLM) }
        findViewById<LinearLayout>(R.id.dock_tts).setOnClickListener { open(Tab.TTS) }
        findViewById<LinearLayout>(R.id.dock_about).setOnClickListener { open(Tab.ABOUT) }
    }

    fun select(tab: Tab) {
        val active = ContextCompat.getColor(context, R.color.dock_active)
        val inactive = ContextCompat.getColor(context, R.color.dock_inactive)
        items.forEach { (t, item) ->
            val color = if (t == tab) active else inactive
            item.icon.imageTintList = ColorStateList.valueOf(color)
            item.label.setTextColor(color)
        }
    }

    private fun open(tab: Tab) {
        val target = when (tab) {
            Tab.HOME -> MainActivity::class.java
            Tab.LLM -> LlmSettingsActivity::class.java
            Tab.TTS -> TtsSettingsActivity::class.java
            Tab.ABOUT -> AboutActivity::class.java
        }
        val ctx = context
        if (ctx is Activity && ctx::class.java == target) return
        ctx.startActivity(
            Intent(ctx, target).addFlags(
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
        )
        @Suppress("DEPRECATION")
        (ctx as? Activity)?.overridePendingTransition(0, 0)
    }
}
