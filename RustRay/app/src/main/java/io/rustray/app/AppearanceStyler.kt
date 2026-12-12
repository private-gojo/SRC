package io.rustray.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import androidx.core.content.ContextCompat
import androidx.core.widget.CompoundButtonCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputLayout

object AppearanceStyler {
    fun apply(root: View, context: Context) {
        val accent = AppearancePrefs.accentColor(context)
        val outline = ContextCompat.getColor(context, R.color.outline)
        val surface3 = ContextCompat.getColor(context, R.color.surface_3)
        styleTree(root, accent, outline, surface3)
    }

    private fun styleTree(view: View, accent: Int, outline: Int, surface3: Int) {
        when (view) {
            is MaterialToolbar -> {
                view.navigationIcon?.mutate()?.setTint(accent)
                for (index in 0 until view.menu.size()) {
                    view.menu.getItem(index).icon?.mutate()?.setTint(accent)
                }
            }
            is MaterialButton -> {
                val current = view.backgroundTintList?.defaultColor
                if (view.strokeWidth > 0) {
                    view.strokeColor = ColorStateList.valueOf(accent)
                    view.setTextColor(accent)
                    view.iconTint = ColorStateList.valueOf(accent)
                } else if (current != null && current == surface3) {
                    view.backgroundTintList = ColorStateList.valueOf((accent and 0x00FFFFFF) or 0x26000000)
                    view.setTextColor(accent)
                    view.iconTint = ColorStateList.valueOf(accent)
                } else if (current != null && Color.alpha(current) > 0x20) {
                    view.backgroundTintList = ColorStateList.valueOf(accent)
                    view.setTextColor(Color.WHITE)
                    view.iconTint = ColorStateList.valueOf(Color.WHITE)
                } else {
                    view.setTextColor(accent)
                    view.iconTint = ColorStateList.valueOf(accent)
                }
            }
            is TextInputLayout -> {
                view.setBoxStrokeColorStateList(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                        intArrayOf(accent, outline),
                    ),
                )
                view.setDefaultHintTextColor(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                        intArrayOf(accent, ContextCompat.getColor(view.context, R.color.text_dim)),
                    ),
                )
                view.setEndIconTintList(ColorStateList.valueOf(accent))
            }
            is CompoundButton -> {
                CompoundButtonCompat.setButtonTintList(view, ColorStateList.valueOf(accent))
            }
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                styleTree(view.getChildAt(index), accent, outline, surface3)
            }
        }
    }
}
