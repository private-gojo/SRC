package io.rustray.app

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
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
        val line = entries[position]
        val onSurface = MaterialColors.getColor(holder.text, com.google.android.material.R.attr.colorOnSurface, ContextCompat.getColor(context, R.color.text))
        val failed = line.contains("Ping failed", true)
        val styled = SpannableString(line)
        if (failed) {
            holder.text.setTextColor(ContextCompat.getColor(context, R.color.error))
        } else {
            holder.text.setTextColor(onSurface)
            Regex("""(\d+)\s+ms\b""").find(line)?.let { match ->
                val latency = match.groupValues[1].toLongOrNull()
                val colorRes = when {
                    latency == null -> return@let
                    latency <= 150L -> R.color.ping_success
                    latency < 300L -> R.color.warning
                    else -> R.color.error
                }
                styled.setSpan(
                    ForegroundColorSpan(ContextCompat.getColor(context, colorRes)),
                    match.range.first,
                    match.range.last + 1,
                    SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        holder.text.text = styled
        holder.text.setOnLongClickListener { onLongPress(line); true }
    }
    private fun dp(v: Int) = (v * context.resources.displayMetrics.density + .5f).toInt()
    class Holder(val text: TextView) : RecyclerView.ViewHolder(text)
}
