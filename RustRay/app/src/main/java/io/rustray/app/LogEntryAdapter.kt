package io.rustray.app

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.text.SpannableString
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import java.util.ArrayDeque

class LogEntryAdapter(private val context: Context, private val onLongPress: (String) -> Unit) : RecyclerView.Adapter<LogEntryAdapter.Holder>() {
    private var entries = emptyList<String>()
    private var entryIds = LongArray(0)
    private var nextStableId = 1L

    init { setHasStableIds(true) }

    fun submit(next: List<String>) {
        val old = entries
        val oldIds = entryIds
        val reusableIds = HashMap<String, ArrayDeque<Long>>()
        old.forEachIndexed { index, line ->
            reusableIds.getOrPut(line) { ArrayDeque() }.addLast(oldIds[index])
        }
        val nextIds = LongArray(next.size) { index ->
            val available = reusableIds[next[index]]
            if (available != null && available.isNotEmpty()) available.removeFirst() else nextStableId++
        }
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = old.size
            override fun getNewListSize() = next.size
            override fun areItemsTheSame(o: Int, n: Int) = oldIds[o] == nextIds[n]
            override fun areContentsTheSame(o: Int, n: Int) = old[o] == next[n]
        })
        entries = next.toList()
        entryIds = nextIds
        diff.dispatchUpdatesTo(this)
    }

    override fun getItemId(position: Int): Long = entryIds[position]
    override fun getItemCount() = entries.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val text = TextView(context).apply {
            textSize = 14f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface, ContextCompat.getColor(context, R.color.text)))
            highlightColor = Color.TRANSPARENT
            linksClickable = true
        }
        return Holder(text)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val line = entries[position]
        val onSurface = MaterialColors.getColor(holder.text, com.google.android.material.R.attr.colorOnSurface, ContextCompat.getColor(context, R.color.text))
        val onSurfaceVariant = MaterialColors.getColor(holder.text, com.google.android.material.R.attr.colorOnSurfaceVariant, onSurface)
        val background = MaterialColors.getColor(holder.text, android.R.attr.colorBackground, onSurface)
        val primary = MaterialColors.getColor(holder.text, com.google.android.material.R.attr.colorPrimary, onSurface)
        val linkColor = if (ColorUtils.calculateContrast(primary, background) >= 4.5) primary else onSurface
        val failed = line.contains("Ping failed", true)
        val styled = SpannableString(line)

        if (failed) {
            styled.setSpan(ForegroundColorSpan(ContextCompat.getColor(context, R.color.error)), 0, line.length, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else {
            Regex("""(\d+)\s+ms\b""").find(line)?.let { match ->
                val latency = match.groupValues[1].toLongOrNull()
                val colorRes = when {
                    latency == null -> null
                    latency <= 150L -> R.color.ping_success
                    latency < 300L -> R.color.warning
                    else -> R.color.error
                }
                colorRes?.let {
                    styled.setSpan(
                        ForegroundColorSpan(ContextCompat.getColor(context, it)),
                        match.range.first,
                        match.range.last + 1,
                        SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }
        }

        addLinks(styled, line, linkColor)
        Regex("""^\[\d{2}:\d{2}:\d{2}\]""").find(line)?.let { timestamp ->
            styled.setSpan(
                ForegroundColorSpan(onSurfaceVariant),
                timestamp.range.first,
                timestamp.range.last + 1,
                SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        holder.text.text = styled
        holder.text.movementMethod = if (styled.getSpans(0, styled.length, ClickableSpan::class.java).isNotEmpty()) {
            LinkMovementMethod.getInstance()
        } else {
            null
        }
        holder.text.setOnLongClickListener { onLongPress(line); true }
    }

    private fun addLinks(text: SpannableString, line: String, color: Int) {
        data class Link(val start: Int, val end: Int, val value: String)
        val candidates = mutableListOf<Link>()

        URL_PATTERN.findAll(line).forEach { match ->
            var end = match.range.last + 1
            while (end > match.range.first && line[end - 1] in ".,;:!?)]}") end--
            if (end > match.range.first) candidates += Link(match.range.first, end, line.substring(match.range.first, end))
        }
        IPV4_PATTERN.findAll(line).forEach { match ->
            candidates += Link(match.range.first, match.range.last + 1, match.value)
        }
        DOMAIN_PATTERN.findAll(line).forEach { match ->
            if (!isPackageIdentifier(match.value)) {
                candidates += Link(match.range.first, match.range.last + 1, match.value)
            }
        }

        var lastEnd = -1
        candidates.sortedWith(compareBy<Link> { it.start }.thenByDescending { it.end - it.start }).forEach { link ->
            if (link.start < lastEnd) return@forEach
            text.setSpan(object : ClickableSpan() {
                override fun onClick(widget: View) {
                    val target = if (link.value.startsWith("http://", true) || link.value.startsWith("https://", true)) {
                        link.value
                    } else {
                        "https://${link.value}"
                    }
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }

                override fun updateDrawState(ds: TextPaint) {
                    ds.color = color
                    ds.isUnderlineText = true
                }
            }, link.start, link.end, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
            lastEnd = link.end
        }
    }

    private fun isPackageIdentifier(value: String): Boolean {
        val labels = value.substringBefore(':').split('.')
        return labels.size >= 3 && labels.first().lowercase() in PACKAGE_PREFIXES
    }

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density + .5f).toInt()

    class Holder(val text: TextView) : RecyclerView.ViewHolder(text)

    companion object {
        private val URL_PATTERN = Regex("""(?i)\bhttps?://[^\s<>"']+""")
        private val IPV4_PATTERN = Regex("""(?<![\w.])(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(?:\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}(?![\w.])""")
        private val DOMAIN_PATTERN = Regex("""(?i)(?<![@\w.-])(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}(?::\d{1,5})?(?![\w.-])""")
        private val PACKAGE_PREFIXES = setOf("com", "org", "net", "io", "dev", "app", "edu", "gov", "androidx", "android", "javax", "sun", "kotlin", "java")
    }
}
