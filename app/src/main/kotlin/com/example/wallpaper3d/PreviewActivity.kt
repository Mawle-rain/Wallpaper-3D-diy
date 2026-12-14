package com.example.wallpaper3d

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import kotlin.math.roundToInt

/**
 * Fullscreen spatial preview activity. Uses the same renderer and orientation controller
 * as the live wallpaper, so the preview accurately represents the final result.
 *
 * The preview is only started after the reconstruction outputs have been validated and
 * saved. If they are missing or stale, the screen explains the problem instead of
 * showing an unexplained black frame.
 */
class PreviewActivity : ComponentActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var previewView: GLSurfaceView
    private lateinit var previewRenderer: MeshRenderer
    private val previewState = WallpaperState()
    private lateinit var previewTilt: TiltSensor
    private var lastPreviewVersion = Int.MIN_VALUE
    private var textureRequestPending = false

    private lateinit var applyButton: Button
    private lateinit var closeButton: ImageView
    private lateinit var processingOverlay: View
    private lateinit var processingText: TextView
    private lateinit var retryPreviewButton: Button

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

        previewState.load(prefs)
        previewRenderer = MeshRenderer(this, previewState)
        previewRenderer.setOnFirstFrame {
            runOnUiThread {
                if (!isDestroyed) {
                    // Same baseline rule as the live wallpaper: the first presented frame
                    // defines neutral, so a pose change while the layers were loading cannot
                    // leave the camera pinned at a clamp limit.
                    if (::previewTilt.isInitialized) previewTilt.rebase()
                    showOverlay(false)
                    applyButton.isEnabled = true
                }
            }
        }
        previewRenderer.setOnNeedsReload {
            runOnUiThread { if (BackgroundReconstruction.isReady(this)) loadPreview() }
        }
        previewRenderer.setOnRenderError { message ->
            runOnUiThread {
                if (!isDestroyed) {
                    showError(getString(R.string.preview_load_failed, message))
                }
            }
        }

        previewView = GLSurfaceView(this)
        previewView.apply {
            setEGLContextClientVersion(3) // GLES 3.0 for mesh renderer
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            preserveEGLContextOnPause = true
            setRenderer(previewRenderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            // An opaque view background makes MIUI composite this layer over the GL
            // surface (solid black). Keep it transparent; shader output is opaque.
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = getString(R.string.preview_title)
        }
        root.addView(previewView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // Processing / error overlay (covers the GL surface while loading).
        processingOverlay = View(this).apply {
            setBackgroundColor(Color.argb(255, 0, 0, 0))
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
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.25f)
            setPadding(dp(28), 0, dp(28), 0)
            visibility = View.GONE
        }
        val textParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.CENTER }
        root.addView(processingText, textParams)

        retryPreviewButton = Button(this).apply {
            text = getString(R.string.retry_preview)
            textSize = 15f
            isAllCaps = false
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(Color.rgb(79, 179, 165))
            visibility = View.GONE
            setOnClickListener {
                if (BackgroundReconstruction.isReady(this@PreviewActivity)) {
                    loadPreview()
                } else {
                    showError(getString(R.string.preview_not_ready))
                }
            }
        }
        val retryParams = FrameLayout.LayoutParams(dp(220), dp(52)).apply {
            gravity = Gravity.CENTER
            topMargin = dp(96)
        }
        root.addView(retryPreviewButton, retryParams)

        // Close button (top-left), above the overlay.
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
        ).apply { gravity = Gravity.TOP or Gravity.START }
        root.addView(closeButton, closeParams)

        // Apply button (bottom-center). Disabled until the first frame is rendered.
        applyButton = Button(this).apply {
            text = getString(R.string.apply_wallpaper)
            textSize = 16f
            isAllCaps = false
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(Color.rgb(79, 179, 165))
            isEnabled = false
            setOnClickListener { openLiveWallpaperPicker() }
        }
        val applyParams = FrameLayout.LayoutParams(
            dp(280),
            dp(56)
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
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
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(130)
        }
        root.addView(hintText, hintParams)

        setContentView(root)

        previewTilt = TiltSensor(this, previewState)

        lastPreviewVersion = Settings.contentVersion(prefs)
        if (BackgroundReconstruction.isReady(this)) {
            loadPreview()
        } else {
            showError(getString(R.string.preview_not_ready))
        }
    }

    override fun onResume() {
        super.onResume()
        // Reload settings from prefs in case they were changed in MainActivity
        // while this activity was in the background.
        previewState.load(prefs)
        previewTilt.start()
        previewView.onResume()
        if (Settings.contentVersion(prefs) != lastPreviewVersion) {
            lastPreviewVersion = Settings.contentVersion(prefs)
            if (BackgroundReconstruction.isReady(this)) loadPreview()
        }
    }

    override fun onPause() {
        previewTilt.stop()
        previewView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
    }

    private fun loadPreview() {
        if (textureRequestPending) return
        if (!BackgroundReconstruction.isReady(this)) {
            showError(getString(R.string.preview_not_ready))
            return
        }
        textureRequestPending = true
        applyButton.isEnabled = false
        showOverlay(true, getString(R.string.processing_preview))

        val expectedKey = BackgroundReconstruction.cacheKey(this)
        TextureLoader.request(
            this,
            Settings.invertDepth(prefs),
            Settings.depthSmoothing(prefs),
            Settings.bgBlur(prefs),
            onReady = { prepared ->
                textureRequestPending = false
                if (isDestroyed || isFinishing) {
                    prepared.recycle()
                } else if (prepared.info.cacheKey != expectedKey ||
                    expectedKey != BackgroundReconstruction.cacheKey(this)
                ) {
                    prepared.recycle()
                    if (BackgroundReconstruction.isReady(this)) {
                        loadPreview()
                    } else {
                        showError(getString(R.string.preview_not_ready))
                    }
                } else {
                    previewView.queueEvent { previewRenderer.applyPrepared(prepared) }
                }
            },
            onError = { message ->
                textureRequestPending = false
                if (!isDestroyed) {
                    showError(getString(R.string.preview_load_failed, message))
                }
            }
        )
    }

    private fun showOverlay(show: Boolean, message: String = "") {
        val visibility = if (show) View.VISIBLE else View.GONE
        processingOverlay.visibility = visibility
        processingText.visibility = visibility
        if (show) {
            processingText.text = message
            retryPreviewButton.visibility = View.GONE
        }
    }

    private fun showError(message: String) {
        textureRequestPending = false
        applyButton.isEnabled = false
        processingOverlay.visibility = View.VISIBLE
        processingText.text = message
        processingText.visibility = View.VISIBLE
        retryPreviewButton.visibility = View.VISIBLE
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
        val BACKGROUND = Color.rgb(14, 17, 22)
    }
}