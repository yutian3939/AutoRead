package com.autoread

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton

class TaskAdapter(
    private val tasks: List<AutomationTask>,
    private val onToggle: (AutomationTask) -> Unit,
    private val onLog: (AutomationTask) -> Unit,
    private val onSettings: (AutomationTask) -> Unit,
    private val onSelect: (AutomationTask) -> Unit
) : RecyclerView.Adapter<TaskAdapter.VH>() {

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.task_title)
        val desc: TextView = view.findViewById(R.id.task_desc)
        val status: TextView = view.findViewById(R.id.task_status)
        val toggle: MaterialButton = view.findViewById(R.id.task_toggle)
        val log: MaterialButton = view.findViewById(R.id.task_log)
        val settings: MaterialButton = view.findViewById(R.id.task_settings)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_task, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val task = tasks[position]
        holder.title.text = task.title
        val selected = task.id == selectedTaskId
        // 所有卡片保持正常亮度，选中态用描边 + 稍粗的高亮表示
        holder.itemView.alpha = 1f
        val card = holder.itemView as com.google.android.material.card.MaterialCardView
        if (selected) {
            card.strokeWidth = (3 * holder.itemView.resources.displayMetrics.density).toInt()
            card.strokeColor = androidx.core.content.ContextCompat.getColor(
                holder.itemView.context, R.color.m3_primary
            )
        } else {
            card.strokeWidth = (1 * holder.itemView.resources.displayMetrics.density).toInt()
            card.strokeColor = androidx.core.content.ContextCompat.getColor(
                holder.itemView.context, R.color.card_stroke_idle
            )
        }
        holder.desc.text = task.description
        val running = task.isRunning()
        holder.status.text = if (running) "运行中" else "已停止"
        holder.status.setTextColor(
            if (running) androidx.core.content.ContextCompat.getColor(holder.itemView.context, R.color.ok_green)
            else androidx.core.content.ContextCompat.getColor(holder.itemView.context, R.color.m3_on_surface_variant)
        )
        holder.toggle.text = if (running) "停止" else "开始"
        holder.toggle.setOnClickListener { onToggle(task) }
        holder.log.setOnClickListener { onLog(task) }
        holder.settings.setOnClickListener { onSettings(task) }
        // 点卡片本身：选定这个任务
        holder.itemView.setOnClickListener { onSelect(task) }
    }

    /** 当前被选中的任务 id：悬浮窗的「开始」执行它。 */
    var selectedTaskId: String? = null

    override fun getItemCount(): Int = tasks.size

    fun refresh() = notifyDataSetChanged()
}
