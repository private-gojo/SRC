package io.rustray.app

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

object AppearancePrefs {
    private const val FILE = "rustray.appearance"
    private const val KEY_MODE = "theme_mode"
    private const val KEY_ACCENT = "accent_color"

    data class Accent(val name: String, val hex: Long)

    val accents = listOf(
        Accent("Royal Purple", 0xFF7952D6), Accent("Violet", 0xFF925CFF),
        Accent("Lavender", 0xFFA47BE8), Accent("Plum", 0xFFA052A0),
        Accent("Indigo", 0xFF5367D9), Accent("Royal Blue", 0xFF3478D4),
        Accent("Ocean Blue", 0xFF258FC5), Accent("Sky Blue", 0xFF36A9E8),
        Accent("Cyan", 0xFF16AFC0), Accent("Turquoise", 0xFF16A995),
        Accent("Emerald", 0xFF16A875), Accent("Jade", 0xFF43A85D),
        Accent("Mint", 0xFF52B788), Accent("Forest", 0xFF32845B),
        Accent("Lime", 0xFF91B83E), Accent("Golden Green", 0xFFA6A832),
        Accent("Gold", 0xFFD6A12D), Accent("Amber", 0xFFE18A26),
        Accent("Tangerine", 0xFFE87832), Accent("Coral", 0xFFE36D55),
        Accent("Ruby", 0xFFD64F72), Accent("Rose", 0xFFE36B91),
        Accent("Magenta", 0xFFC44DBB), Accent("Berry", 0xFFA94385),
        Accent("Bubblegum", 0xFFF06FA9), Accent("Crimson", 0xFFC6284B),
        Accent("Peach", 0xFFF2A078), Accent("Lemon", 0xFFE6C84F),
        Accent("Olive", 0xFF7D8F32), Accent("Azure", 0xFF168AAD),
        Accent("Navy", 0xFF344B8E), Accent("Amethyst", 0xFF8F5CC2),
    )

    fun mode(context: Context): String =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_MODE, "system") ?: "system"

    fun accentIndex(context: Context): Int =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY_ACCENT, -1).coerceIn(-1, accents.lastIndex)

    fun accentColor(context: Context): Int {
        val index = accentIndex(context)
        return if (index < 0) com.google.android.material.color.MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorPrimary,
            androidx.core.content.ContextCompat.getColor(context, R.color.primary),
        ) else accents[index].hex.toInt()
    }

    fun adaptiveTint(context: Context, fraction: Float = 0.90f): Int {
        val color = accentColor(context)
        val isDark = (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val background = androidx.core.content.ContextCompat.getColor(context, if (isDark) R.color.bg else android.R.color.white)
        val amount = fraction.coerceIn(0f, 1f)
        val inverse = 1f - amount
        return android.graphics.Color.rgb(
            (android.graphics.Color.red(color) * inverse + android.graphics.Color.red(background) * amount).toInt(),
            (android.graphics.Color.green(color) * inverse + android.graphics.Color.green(background) * amount).toInt(),
            (android.graphics.Color.blue(color) * inverse + android.graphics.Color.blue(background) * amount).toInt(),
        )
    }

    fun saveMode(context: Context, mode: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY_MODE, mode).apply()
    }

    fun saveAccent(context: Context, index: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(KEY_ACCENT, index).apply()
    }

    fun applyMode(context: Context) {
        AppCompatDelegate.setDefaultNightMode(when (mode(context)) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        })
    }
}
