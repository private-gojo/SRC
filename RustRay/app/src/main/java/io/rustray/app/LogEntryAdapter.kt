package io.rustray.app

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors

class LogEntryAdapter(private val context: Context, private val onLongPress: (String) -> Unit) : RecyclerView.Adapter<LogEntryAdapter.Holder>() {
    private var entries = emptyList<String>()
    init { setHasStableIds(true) }
    fun submit(next: List<String>) {
        val old = entries
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = old.size
            override fun getNewListSize() = next.size
            override fun areItemsTheSame(o: Int, n: Int) = old[o] == next[n]
            override fun areContentsTheSame(o: Int, n: Int) = old[o] == next[n]
        })
        entries = next.toList()
        diff.dispatchUpdatesTo(this)
    }
    override fun getItemId(position: Int): Long {
        val line = entries[position]
        val occurrence = entries.subList(0, position).count { it == line }
        return (line.hashCode().toLong() shl 32) xor occurrence.toLong()
    }
    override fun getItemCount() = entries.size
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val text = TextView(context).apply {
            textSize = 14f; typeface = Typeface.MONOSPACE; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface, ContextCompat.getColor(context, R.color.text)))
        }
        return Holder(text)
    }
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val line = entries[position]; holder.text.text = line
        val ms = Regex("""Ping: (\d+) ms""").find(line)?.groupValues?.get(1)?.toLongOrNull()
        val color = when {
            line.contains("Ping failed", true) -> ContextCompat.getColor(context, R.color.error)
            line.contains("Ping:") && ms != null && ms < 200 -> 0xFF6B8E23.toInt()
            line.contains("Ping:") -> 0xFFA0660F.toInt()
            else -> MaterialColors.getColor(holder.text, com.google.android.material.R.attr.colorOnSurface, ContextCompat.getColor(context, R.color.text))
        }
        holder.text.setTextColor(color)
        holder.text.setOnLongClickListener { onLongPress(line); true }
    }
    private fun dp(v: Int) = (v * context.resources.displayMetrics.density + .5f).toInt()
    class Holder(val text: TextView) : RecyclerView.ViewHolder(text)
}
