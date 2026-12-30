package io.rustray.app

import android.view.LayoutInflater
import android.view.Menu
import androidx.appcompat.widget.PopupMenu
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView

class ProfileAdapter(
    private val onSelect: (Profile) -> Unit,
    private val onEdit: (Profile) -> Unit,
    private val onShare: (Profile) -> Unit,
    private val onDelete: (Profile) -> Unit,
) : RecyclerView.Adapter<ProfileAdapter.Holder>() {

    private var items: List<Profile> = emptyList()
    private var selectedId: String? = null
    private var gridMode: Boolean = false
    private val pingResults = mutableMapOf<String, Pair<PingStatus, Long?>>()

    enum class PingStatus { SUCCESS, TIMEOUT, ERROR }

    fun setPingResult(profileId: String, status: PingStatus, latencyMs: Long? = null) {
        val result = status to latencyMs
        if (pingResults[profileId] == result) return
        pingResults[profileId] = result
        val position = items.indexOfFirst { it.id == profileId }
        if (position >= 0) notifyItemChanged(position)
    }

    fun clearPingResult(profileId: String) {
        if (pingResults.remove(profileId) == null) return
        val position = items.indexOfFirst { it.id == profileId }
        if (position >= 0) notifyItemChanged(position)
    }

    fun submit(profiles: List<Profile>, selected: String?, isGrid: Boolean) {
        items = profiles
        selectedId = selected
        gridMode = isGrid
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_profile, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position], gridMode)
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val card: MaterialCardView = view.findViewById(R.id.cardProfile)
        private val selectedBar: View = view.findViewById(R.id.viewSelectedBar)
        private val name: TextView = view.findViewById(R.id.tvName)
        private val protocol: TextView = view.findViewById(R.id.tvProtocol)
        private val subtitle: TextView = view.findViewById(R.id.tvSubtitle)
        private val edit: ImageButton = view.findViewById(R.id.btnEdit)
        private val share: ImageButton = view.findViewById(R.id.btnShare)
        private val delete: ImageButton = view.findViewById(R.id.btnDelete)
        private val more: TextView = view.findViewById(R.id.btnMore)
        private val pingBadge: TextView = view.findViewById(R.id.tvPingBadge)

        fun bind(profile: Profile, isGrid: Boolean) {
            val context = itemView.context
            val isSelected = profile.id == selectedId
            val expired = profile.isExpired()

            name.text = profile.name
            name.isSingleLine = true
            name.ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
            name.marqueeRepeatLimit = -1
            name.isSelected = true
            protocol.text = profile.protocol.label

            val pingResult = pingResults[profile.id] ?: if (profile.pingTested) {
                when (profile.pingStatus) {
                    "success" -> PingStatus.SUCCESS to profile.pingLatencyMs
                    "timeout" -> PingStatus.TIMEOUT to null
                    else -> PingStatus.ERROR to null
                }
            } else null
            if (pingResult == null) {
                pingBadge.visibility = View.GONE
            } else {
                val (status, latencyMs) = pingResult
                val backgroundColor = when (status) {
                    PingStatus.SUCCESS -> android.graphics.Color.parseColor("#6B7F14")
                    PingStatus.TIMEOUT -> android.graphics.Color.parseColor("#A0660F")
                    PingStatus.ERROR -> android.graphics.Color.parseColor("#A11212")
                }
                pingBadge.text = when (status) {
                    PingStatus.SUCCESS -> "${latencyMs ?: 0} ms"
                    PingStatus.TIMEOUT -> "timeout"
                    PingStatus.ERROR -> "error"
                }
                pingBadge.setTextColor(android.graphics.Color.parseColor("#E6FFFFFF"))
                val density = context.resources.displayMetrics.density
                val topRightCorner = 14f * density
                val bottomLeftCorner = 8f * density
                pingBadge.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    setColor(backgroundColor)
                    cornerRadii = floatArrayOf(
                        0f, 0f,
                        topRightCorner, topRightCorner,
                        0f, 0f,
                        bottomLeftCorner, bottomLeftCorner,
                    )
                }
                pingBadge.visibility = View.VISIBLE
            }

            subtitle.text = when {
                expired -> context.getString(R.string.badge_expired)
                profile.rrLockServer -> context.getString(R.string.badge_locked)
                else -> buildString {
                    if (profile.rrLockPayload) append(context.getString(R.string.badge_locked))
                    if (profile.plaintext) {
                        if (isNotEmpty()) append(" · ")
                        append(context.getString(R.string.badge_no_tls))
                    }
                }
            }
            subtitle.visibility = if (subtitle.text.isNullOrEmpty()) View.GONE else View.VISIBLE
            subtitle.setTextColor(
                if (expired) {
                    com.google.android.material.color.MaterialColors.getColor(
                        context,
                        com.google.android.material.R.attr.colorError,
                        ContextCompat.getColor(context, R.color.error),
                    )
                } else {
                    com.google.android.material.color.MaterialColors.getColor(
                        context,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                        ContextCompat.getColor(context, R.color.text_dim),
                    )
                },
            )

            selectedBar.visibility = if (isSelected) View.VISIBLE else View.INVISIBLE
            selectedBar.backgroundTintList = android.content.res.ColorStateList.valueOf(AppearancePrefs.accentColor(context))
            card.strokeColor = if (isSelected) AppearancePrefs.accentColor(context) else com.google.android.material.color.MaterialColors.getColor(
                context,
                com.google.android.material.R.attr.colorOutline,
                ContextCompat.getColor(context, R.color.outline),
            )
            val cardColor = if (isSelected) {
                AppearancePrefs.adaptiveTint(context)
            } else {
                com.google.android.material.color.MaterialColors.getColor(
                    context,
                    com.google.android.material.R.attr.colorSurface,
                    ContextCompat.getColor(context, R.color.surface),
                )
            }
            card.setCardBackgroundColor(cardColor)
            protocol.setTextColor(AppearancePrefs.accessibleAccent(context, cardColor))

            card.setOnClickListener { onSelect(profile) }
            val isLocked = profile.isRrLocked
            edit.visibility = if (!isGrid && !isLocked) View.VISIBLE else View.GONE
            share.visibility = if (!isGrid && !isLocked) View.VISIBLE else View.GONE
            delete.visibility = if (isGrid) View.GONE else View.VISIBLE
            more.visibility = if (isGrid) View.VISIBLE else View.GONE

            if (!isLocked) {
                edit.setOnClickListener { onEdit(profile) }
                share.setOnClickListener { onShare(profile) }
            }
            delete.setOnClickListener { onDelete(profile) }
            more.setOnClickListener {
                val popup = PopupMenu(context, more)
                if (!isLocked) {
                    popup.menu.add(Menu.NONE, 1, 0, R.string.profile_action_edit)
                    popup.menu.add(Menu.NONE, 2, 1, R.string.nav_share)
                }
                popup.menu.add(Menu.NONE, 3, 2, R.string.delete)
                popup.setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        1 -> onEdit(profile)
                        2 -> onShare(profile)
                        3 -> onDelete(profile)
                        else -> return@setOnMenuItemClickListener false
                    }
                    true
                }
                popup.show()
            }
        }
    }
}
