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
        AppearancePrefs.applySystemDynamicColors(this)
        super.onCreate(savedInstanceState)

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
                setTextColor(ContextCompat.getColor(this@AppearanceActivity, R.color.text_dim))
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
                setTextColor(ContextCompat.getColor(this@AppearanceActivity, R.color.text))
                isChecked = currentMode == value
                buttonTintList = android.content.res.ColorStateList.valueOf(AppearancePrefs.accentColor(this@AppearanceActivity))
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
            text = "Uses your device system color palette when supported; otherwise RustRay default purple. System theme follows your device Light/Dark setting."
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@AppearanceActivity, R.color.text_dim))
        })

        val removeColor = TextView(this).apply {
            text = "×  Remove Color"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@AppearanceActivity, R.color.text))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.TRANSPARENT)
                setStroke(dp(1), ContextCompat.getColor(this@AppearanceActivity, R.color.outline))
            }
            isClickable = true
            isFocusable = true
            contentDescription = "Remove custom accent color and use System colors"
            setOnClickListener {
                AppearancePrefs.saveAccent(this@AppearanceActivity, -1)
                Toast.makeText(this@AppearanceActivity, "Custom color removed", Toast.LENGTH_SHORT).show()
                recreate()
            }
        }
        content.addView(removeColor, LinearLayout.LayoutParams(-2, -2).apply {
            topMargin = dp(10)
            bottomMargin = dp(4)
        })

        val grid = GridLayout(this).apply {
            columnCount = 5
            useDefaultMargins = false
        }
        val selected = AppearancePrefs.accentIndex(this)
        val systemCell = makeSwatch("System", null, selected == -1, dp(60)) {
            AppearancePrefs.saveAccent(this, -1)
            Toast.makeText(this, "System", Toast.LENGTH_SHORT).show()
            recreate()
        }
        grid.addView(systemCell, GridLayout.LayoutParams().apply {
            width = 0; height = -2
            columnSpec = GridLayout.spec(0, 1f)
            rowSpec = GridLayout.spec(0)
            setMargins(dp(2), dp(2), dp(2), dp(2))
        })
        AppearancePrefs.accents.forEachIndexed { index, accent ->
            val cell = makeSwatch(accent.name, accent.hex.toInt(), selected == index, dp(60)) {
                AppearancePrefs.saveAccent(this, index)
                Toast.makeText(this, accent.name, Toast.LENGTH_SHORT).show()
                recreate()
            }
            val position = index + 1
            grid.addView(cell, GridLayout.LayoutParams().apply {
                width = 0; height = -2
                columnSpec = GridLayout.spec(position % 5, 1f)
                rowSpec = GridLayout.spec(position / 5)
                setMargins(dp(2), dp(2), dp(2), dp(2))
            })
        }
        content.addView(grid)
        setContentView(root)
        AppearancePrefs.applySystemBars(this)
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
                val swatchColor = color ?: AppearancePrefs.accentColor(this@AppearanceActivity)
                setTextColor(AppearancePrefs.contrastForeground(swatchColor))
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(swatchColor)
                    setStroke(dp(if (selected) 3 else 1), if (selected) ContextCompat.getColor(this@AppearanceActivity, R.color.text) else ContextCompat.getColor(this@AppearanceActivity, R.color.outline))
                }
            }
            addView(swatch, LinearLayout.LayoutParams(dp(30), dp(30)))
            addView(TextView(this@AppearanceActivity).apply {
                text = label
                textSize = 9.5f
                gravity = Gravity.CENTER
                maxLines = 2
                setTextColor(ContextCompat.getColor(this@AppearanceActivity, R.color.text))
            }, LinearLayout.LayoutParams(-1, -2))
        }
    }
}
