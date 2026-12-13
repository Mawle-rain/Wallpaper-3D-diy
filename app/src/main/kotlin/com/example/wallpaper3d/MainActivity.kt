package com.example.wallpaper3d

import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var content: LinearLayout
    private var basePadding = 0

    private lateinit var previewView: GLSurfaceView
    private lateinit var previewRenderer: ParallaxRenderer
    private val previewState = WallpaperState()
    private lateinit var previewTilt: TiltSensor
    private var lastPreviewVersion = Int.MIN_VALUE

    private lateinit var photoButton: Button
    private lateinit var depthButton: Button
    private lateinit var resetButton: Button
    private lateinit var photoThumb: ImageView
    private lateinit var depthThumb: ImageView
    private lateinit var aspectWarning: TextView
    private lateinit var processingStatus: TextView
    private var photoThumbBitmap: Bitmap? = null
    private var depthThumbBitmap: Bitmap? = null

    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wallpaper-import").apply { isDaemon = true }
    }

    private val pickPhoto = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) importImage(isPhoto = true, uri = uri)
    }

    private val pickDepth = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) importImage(isPhoto = false, uri = uri)
    }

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
        addPreview()
        addImageControls()
        addDepthControls()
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

        lastPreviewVersion = Settings.contentVersion(prefs)
        refreshImages()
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
        photoThumbBitmap?.let { if (!it.isRecycled) it.recycle() }
        depthThumbBitmap?.let { if (!it.isRecycled) it.recycle() }
        photoThumbBitmap = null
        depthThumbBitmap = null
        super.onDestroy()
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

    private fun addPreview() {
        content.addView(sectionTitle(getString(R.string.preview_title)))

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

        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(220)
        )
        params.topMargin = dp(10)
        content.addView(previewView, params)

        previewTilt = TiltSensor(this, previewState)
    }

    private fun addImageControls() {
        content.addView(sectionTitle(getString(R.string.images_title)))

        photoButton = styledButton(getString(R.string.choose_photo), ACCENT)
        depthButton = styledButton(getString(R.string.choose_depth), ACCENT)
        photoButton.setOnClickListener {
            pickPhoto.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        depthButton.setOnClickListener {
            pickDepth.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        val photoParams = LinearLayout.LayoutParams(0, dp(52), 1f)
        photoParams.rightMargin = dp(6)
        val depthParams = LinearLayout.LayoutParams(0, dp(52), 1f)
        depthParams.leftMargin = dp(6)
        buttonRow.addView(photoButton, photoParams)
        buttonRow.addView(depthButton, depthParams)
        content.addView(buttonRow)

        photoThumb = thumbnailView(getString(R.string.photo_thumb))
        depthThumb = thumbnailView(getString(R.string.depth_thumb))

        val thumbRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        val photoCellParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        photoCellParams.rightMargin = dp(6)
        val depthCellParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        depthCellParams.leftMargin = dp(6)
        thumbRow.addView(
            thumbnailCell(getString(R.string.photo_thumb), photoThumb),
            photoCellParams
        )
        thumbRow.addView(
            thumbnailCell(getString(R.string.depth_thumb), depthThumb),
            depthCellParams
        )
        content.addView(thumbRow)

        aspectWarning = TextView(this).apply {
            text = getString(R.string.aspect_warning)
            textSize = 13f
            setTextColor(WARNING)
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(10), 0, 0)
            visibility = View.GONE
        }
        content.addView(aspectWarning)

        // Processing status indicator
        processingStatus = TextView(this).apply {
            text = getString(R.string.processing_status)
            textSize = 13f
            setTextColor(ACCENT)
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(10), 0, 0)
            visibility = View.GONE
        }
        content.addView(processingStatus)

        resetButton = styledButton(getString(R.string.reset_images), SURFACE)
        resetButton.setOnClickListener { resetImages() }
        val resetParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(48)
        )
        resetParams.topMargin = dp(12)
        content.addView(resetButton, resetParams)
    }

    private fun addDepthControls() {
        val invert = Switch(this).apply {
            text = getString(R.string.invert_depth)
            textSize = 15f
            setTextColor(Color.WHITE)
            isChecked = Settings.invertDepth(prefs)
            setPadding(0, dp(20), 0, 0)
        }
        invert.setOnCheckedChangeListener { _, checked ->
            if (Settings.setInvertDepth(prefs, checked)) {
                reloadPreview()
                maybeRebuildBackground()
            }
        }
        content.addView(invert)

        // Fill mode toggle: Stretch vs Eraser
        val fillModeGroup = RadioGroup(this).apply {
            setPadding(0, dp(20), 0, 0)
            setOnCheckedChangeListener { _, checkedId ->
                when (checkedId) {
                    R.id.fill_mode_stretch -> Settings.setFillMode(prefs, Settings.FILL_STRETCH)
                    R.id.fill_mode_eraser -> {
                        Settings.setFillMode(prefs, Settings.FILL_ERASER)
                        // Trigger background fill build for ERASER mode
                        showProcessingStatus(true)
                        BackgroundFill.requestBuild(this@MainActivity) { success ->
                            runOnUiThread {
                                showProcessingStatus(false)
                                if (success) reloadPreview()
                            }
                        }
                    }
                }
                reloadPreview()
            }
        }
        val stretchBtn = RadioButton(this).apply {
            id = R.id.fill_mode_stretch
            text = getString(R.string.fill_stretch)
            textSize = 15f
            setTextColor(Color.WHITE)
            isChecked = Settings.fillMode(prefs) == Settings.FILL_STRETCH
        }
        fillModeGroup.addView(stretchBtn)
        val eraserBtn = RadioButton(this).apply {
            id = R.id.fill_mode_eraser
            text = getString(R.string.fill_eraser)
            textSize = 15f
            setTextColor(Color.WHITE)
            isChecked = Settings.fillMode(prefs) == Settings.FILL_ERASER
        }
        fillModeGroup.addView(eraserBtn)
        content.addView(fillModeGroup)

        addSlider(
            title = getString(R.string.smoothing_title),
            min = 0,
            max = Settings.MAX_DEPTH_SMOOTHING,
            initial = Settings.depthSmoothing(prefs),
            format = { value -> getString(R.string.smoothing_value, value) },
            onCommit = { value ->
                Settings.setDepthSmoothing(prefs, value)
                reloadPreview()
                maybeRebuildBackground()
            },
            onChange = { value ->
                Settings.setDepthSmoothing(prefs, value)
            }
        )

        addSlider(
            title = getString(R.string.bg_blur_title),
            min = 0,
            max = Settings.MAX_BG_BLUR,
            initial = Settings.bgBlur(prefs),
            format = { value -> getString(R.string.bg_blur_value, value) },
            onCommit = { value ->
                Settings.setBgBlur(prefs, value)
                reloadPreview()
                maybeRebuildBackground()
            },
            onChange = { value ->
                Settings.setBgBlur(prefs, value)
            }
        )

        // Recentering toggle
        val recenterSwitch = Switch(this).apply {
            text = getString(R.string.recentering_title)
            textSize = 15f
            setTextColor(Color.WHITE)
            isChecked = Settings.recenteringEnabled(prefs)
            setPadding(0, dp(20), 0, 0)
        }
        recenterSwitch.setOnCheckedChangeListener { _, checked ->
            Settings.setRecenteredEnabled(prefs, checked)
            previewState.recenteringEnabled = checked
        }
        content.addView(recenterSwitch)
    }

    private fun addSliders() {
        addSlider(
            title = getString(R.string.strength_title),
            min = 0,
            max = 100,
            initial = Settings.strength(prefs),
            format = { value -> getString(R.string.strength_value, value) },
            onChange = { value ->
                prefs.edit().putInt(Settings.KEY_STRENGTH, value).apply()
                previewState.strength = value
            }
        )

        addSlider(
            title = getString(R.string.zoom_title),
            min = 100,
            max = 130,
            initial = (Settings.zoom(prefs) * 100f).roundToInt().coerceIn(100, 130),
            format = { value -> getString(R.string.zoom_value, value / 100f) },
            onChange = { value ->
                prefs.edit().putFloat(Settings.KEY_ZOOM, value / 100f).apply()
                previewState.zoom = value / 100f
            }
        )

        addSlider(
            title = getString(R.string.focus_title),
            min = 0,
            max = 100,
            initial = (Settings.focus(prefs) * 100f).roundToInt().coerceIn(0, 100),
            format = { value -> getString(R.string.focus_value, value / 100f) },
            onChange = { value ->
                prefs.edit().putFloat(Settings.KEY_FOCUS, value / 100f).apply()
                previewState.focus = value / 100f
            }
        )
    }

    private fun addSlider(
        title: String,
        min: Int,
        max: Int,
        initial: Int,
        format: (Int) -> String,
        onCommit: ((Int) -> Unit)? = null,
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

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                onCommit?.invoke(seekBar?.progress ?: initial)
            }
        })

        content.addView(label)
        content.addView(seekBar)
    }

    private fun addWallpaperButton() {
        val button = styledButton(getString(R.string.set_wallpaper), ACCENT)
        button.textSize = 16f
        button.setOnClickListener {
            val intent = Intent(this, PreviewActivity::class.java)
            startActivity(intent)
        }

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

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 18f
        setTextColor(Color.WHITE)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        setPadding(0, dp(26), 0, 0)
    }

    private fun styledButton(text: String, tint: Int): Button = Button(this).apply {
        this.text = text
        textSize = 15f
        isAllCaps = false
        setTextColor(Color.WHITE)
        backgroundTintList = ColorStateList.valueOf(tint)
    }

    private fun thumbnailView(label: String): ImageView = ImageView(this).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(SURFACE)
        contentDescription = label
    }

    private fun thumbnailCell(label: String, image: ImageView): LinearLayout {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        cell.addView(TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(MUTED)
        })
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(110)
        )
        params.topMargin = dp(6)
        cell.addView(image, params)
        return cell
    }

    private fun refreshImages() {
        photoThumb.setImageDrawable(null)
        photoThumbBitmap?.let { if (!it.isRecycled) it.recycle() }
        photoThumbBitmap = ImageStore.loadPhotoThumbnail(this)
        photoThumb.setImageBitmap(photoThumbBitmap)

        depthThumb.setImageDrawable(null)
        depthThumbBitmap?.let { if (!it.isRecycled) it.recycle() }
        depthThumbBitmap = ImageStore.loadDepthThumbnail(this)
        depthThumb.setImageBitmap(depthThumbBitmap)

        aspectWarning.visibility =
            if (ImageStore.aspectRatiosDiffer(this)) View.VISIBLE else View.GONE
    }

    private fun reloadPreview() {
        val version = Settings.contentVersion(prefs)
        lastPreviewVersion = version
        TextureLoader.request(
            this,
            version,
            Settings.invertDepth(prefs),
            Settings.depthSmoothing(prefs)
        ) { prepared ->
            if (isDestroyed || isFinishing) {
                prepared.recycle()
            } else {
                previewView.queueEvent { previewRenderer.applyPrepared(prepared) }
            }
        }
    }

    private fun importImage(isPhoto: Boolean, uri: Uri) {
        if (ioExecutor.isShutdown) return
        setImageButtonsEnabled(false)
        val appContext = applicationContext

        ioExecutor.execute {
            val ok = if (isPhoto) {
                ImageStore.importPhoto(appContext, uri)
            } else {
                ImageStore.importDepth(appContext, uri)
            }
            if (ok) {
                Settings.bumpContentVersion(Settings.prefs(appContext))
            }

            runOnUiThread {
                if (!isDestroyed) {
                    setImageButtonsEnabled(true)
                    if (ok) {
                        refreshImages()
                        reloadPreview()
                    } else {
                        Toast.makeText(
                            this,
                            getString(R.string.import_failed),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun resetImages() {
        ImageStore.reset(this)
        Settings.bumpContentVersion(prefs)
        refreshImages()
        reloadPreview()
        Toast.makeText(this, getString(R.string.reset_done), Toast.LENGTH_SHORT).show()
    }

    private fun setImageButtonsEnabled(enabled: Boolean) {
        photoButton.isEnabled = enabled
        depthButton.isEnabled = enabled
        resetButton.isEnabled = enabled
    }

    private fun showProcessingStatus(show: Boolean) {
        processingStatus.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun maybeRebuildBackground() {
        if (Settings.fillMode(prefs) == Settings.FILL_ERASER) {
            showProcessingStatus(true)
            BackgroundFill.requestBuild(this) { success ->
                runOnUiThread {
                    showProcessingStatus(false)
                    if (success) reloadPreview()
                }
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
        val SURFACE = Color.rgb(28, 35, 44)
        val ACCENT = Color.rgb(79, 179, 165)
        val MUTED = Color.rgb(143, 163, 176)
        val WARNING = Color.rgb(233, 179, 94)
    }
}
