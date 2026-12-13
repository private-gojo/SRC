package io.rustray.app

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar

class AppearanceActivity : AppCompatActivity() {
    private val modes = listOf("system" to "System", "light" to "Light", "dark" to "Dark")

    override fun onCreate(savedInstanceState: Bundle?) {
        AppearancePrefs.applyMode(this)
        super.onCreate(savedInstanceState)
        AppearancePrefs.applyTheme(this)

        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppearancePrefs.color(this@AppearanceActivity, android.R.attr.colorBackground, R.color.bg))
        }
        val toolbar = MaterialToolbar(this).apply {
            title = "Appearance"
            setTitleTextColor(AppearancePrefs.color(this@AppearanceActivity, com.google.android.material.R.attr.colorOnSurface, R.color.text))
            setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            navigationIcon?.setTint(AppearancePrefs.color(this@AppearanceActivity, com.google.android.material.R.attr.colorPrimary, R.color.primary))
            setNavigationOnClickListener { finish() }
        }
        root.addView(toolbar, LinearLayout.LayoutParams(-1, dp(56)))

        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(20))
        }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        fun heading(text: String) {
            content.addView(TextView(this).apply {
                this.text = text.uppercase()
                textSize = 12f
                letterSpacing = .08f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(AppearancePrefs.color(this@AppearanceActivity, com.google.android.material.R.attr.colorOnSurfaceVariant, R.color.text_dim))
                setPadding(0, dp(10), 0, dp(6))
            })
        }

        heading("Theme mode")
        val currentMode = AppearancePrefs.mode(this)
        val radioGroup = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        modes.forEach { (value, label) ->
            val radio = RadioButton(this).apply {
                text = label
                textSize = 15f
                setTextColor(AppearancePrefs.color(this@AppearanceActivity, com.google.android.material.R.attr.colorOnSurface, R.color.text))
                isChecked = currentMode == value
                buttonTintList = android.content.res.ColorStateList.valueOf(
                    AppearancePrefs.color(this@AppearanceActivity, com.google.android.material.R.attr.colorPrimary, R.color.primary),
                )
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    AppearancePrefs.saveMode(this@AppearanceActivity, value)
                    AppearancePrefs.applyMode(this@AppearanceActivity)
                }
            }
            radioGroup.addView(radio, LinearLayout.LayoutParams(0, dp(44), 1f))
        }
        content.addView(radioGroup)

        heading("Accent color")
        content.addView(TextView(this).apply {
            text = "System follows your device wallpaper palette when supported. Choose a preset to override it, or select System to reset."
            textSize = 12f
            setTextColor(AppearancePrefs.color(this@AppearanceActivity, com.google.android.material.R.attr.colorOnSurfaceVariant, R.color.text_dim))
        })

        val grid = GridLayout(this).apply { columnCount = 5; useDefaultMargins = false }
        val selected = AppearancePrefs.accentIndex(this)
        val system = makeSwatch("System", AppearancePrefs.systemAccentColor(this), selected < 0) {
            AppearancePrefs.saveAccent(this, -1)
            Toast.makeText(this, "System", Toast.LENGTH_SHORT).show()
            recreate()
        }
        grid.addView(system, GridLayout.LayoutParams().apply {
            width = 0
            height = ViewGroup.LayoutParams.WRAP_CONTENT
            columnSpec = GridLayout.spec(0, 1f)
            rowSpec = GridLayout.spec(0)
            setMargins(dp(2), dp(2), dp(2), dp(2))
        })
        AppearancePrefs.accents.forEachIndexed { index, accent ->
            val position = index + 1
            val cell = makeSwatch(accent.name, accent.hex.toInt(), selected == index) {
                AppearancePrefs.saveAccent(this, index)
                Toast.makeText(this, accent.name, Toast.LENGTH_SHORT).show()
                recreate()
            }
            grid.addView(cell, GridLayout.LayoutParams().apply {
                width = 0
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(position % 5, 1f)
                rowSpec = GridLayout.spec(position / 5)
                setMargins(dp(2), dp(2), dp(2), dp(2))
            })
        }
        content.addView(grid)
        setContentView(root)
        AppearancePrefs.applySystemBars(this)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun makeSwatch(label: String, color: Int, selected: Boolean, onClick: () -> Unit): View {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            val swatch = TextView(this@AppearanceActivity).apply {
                text = if (selected) "✓" else ""
                gravity = Gravity.CENTER
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (Color.luminance(color) > 0.45f) Color.BLACK else Color.WHITE)
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(color)
                    setStroke(
                        dp(if (selected) 3 else 1),
                        if (selected) AppearancePrefs.color(this@AppearanceActivity, com.google.android.material.R.attr.colorOnSurface, R.color.text)
                        else AppearancePrefs.color(this@AppearanceActivity, com.google.android.material.R.attr.colorOutline, R.color.outline),
                    )
                }
            }
            addView(swatch, LinearLayout.LayoutParams(dp(30), dp(30)))
            addView(TextView(this@AppearanceActivity).apply {
                text = label
                textSize = 9.5f
                gravity = Gravity.CENTER
                maxLines = 2
                setTextColor(AppearancePrefs.color(this@AppearanceActivity, com.google.android.material.R.attr.colorOnSurface, R.color.text))
                setPadding(0, dp(3), 0, 0)
            }, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }
}
