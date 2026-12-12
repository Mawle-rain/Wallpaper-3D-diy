package com.example.wallpaper3d

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Fullscreen spatial preview activity. Uses the same renderer and orientation controller
 * as the live wallpaper, so the preview accurately represents the final result.
 */
class PreviewActivity : ComponentActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var previewView: GLSurfaceView
    private lateinit var previewRenderer: ParallaxRenderer
    private val previewState = WallpaperState()
    private lateinit var previewTilt: TiltSensor
    private var lastPreviewVersion = Int.MIN_VALUE

    private lateinit var applyButton: Button
    private lateinit var closeButton: ImageView
    private lateinit var processingOverlay: View
    private lateinit var processingText: TextView

    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wallpaper-preview").apply { isDaemon = true }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Settings.prefs(this)

        // Fullscreen immersive mode
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        )
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        val root = FrameLayout(this)

        // Fullscreen GLSurfaceView preview
        previewState.load(prefs)
        previewRenderer = ParallaxRenderer(this, previewState)
        previewView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            preserveEGLContextOnPause = true
            setRenderer(previewRenderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            setBackgroundColor(Color.BLACK)
            contentDescription = getString(R.string.preview_title)
        }
        root.addView(previewView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // Processing overlay (shown during texture reload)
        processingOverlay = View(this).apply {
            setBackgroundColor(Color.argb(200, 0, 0, 0))
            visibility = View.GONE
        }
        root.addView(processingOverlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        processingText = TextView(this).apply {
            text = getString(R.string.processing_preview)
            textSize = 18f
            setTextColor(Color.WHITE)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            visibility = View.GONE
        }
        val textParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = android.view.Gravity.CENTER }
        root.addView(processingText, textParams)

        // Close button (top-left)
        closeButton = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.WHITE)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            contentDescription = getString(R.string.close_preview)
            setOnClickListener { finish() }
        }
        val closeParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = android.view.Gravity.TOP or android.view.Gravity.START }
        root.addView(closeButton, closeParams)

        // Apply button (bottom-center)
        applyButton = Button(this).apply {
            text = getString(R.string.apply_wallpaper)
            textSize = 16f
            isAllCaps = false
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(Color.rgb(79, 179, 165))
            setOnClickListener { openLiveWallpaperPicker() }
        }
        val applyParams = FrameLayout.LayoutParams(
            dp(280),
            dp(56)
        ).apply {
            gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(60)
        }
        root.addView(applyButton, applyParams)

        // Hint text (above apply button)
        val hintText = TextView(this).apply {
            text = getString(R.string.preview_hint)
            textSize = 14f
            setTextColor(Color.argb(200, 255, 255, 255))
            setLineSpacing(0f, 1.3f)
            setPadding(dp(24), 0, dp(24), 0)
        }
        val hintParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(130)
        }
        root.addView(hintText, hintParams)

        setContentView(root)

        previewTilt = TiltSensor(this, previewState)

        lastPreviewVersion = Settings.contentVersion(prefs)
        reloadPreview()
    }

    override fun onResume() {
        super.onResume()
        previewTilt.start()
        previewView.onResume()
        if (Settings.contentVersion(prefs) != lastPreviewVersion) {
            reloadPreview()
        }
    }

    override fun onPause() {
        previewTilt.stop()
        previewView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun reloadPreview() {
        val version = Settings.contentVersion(prefs)
        lastPreviewVersion = version
        showProcessing(true)
        TextureLoader.request(
            this,
            version,
            Settings.invertDepth(prefs),
            Settings.depthSmoothing(prefs)
        ) { prepared ->
            if (isDestroyed || isFinishing) {
                prepared.recycle()
                runOnUiThread { showProcessing(false) }
            } else {
                previewView.queueEvent { previewRenderer.applyPrepared(prepared) }
                runOnUiThread { showProcessing(false) }
            }
        }
    }

    private fun showProcessing(show: Boolean) {
        val visibility = if (show) View.VISIBLE else View.GONE
        processingOverlay.visibility = visibility
        processingText.visibility = visibility
    }

    private fun openLiveWallpaperPicker() {
        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
            putExtra(
                WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                ComponentName(this@PreviewActivity, GLWallpaperService::class.java)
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

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).roundToInt()

    companion object {
        const val BACKGROUND = Color.rgb(14, 17, 22)
    }
}