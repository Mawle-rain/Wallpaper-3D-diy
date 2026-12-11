package com.example.wallpaper3d

import android.app.Activity
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var content: LinearLayout
    private var basePadding = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Settings.prefs(this)

        val density = resources.displayMetrics.density
        basePadding = (20f * density).roundToInt()

        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BACKGROUND)
            setPadding(basePadding, basePadding, basePadding, basePadding)
        }

        addHeader()
        addSliders()
        addWallpaperButton()
        addHint()

        val scroll = ScrollView(this).apply {
            setBackgroundColor(BACKGROUND)
            isFillViewport = true
            addView(content)
        }
        setContentView(scroll)
        applyInsets(scroll)

        window.statusBarColor = BACKGROUND
        window.navigationBarColor = BACKGROUND
    }

    private fun addHeader() {
        content.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 28f
            setTextColor(Color.WHITE)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        })

        content.addView(TextView(this).apply {
            text = getString(R.string.app_subtitle)
            textSize = 15f
            setTextColor(MUTED)
            setLineSpacing(0f, 1.25f)
            setPadding(0, dp(6), 0, 0)
        })
    }

    private fun addSliders() {
        val strength = Settings.strength(prefs)
        val zoom = Settings.zoom(prefs)
        val focus = Settings.focus(prefs)

        addSlider(
            title = getString(R.string.strength_title),
            min = 0,
            max = 100,
            initial = strength,
            format = { value -> getString(R.string.strength_value, value) }
        ) { value ->
            prefs.edit().putInt(Settings.KEY_STRENGTH, value).apply()
        }

        addSlider(
            title = getString(R.string.zoom_title),
            min = 100,
            max = 130,
            initial = (zoom * 100f).roundToInt().coerceIn(100, 130),
            format = { value -> getString(R.string.zoom_value, value / 100f) }
        ) { value ->
            prefs.edit().putFloat(Settings.KEY_ZOOM, value / 100f).apply()
        }

        addSlider(
            title = getString(R.string.focus_title),
            min = 0,
            max = 100,
            initial = (focus * 100f).roundToInt().coerceIn(0, 100),
            format = { value -> getString(R.string.focus_value, value / 100f) }
        ) { value ->
            prefs.edit().putFloat(Settings.KEY_FOCUS, value / 100f).apply()
        }
    }

    private fun addSlider(
        title: String,
        min: Int,
        max: Int,
        initial: Int,
        format: (Int) -> String,
        onChange: (Int) -> Unit
    ) {
        val label = TextView(this).apply {
            text = format(initial)
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(0, dp(26), 0, 0)
        }

        val seekBar = SeekBar(this).apply {
            this.min = min
            this.max = max
            progress = initial
            progressTintList = ColorStateList.valueOf(ACCENT)
            thumbTintList = ColorStateList.valueOf(ACCENT)
        }
        seekBar.contentDescription = title

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                label.text = format(progress)
                if (fromUser) {
                    onChange(progress)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        content.addView(label)
        content.addView(seekBar)
    }

    private fun addWallpaperButton() {
        val button = Button(this).apply {
            text = getString(R.string.set_wallpaper)
            textSize = 16f
            isAllCaps = false
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(ACCENT)
        }
        button.setOnClickListener { openLiveWallpaperPicker() }

        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(56)
        )
        params.topMargin = dp(30)
        content.addView(button, params)
    }

    private fun addHint() {
        content.addView(TextView(this).apply {
            text = getString(R.string.settings_hint)
            textSize = 14f
            setTextColor(MUTED)
            setLineSpacing(0f, 1.25f)
            setPadding(0, dp(22), 0, dp(16))
        })
    }

    private fun openLiveWallpaperPicker() {
        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
            putExtra(
                WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                ComponentName(this@MainActivity, GLWallpaperService::class.java)
            )
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            try {
                startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
            } catch (fallbackError: Exception) {
                Toast.makeText(
                    this,
                    getString(R.string.no_wallpaper_picker),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun applyInsets(scroll: ScrollView) {
        scroll.setOnApplyWindowInsetsListener { _, insets ->
            content.setPadding(
                basePadding + insets.systemWindowInsetLeft,
                basePadding + insets.systemWindowInsetTop,
                basePadding + insets.systemWindowInsetRight,
                basePadding + insets.systemWindowInsetBottom
            )
            insets
        }
        scroll.requestApplyInsets()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        val BACKGROUND = Color.rgb(14, 17, 22)
        val ACCENT = Color.rgb(79, 179, 165)
        val MUTED = Color.rgb(143, 163, 176)
    }
}
