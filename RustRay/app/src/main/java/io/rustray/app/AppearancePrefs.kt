package io.rustray.app

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

object AppearancePrefs {
    private const val FILE = "rustray.appearance"
    private const val KEY_MODE = "theme_mode"
    private const val KEY_ACCENT = "accent_color"

    data class Accent(val name: String, val hex: Long)

    val accents = listOf(
        Accent("Navy", 0xFF344B8E), Accent("Amber", 0xFFE18A26),
        Accent("Crimson", 0xFFC6284B), Accent("Lime", 0xFF91B83E),
        Accent("Tangerine", 0xFFE87832), Accent("Emerald", 0xFF16A875),
        Accent("Royal Blue", 0xFF3478D4), Accent("Sky Blue", 0xFF36A9E8),
        Accent("Azure", 0xFF168AAD), Accent("Ocean Blue", 0xFF258FC5),
        Accent("Cyan", 0xFF16AFC0),
        Accent("Turquoise", 0xFF16A995), Accent("Jade", 0xFF43A85D),
        Accent("Ruby", 0xFFD64F72), Accent("Rose", 0xFFE36B91),
        Accent("Magenta", 0xFFC44DBB), Accent("Bubblegum", 0xFFF06FA9),
        Accent("Violet", 0xFF925CFF), Accent("Amethyst", 0xFF8F5CC2),
        Accent("Royal Purple", 0xFF7952D6), Accent("Coral", 0xFFE36D55),
        Accent("Gold", 0xFFD6A12D), Accent("Peach", 0xFFF2A078),
        Accent("Mint", 0xFF52B788), Accent("Indigo", 0xFF5367D9),
        Accent("Forest", 0xFF32845B), Accent("Berry", 0xFFA94385),
        Accent("Lavender", 0xFFA47BE8), Accent("Plum", 0xFFA052A0),
        Accent("Golden Green", 0xFFA6A832), Accent("Lemon", 0xFFE6C84F),
        Accent("Olive", 0xFF7D8F32),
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
        val background = com.google.android.material.color.MaterialColors.getColor(
            context,
            android.R.attr.colorBackground,
            androidx.core.content.ContextCompat.getColor(context, R.color.bg),
        )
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

    fun applySystemDynamicColors(activity: androidx.appcompat.app.AppCompatActivity) {
        if (accentIndex(activity) == -1 &&
            com.google.android.material.color.DynamicColors.isDynamicColorAvailable()
        ) {
            activity.theme.applyStyle(
                com.google.android.material.R.style.ThemeOverlay_Material3_DynamicColors_DayNight,
                true,
            )
            activity.theme.applyStyle(
                R.style.ThemeOverlay_RustRay_System,
                true,
            )
        }
    }

    fun applyMode(context: Context) {
        AppCompatDelegate.setDefaultNightMode(when (mode(context)) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        })
    }
}
