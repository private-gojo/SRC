package io.rustray.app

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar

class AppearanceActivity : AppCompatActivity() {
    private val modes = listOf("system" to "System", "light" to "Light", "dark" to "Dark")

    override fun onCreate(savedInstanceState: Bundle?) {
        AppearancePrefs.applyMode(this)
        super.onCreate(savedInstanceState)
        if (AppearancePrefs.accentIndex(this) == -1) {
            com.google.android.material.color.DynamicColors.applyToActivityIfAvailable(this)
        }

        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@AppearanceActivity, R.color.bg))
        }
        val toolbar = MaterialToolbar(this).apply {
            title = "Appearance"
            setTitleTextColor(ContextCompat.getColor(this@AppearanceActivity, R.color.text))
            setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            navigationIcon?.setTint(ContextCompat.getColor(this@AppearanceActivity, R.color.text))
            setNavigationOnClickListener { finish() }
        }
        root.addView(toolbar, LinearLayout.LayoutParams(-1, dp(56)))

        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        fun heading(text: String) {
            content.addView(TextView(this).apply {
                this.text = text.uppercase()
                textSize = 12f
                letterSpacing = .08f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(this@AppearanceActivity, R.color.text_dim))
                setPadding(0, dp(16), 0, dp(10))
            })
        }

        heading("Theme mode")
        val currentMode = AppearancePrefs.mode(this)
        val radioGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        modes.forEach { (value, label) ->
            val radio = RadioButton(this).apply {
                text = label
                textSize = 15f
                setTextColor(ContextCompat.getColor(this@AppearanceActivity, R.color.text))
                isChecked = currentMode == value
                buttonTintList = android.content.res.ColorStateList.valueOf(AppearancePrefs.accentColor(this@AppearanceActivity))
                setPadding(dp(4), dp(7), dp(4), dp(7))
                setOnClickListener {
                    AppearancePrefs.saveMode(this@AppearanceActivity, value)
                    AppearancePrefs.applyMode(this@AppearanceActivity)
                }
            }
            radioGroup.addView(radio)
        }
        content.addView(radioGroup)

        heading("Accent color")
        content.addView(TextView(this).apply {
            text = "System color follows the device palette. Choose a preset to use a RustRay accent."
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@AppearanceActivity, R.color.text_dim))
        })

        val grid = GridLayout(this).apply {
            columnCount = 4
            useDefaultMargins = false
        }
        val selected = AppearancePrefs.accentIndex(this)
        val systemCell = makeSwatch("System", null, selected == -1, dp(76)) {
            AppearancePrefs.saveAccent(this, -1)
            recreate()
        }
        grid.addView(systemCell, GridLayout.LayoutParams().apply {
            width = 0; height = dp(84); columnSpec = GridLayout.spec(0, 1f)
            setMargins(dp(3), dp(6), dp(3), dp(6))
        })
        AppearancePrefs.accents.forEachIndexed { index, accent ->
            val cell = makeSwatch(accent.name, accent.hex.toInt(), selected == index, dp(76)) {
                AppearancePrefs.saveAccent(this, index)
                Toast.makeText(this, accent.name, Toast.LENGTH_SHORT).show()
                recreate()
            }
            val position = index + 1
            grid.addView(cell, GridLayout.LayoutParams().apply {
                width = 0; height = dp(84)
                columnSpec = GridLayout.spec(position % 4, 1f)
                rowSpec = GridLayout.spec(position / 4)
                setMargins(dp(3), dp(6), dp(3), dp(6))
            })
        }
        content.addView(grid)
        setContentView(root)
        AppearanceStyler.apply(root, this)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun makeSwatch(label: String, color: Int?, selected: Boolean, width: Int, onClick: () -> Unit): View {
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
                setTextColor(Color.WHITE)
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(color ?: ContextCompat.getColor(this@AppearanceActivity, R.color.primary))
                    setStroke(dp(if (selected) 3 else 1), if (selected) ContextCompat.getColor(this@AppearanceActivity, R.color.text) else ContextCompat.getColor(this@AppearanceActivity, R.color.outline))
                }
            }
            addView(swatch, LinearLayout.LayoutParams(dp(38), dp(38)))
            addView(TextView(this@AppearanceActivity).apply {
                text = label
                textSize = 10f
                gravity = Gravity.CENTER
                maxLines = 2
                setTextColor(ContextCompat.getColor(this@AppearanceActivity, R.color.text))
            }, LinearLayout.LayoutParams(-1, dp(32)))
        }
    }
}
