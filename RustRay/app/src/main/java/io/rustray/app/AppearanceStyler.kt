package io.rustray.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.CheckedTextView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.widget.CompoundButtonCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputLayout

object AppearanceStyler {
    fun applyDialog(dialog: AlertDialog, context: Context) {
        val surface = com.google.android.material.color.MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorSurface,
            ContextCompat.getColor(context, R.color.surface),
        )
        dialog.window?.setBackgroundDrawable(
            InsetDrawable(
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 24f * context.resources.displayMetrics.density
                    setColor(surface)
                },
                (16f * context.resources.displayMetrics.density).toInt(),
            ),
        )
        val accent = AppearancePrefs.accessibleAccent(context, surface)
        val onSurface = com.google.android.material.color.MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorOnSurface,
            ContextCompat.getColor(context, R.color.text),
        )

        listOf(
            AlertDialog.BUTTON_POSITIVE,
            AlertDialog.BUTTON_NEGATIVE,
            AlertDialog.BUTTON_NEUTRAL,
        ).forEach { which ->
            dialog.getButton(which)?.setTextColor(accent)
        }

        dialog.window?.decorView?.let { apply(it, context) }
        dialog.listView?.let { list ->
            fun styleItem(item: View) {
                when (item) {
                    is CheckedTextView -> {
                        item.setTextColor(onSurface)
                        item.checkMarkTintList = ColorStateList.valueOf(accent)
                    }
                    is TextView -> item.setTextColor(onSurface)
                }
            }
            list.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                override fun onChildViewAdded(parent: View?, child: View?) {
                    child?.let(::styleItem)
                }

                override fun onChildViewRemoved(parent: View?, child: View?) = Unit
            })
            list.post {
                for (index in 0 until list.childCount) {
                    styleItem(list.getChildAt(index))
                }
            }
        }
    }
    fun apply(root: View, context: Context) {
        val accent = AppearancePrefs.accentColor(context)
        val outline = ContextCompat.getColor(context, R.color.outline)
        val surface = com.google.android.material.color.MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorSurface,
            ContextCompat.getColor(context, R.color.surface),
        )
        val isDark = (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        styleTree(root, accent, outline, surface, isDark)
    }

    private fun styleTree(view: View, accent: Int, outline: Int, surface: Int, isDark: Boolean) {
        when (view) {
            is MaterialToolbar -> {
                val pageBackground = com.google.android.material.color.MaterialColors.getColor(
                    view,
                    android.R.attr.colorBackground,
                    ContextCompat.getColor(view.context, R.color.bg),
                )
                val iconColor = AppearancePrefs.accessibleAccent(view.context, pageBackground)
                view.navigationIcon?.mutate()?.setTint(iconColor)
                for (index in 0 until view.menu.size()) {
                    view.menu.getItem(index).icon?.mutate()?.setTint(iconColor)
                }
            }
            is MaterialButton -> {
                val current = view.backgroundTintList?.defaultColor
                val buttonSurface = com.google.android.material.color.MaterialColors.getColor(
                    view,
                    com.google.android.material.R.attr.colorSurface,
                    surface,
                )
                if (view.strokeWidth > 0) {
                    val readableAccent = AppearancePrefs.accessibleAccent(view.context, buttonSurface)
                    view.strokeColor = ColorStateList.valueOf(accent)
                    view.setTextColor(readableAccent)
                    view.iconTint = ColorStateList.valueOf(readableAccent)
                } else if (current != null && Color.alpha(current) > 0x20) {
                    val onAccent = AppearancePrefs.contrastForeground(accent)
                    view.backgroundTintList = ColorStateList.valueOf(accent)
                    view.setTextColor(onAccent)
                    view.iconTint = ColorStateList.valueOf(onAccent)
                } else {
                    val readableAccent = AppearancePrefs.accessibleAccent(view.context, buttonSurface)
                    view.setTextColor(readableAccent)
                    view.iconTint = ColorStateList.valueOf(readableAccent)
                }
            }
            is TextInputLayout -> {
                val readableAccent = AppearancePrefs.accessibleAccent(view.context, surface)
                view.setBoxStrokeColorStateList(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                        intArrayOf(readableAccent, outline),
                    ),
                )
                view.setDefaultHintTextColor(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                        intArrayOf(readableAccent, ContextCompat.getColor(view.context, R.color.text_dim)),
                    ),
                )
                view.setEndIconTintList(ColorStateList.valueOf(readableAccent))
            }
            is MaterialSwitch -> {
                val checked = intArrayOf(android.R.attr.state_checked)
                val unchecked = intArrayOf()
                val onAccent = if (AppearancePrefs.hasActiveAccent(view.context)) {
                    AppearancePrefs.contrastForeground(accent)
                } else {
                    com.google.android.material.color.MaterialColors.getColor(
                        view,
                        com.google.android.material.R.attr.colorOnPrimary,
                        Color.WHITE,
                    )
                }
                val offThumb = com.google.android.material.color.MaterialColors.getColor(
                    view,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    ContextCompat.getColor(view.context, R.color.text_dim),
                )
                val surfaceVariant = com.google.android.material.color.MaterialColors.getColor(
                    view,
                    com.google.android.material.R.attr.colorSurfaceVariant,
                    outline,
                )
                view.setThumbTintList(
                    ColorStateList(
                        arrayOf(checked, unchecked),
                        intArrayOf(onAccent, offThumb),
                    ),
                )
                view.setTrackTintList(
                    ColorStateList(
                        arrayOf(checked, unchecked),
                        intArrayOf(accent, surfaceVariant),
                    ),
                )
            }
            is CompoundButton -> {
                CompoundButtonCompat.setButtonTintList(view, ColorStateList.valueOf(accent))
            }
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                styleTree(view.getChildAt(index), accent, outline, surface, isDark)
            }
        }
    }
}
