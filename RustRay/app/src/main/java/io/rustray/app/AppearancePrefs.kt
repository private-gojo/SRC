package io.rustray.app

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.color.MaterialColors

object AppearancePrefs {
    private const val FILE = "rustray.appearance"
    private const val KEY_MODE = "theme_mode"
    private const val KEY_ACCENT = "accent_color"

    data class Accent(val name: String, val hex: Long)

    val accents = listOf(
        Accent("Navy", 0xFF344B8E),
        Accent("Amber", 0xFFE18A26),
        Accent("Crimson", 0xFFC6284B),
        Accent("Lime", 0xFF91B83E),
        Accent("Tangerine", 0xFFE87832),
        Accent("Emerald", 0xFF16A875),
        Accent("Royal Blue", 0xFF3478D4),
        Accent("Sky Blue", 0xFF36A9E8),
        Accent("Azure", 0xFF168AAD),
        Accent("Ocean Blue", 0xFF258FC5),
        Accent("Cyan", 0xFF16AFC0),
        Accent("Turquoise", 0xFF16A995),
        Accent("Jade", 0xFF43A85D),
        Accent("Ruby", 0xFFD64F72),
        Accent("Rose", 0xFFE36B91),
        Accent("Magenta", 0xFFC44DBB),
        Accent("Bubblegum", 0xFFF06FA9),
        Accent("Violet", 0xFF925CFF),
        Accent("Amethyst", 0xFF8F5CC2),
        Accent("Royal Purple", 0xFF7952D6),
        Accent("Coral", 0xFFE36D55),
        Accent("Gold", 0xFFD6A12D),
        Accent("Peach", 0xFFF2A078),
        Accent("Mint", 0xFF52B788),
        Accent("Indigo", 0xFF5367D9),
        Accent("Forest", 0xFF32845B),
        Accent("Berry", 0xFFA94385),
        Accent("Lavender", 0xFFA47BE8),
        Accent("Plum", 0xFFA052A0),
        Accent("Golden Green", 0xFFA6A832),
        Accent("Lemon", 0xFFE6C84F),
        Accent("Olive", 0xFF7D8F32)
    )

    private val accentStyles = intArrayOf(
        R.style.ThemeOverlay_RustRay_Accent0,
        R.style.ThemeOverlay_RustRay_Accent1,
        R.style.ThemeOverlay_RustRay_Accent2,
        R.style.ThemeOverlay_RustRay_Accent3,
        R.style.ThemeOverlay_RustRay_Accent4,
        R.style.ThemeOverlay_RustRay_Accent5,
        R.style.ThemeOverlay_RustRay_Accent6,
        R.style.ThemeOverlay_RustRay_Accent7,
        R.style.ThemeOverlay_RustRay_Accent8,
        R.style.ThemeOverlay_RustRay_Accent9,
        R.style.ThemeOverlay_RustRay_Accent10,
        R.style.ThemeOverlay_RustRay_Accent11,
        R.style.ThemeOverlay_RustRay_Accent12,
        R.style.ThemeOverlay_RustRay_Accent13,
        R.style.ThemeOverlay_RustRay_Accent14,
        R.style.ThemeOverlay_RustRay_Accent15,
        R.style.ThemeOverlay_RustRay_Accent16,
        R.style.ThemeOverlay_RustRay_Accent17,
        R.style.ThemeOverlay_RustRay_Accent18,
        R.style.ThemeOverlay_RustRay_Accent19,
        R.style.ThemeOverlay_RustRay_Accent20,
        R.style.ThemeOverlay_RustRay_Accent21,
        R.style.ThemeOverlay_RustRay_Accent22,
        R.style.ThemeOverlay_RustRay_Accent23,
        R.style.ThemeOverlay_RustRay_Accent24,
        R.style.ThemeOverlay_RustRay_Accent25,
        R.style.ThemeOverlay_RustRay_Accent26,
        R.style.ThemeOverlay_RustRay_Accent27,
        R.style.ThemeOverlay_RustRay_Accent28,
        R.style.ThemeOverlay_RustRay_Accent29,
        R.style.ThemeOverlay_RustRay_Accent30,
        R.style.ThemeOverlay_RustRay_Accent31
    )

    fun mode(context: Context): String =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_MODE, "system") ?: "system"

    fun accentIndex(context: Context): Int =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY_ACCENT, -1)
            .coerceIn(-1, accents.lastIndex)

    fun appearanceKey(context: Context): String = "${mode(context)}:${accentIndex(context)}"

    fun color(context: Context, attr: Int, fallbackRes: Int): Int =
        MaterialColors.getColor(context, attr, ContextCompat.getColor(context, fallbackRes))

    fun accentColor(context: Context): Int = color(
        context,
        com.google.android.material.R.attr.colorPrimary,
        if (accentIndex(context) >= 0) adjustedAccent(context, accentIndex(context))
        else ContextCompat.getColor(context, R.color.primary),
    )

    fun systemAccentColor(context: Context): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            com.google.android.material.color.DynamicColors.isDynamicColorAvailable()
        ) {
            val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val resource = if (dark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600
            return context.resources.getColor(resource, null)
        }
        return ContextCompat.getColor(context, R.color.primary)
    }

    fun rawAccentColor(context: Context, index: Int): Int =
        if (index < 0) systemAccentColor(context) else accents[index].hex.toInt()

    fun adaptiveTint(context: Context, fraction: Float = 0.90f): Int {
        val accent = accentColor(context)
        val surface = color(context, com.google.android.material.R.attr.colorSurface, R.color.surface)
        val amount = fraction.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(accent) * (1f - amount) + Color.red(surface) * amount).toInt(),
            (Color.green(accent) * (1f - amount) + Color.green(surface) * amount).toInt(),
            (Color.blue(accent) * (1f - amount) + Color.blue(surface) * amount).toInt(),
        )
    }

    fun saveMode(context: Context, mode: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY_MODE, mode).apply()
    }

    fun saveAccent(context: Context, index: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(KEY_ACCENT, index.coerceIn(-1, accents.lastIndex)).apply()
    }

    fun applyTheme(activity: androidx.appcompat.app.AppCompatActivity) {
        applyMode(activity)
        val index = accentIndex(activity)
        if (index >= 0) {
            activity.theme.applyStyle(accentStyles[index], true)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            com.google.android.material.color.DynamicColors.isDynamicColorAvailable()
        ) {
            activity.theme.applyStyle(
                com.google.android.material.R.style.ThemeOverlay_Material3_DynamicColors_DayNight,
                true,
            )
            activity.theme.applyStyle(R.style.ThemeOverlay_RustRay_SystemSurface, true)
        }
    }

    fun applySystemBars(activity: androidx.appcompat.app.AppCompatActivity) {
        val dark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val background = color(activity, android.R.attr.colorBackground, R.color.bg)
        activity.window.statusBarColor = background
        activity.window.navigationBarColor =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) background else Color.BLACK
        val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !dark
    }

    fun widgetAccentColor(context: Context): Int {
        val index = accentIndex(context)
        val raw = when {
            index >= 0 -> accents[index].hex.toInt()
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                com.google.android.material.color.DynamicColors.isDynamicColorAvailable() ->
                context.resources.getColor(android.R.color.system_accent1_200, null)
            else -> ContextCompat.getColor(context, R.color.primary)
        }
        return ensureContrast(raw, Color.rgb(18, 24, 33), 4.5f, true)
    }

    fun widgetOnAccentColor(context: Context): Int {
        val accent = widgetAccentColor(context)
        return if (contrastRatio(accent, Color.WHITE) >= contrastRatio(accent, Color.BLACK)) Color.WHITE else Color.BLACK
    }

    private fun adjustedAccent(context: Context, index: Int): Int {
        val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val background = if (dark) Color.rgb(11, 15, 20) else Color.rgb(247, 245, 242)
        return ensureContrast(accents[index].hex.toInt(), background, 4.5f, dark)
    }

    private fun ensureContrast(color: Int, background: Int, target: Float, lighten: Boolean): Int {
        if (contrastRatio(color, background) >= target) return color
        val destination = if (lighten) Color.WHITE else Color.BLACK
        var low = 0f
        var high = 1f
        repeat(42) {
            val amount = (low + high) / 2f
            val candidate = Color.rgb(
                (Color.red(color) * (1f - amount) + Color.red(destination) * amount).toInt(),
                (Color.green(color) * (1f - amount) + Color.green(destination) * amount).toInt(),
                (Color.blue(color) * (1f - amount) + Color.blue(destination) * amount).toInt(),
            )
            if (contrastRatio(candidate, background) >= target) high = amount else low = amount
        }
        val amount = high
        return Color.rgb(
            (Color.red(color) * (1f - amount) + Color.red(destination) * amount).toInt(),
            (Color.green(color) * (1f - amount) + Color.green(destination) * amount).toInt(),
            (Color.blue(color) * (1f - amount) + Color.blue(destination) * amount).toInt(),
        )
    }

    private fun contrastRatio(first: Int, second: Int): Float {
        fun luminance(color: Int): Double {
            fun channel(value: Int): Double {
                val normalized = value / 255.0
                return if (normalized <= 0.04045) normalized / 12.92
                else Math.pow((normalized + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * channel(Color.red(color)) + 0.7152 * channel(Color.green(color)) +
                0.0722 * channel(Color.blue(color))
        }
        val values = listOf(luminance(first), luminance(second)).sortedDescending()
        return ((values[0] + 0.05) / (values[1] + 0.05)).toFloat()
    }

    fun applyMode(context: Context) {
        AppCompatDelegate.setDefaultNightMode(when (mode(context)) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        })
    }
}
