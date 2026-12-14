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
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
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
    private lateinit var previewRenderer: MeshRenderer
    private val previewState = WallpaperState()
    private lateinit var previewTilt: TiltSensor
    private lateinit var previewOverlay: TextView
    private lateinit var retryReconstructionButton: Button
    private var lastPreviewVersion = Int.MIN_VALUE

    private lateinit var photoButton: Button
    private lateinit var depthButton: Button
    private lateinit var confirmGenerateButton: Button
    private lateinit var resetButton: Button
    private lateinit var previewApplyButton: Button
    private lateinit var photoThumb: ImageView
    private lateinit var depthThumb: ImageView
    private lateinit var aspectWarning: TextView
    private lateinit var inputStatusText: TextView
    private lateinit var processingStatus: TextView
    private var photoThumbBitmap: Bitmap? = null
    private var depthThumbBitmap: Bitmap? = null

    private var reconstructionReady = false
    private var sceneGenerationConfirmed = false
    private var textureRequestPending = false
    private var textureReloadQueued = false
    private var surfaceNeedsLayers = false

    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wallpaper-import").apply { isDaemon = true }
    }

    private val reconstructionListener = BackgroundReconstruction.Listener { state, progress, info, error ->
        onReconstructionUpdate(state, progress, info, error)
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

        BackgroundReconstruction.addListener(reconstructionListener)
        val currentKey = BackgroundReconstruction.cacheKey(this)
        val alreadyConfirmedAndValid =
            BackgroundReconstruction.isReady(this) &&
                Settings.confirmedKey(prefs) == currentKey &&
                bothInputsValid()
        if (alreadyConfirmedAndValid) {
            sceneGenerationConfirmed = true
            reconstructionReady = true
            previewOverlay.visibility = View.GONE
            retryReconstructionButton.visibility = View.GONE
            processingStatus.visibility = View.GONE
            previewApplyButton.isEnabled = true
            loadPreviewTextures()
        } else {
            sceneGenerationConfirmed = false
            reconstructionReady = false
            previewApplyButton.isEnabled = false
            previewOverlay.text = getString(R.string.confirm_prompt)
            previewOverlay.visibility = View.VISIBLE
            processingStatus.visibility = View.GONE
        }
        updateConfirmationUi()
    }

    override fun onResume() {
        super.onResume()
        previewTilt.start()
        previewView.onResume()
        if (Settings.contentVersion(prefs) != lastPreviewVersion) {
            lastPreviewVersion = Settings.contentVersion(prefs)
            if (reconstructionReady) loadPreviewTextures()
        }
    }

    override fun onPause() {
        previewTilt.stop()
        previewView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        BackgroundReconstruction.removeListener(reconstructionListener)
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
        previewRenderer = MeshRenderer(this, previewState, fitMode = true)
        previewRenderer.setOnFirstFrame {
            runOnUiThread { onPreviewFirstFrame() }
        }
        previewRenderer.setOnNeedsReload {
            runOnUiThread {
                if (!reconstructionReady) return@runOnUiThread
                if (textureRequestPending) {
                    // A load is already in flight; it will upload as soon as the new
                    // surface accepts GL events. Avoid decoding the same layers twice.
                    surfaceNeedsLayers = true
                } else {
                    loadPreviewTextures()
                }
            }
        }
        previewRenderer.setOnRenderError { message ->
            runOnUiThread { if (reconstructionReady) showPreviewError(message) }
        }

        previewView = GLSurfaceView(this)
        previewView.apply {
            setEGLContextClientVersion(3) // GLES 3.0 for mesh renderer
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            preserveEGLContextOnPause = true
            setRenderer(previewRenderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = getString(R.string.preview_title)
        }

        val container = FrameLayout(this)
        container.addView(
            previewView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Opaque gate: the preview never shows a silent black frame. It stays covered
        // until the reconstruction outputs are committed and the first frame rendered.
        previewOverlay = TextView(this).apply {
            text = getString(R.string.reconstruction_queued)
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setBackgroundColor(BACKGROUND)
            setPadding(dp(18), dp(14), dp(18), dp(14))
            setLineSpacing(0f, 1.3f)
        }
        container.addView(
            previewOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        retryReconstructionButton = styledButton(
            getString(R.string.reconstruction_retry),
            ACCENT
        ).apply {
            visibility = View.GONE
            setOnClickListener {
                if (BackgroundReconstruction.isReady(this@MainActivity)) {
                    reconstructionReady = true
                    processingStatus.visibility = View.GONE
                    previewOverlay.text = getString(R.string.reconstruction_loading)
                    previewOverlay.visibility = View.VISIBLE
                    retryReconstructionButton.visibility = View.GONE
                    loadPreviewTextures()
                } else {
                    requestReconstruction(force = true)
                }
            }
        }
        container.addView(
            retryReconstructionButton,
            FrameLayout.LayoutParams(dp(240), dp(48)).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(18)
            }
        )

        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(240)
        )
        params.topMargin = dp(10)
        content.addView(container, params)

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

        inputStatusText = TextView(this).apply {
            textSize = 13f
            setTextColor(MUTED)
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(10), 0, 0)
        }
        content.addView(inputStatusText)

        confirmGenerateButton = styledButton(getString(R.string.confirm_generate), ACCENT).apply {
            isEnabled = false
            setOnClickListener { onConfirmAndGenerate() }
        }
        val confirmParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(50)
        )
        confirmParams.topMargin = dp(10)
        content.addView(confirmGenerateButton, confirmParams)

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
                previewState.invertDepth = checked
                if (sceneGenerationConfirmed && bothInputsValid()) {
                    Settings.setConfirmedKey(prefs, BackgroundReconstruction.cacheKey(this))
                    requestReconstruction()
                } else {
                    invalidateConfirmation()
                }
            }
        }
        content.addView(invert)

        // Fill mode toggle: Stretch vs Eraser (reconstructed background layers).
        val fillModeGroup = RadioGroup(this).apply {
            setPadding(0, dp(20), 0, 0)
            setOnCheckedChangeListener { _, checkedId ->
                val mode = if (checkedId == R.id.fill_mode_stretch) {
                    Settings.FILL_STRETCH
                } else {
                    Settings.FILL_ERASER
                }
                Settings.setFillMode(prefs, mode)
                previewState.fillMode = mode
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
                if (Settings.setDepthSmoothing(prefs, value)) {
                    if (sceneGenerationConfirmed && bothInputsValid()) {
                        Settings.setConfirmedKey(prefs, BackgroundReconstruction.cacheKey(this))
                        requestReconstruction()
                    } else {
                        invalidateConfirmation()
                    }
                }
            },
            onChange = { value ->
                previewState.depthSmoothing = value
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
                if (reconstructionReady) loadPreviewTextures()
            },
            onChange = { }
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
            title = getString(R.string.rotation_strength_title),
            min = 0,
            max = 100,
            initial = Settings.rotationStrength(prefs),
            format = { value -> getString(R.string.rotation_strength_value, value) },
            onChange = { value ->
                prefs.edit().putInt(Settings.KEY_ROTATION_STRENGTH, value).apply()
                previewState.rotationStrength = value
            }
        )

        addSlider(
            title = getString(R.string.zoom_title),
            min = 100,
            max = 130,
            initial = (Settings.zoom(prefs) * 100f).roundToInt().coerceIn(100, 130),
            format = { value -> getString(R.string.zoom_value, value / 100f) },
            onCommit = { value ->
                prefs.edit().putFloat(Settings.KEY_ZOOM, value / 100f).apply()
            },
            onChange = { value ->
                // Zoom only changes the shader clamp, never the reconstructed layers.
                previewState.zoom = value / 100f
            }
        )

        addSlider(
            title = getString(R.string.focus_title),
            min = 0,
            max = 100,
            initial = (Settings.focus(prefs) * 100f).roundToInt().coerceIn(0, 100),
            format = { value -> getString(R.string.focus_value, value / 100f) },
            onCommit = { value ->
                // Focus also sets the foreground-mask threshold, so confirmed layers rebuild.
                prefs.edit().putFloat(Settings.KEY_FOCUS, value / 100f).apply()
                if (sceneGenerationConfirmed && bothInputsValid()) {
                    Settings.setConfirmedKey(prefs, BackgroundReconstruction.cacheKey(this))
                    requestReconstruction()
                } else {
                    invalidateConfirmation()
                }
            },
            onChange = { value ->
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
        previewApplyButton = styledButton(getString(R.string.preview_apply_title), ACCENT).apply {
            textSize = 16f
            isEnabled = false
            setOnClickListener {
                if (!reconstructionReady) return@setOnClickListener
                startActivity(Intent(this@MainActivity, PreviewActivity::class.java))
            }
        }

        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(56)
        )
        params.topMargin = dp(30)
        content.addView(previewApplyButton, params)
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

    // ---------------------------------------------------------------------------------
    // Reconstruction gate & explicit confirmation
    // ---------------------------------------------------------------------------------

    private fun hasMissingCustomInput(): Pair<Boolean, Boolean> {
        val customPhoto = ImageStore.hasCustomPhoto(this)
        val customDepth = ImageStore.hasCustomDepth(this)
        return customPhoto to customDepth
    }

    private fun bothInputsPresent(): Boolean {
        val (customPhoto, customDepth) = hasMissingCustomInput()
        return customPhoto == customDepth
    }

    private fun bothInputsValid(): Boolean {
        if (!bothInputsPresent()) return false
        val pBounds = ImageStore.photoBounds(this) ?: return false
        val dBounds = ImageStore.depthBounds(this) ?: return false
        return pBounds.first > 0 && pBounds.second > 0 && dBounds.first > 0 && dBounds.second > 0
    }

    private fun invalidateConfirmation() {
        BackgroundReconstruction.cancel()
        Settings.setConfirmedKey(prefs, null)
        sceneGenerationConfirmed = false
        reconstructionReady = false
        previewApplyButton.isEnabled = false
        previewOverlay.text = getString(R.string.confirm_prompt)
        previewOverlay.visibility = View.VISIBLE
        retryReconstructionButton.visibility = View.GONE
        processingStatus.visibility = View.GONE
        updateConfirmationUi()
    }

    private fun updateConfirmationUi() {
        val isRunning = BackgroundReconstruction.state() == BackgroundReconstruction.State.RUNNING
        val (customPhoto, customDepth) = hasMissingCustomInput()
        val valid = bothInputsValid()

        if (isRunning) {
            confirmGenerateButton.isEnabled = false
            return
        }

        when {
            customPhoto && !customDepth -> {
                inputStatusText.text = getString(R.string.inputs_missing_depth)
                inputStatusText.setTextColor(WARNING)
                confirmGenerateButton.isEnabled = false
            }
            !customPhoto && customDepth -> {
                inputStatusText.text = getString(R.string.inputs_missing_photo)
                inputStatusText.setTextColor(WARNING)
                confirmGenerateButton.isEnabled = false
            }
            !valid -> {
                inputStatusText.text = getString(R.string.inputs_invalid)
                inputStatusText.setTextColor(WARNING)
                confirmGenerateButton.isEnabled = false
            }
            sceneGenerationConfirmed && reconstructionReady -> {
                inputStatusText.text = getString(R.string.scene_ready)
                inputStatusText.setTextColor(ACCENT)
                confirmGenerateButton.isEnabled = false
            }
            else -> {
                inputStatusText.text = getString(R.string.inputs_ready_confirm)
                inputStatusText.setTextColor(MUTED)
                confirmGenerateButton.isEnabled = true
            }
        }
    }

    private fun onConfirmAndGenerate() {
        if (BackgroundReconstruction.state() == BackgroundReconstruction.State.RUNNING) return
        if (!bothInputsValid()) {
            updateConfirmationUi()
            return
        }
        Settings.setConfirmedKey(prefs, BackgroundReconstruction.cacheKey(this))
        sceneGenerationConfirmed = true
        confirmGenerateButton.isEnabled = false
        inputStatusText.text = getString(R.string.generating_scene_queued)
        inputStatusText.setTextColor(MUTED)
        requestReconstruction(force = false)
    }

    private fun requestReconstruction(force: Boolean = false) {
        if (!sceneGenerationConfirmed || !bothInputsValid()) {
            updateConfirmationUi()
            return
        }
        reconstructionReady = false
        previewApplyButton.isEnabled = false
        previewOverlay.text = getString(R.string.reconstruction_queued)
        previewOverlay.visibility = View.VISIBLE
        retryReconstructionButton.visibility = View.GONE
        processingStatus.text = getString(R.string.processing_status)
        processingStatus.visibility = View.VISIBLE
        confirmGenerateButton.isEnabled = false
        BackgroundReconstruction.request(this, force)
    }

    private fun onReconstructionUpdate(
        state: BackgroundReconstruction.State,
        progress: BackgroundReconstruction.Progress?,
        info: BackgroundReconstruction.Info?,
        error: String?
    ) {
        if (isDestroyed) return
        when (state) {
            BackgroundReconstruction.State.RUNNING -> {
                reconstructionReady = false
                previewApplyButton.isEnabled = false
                val status = if (progress != null) {
                    getString(
                        R.string.reconstruction_progress,
                        progress.percent,
                        progress.stage
                    )
                } else {
                    getString(R.string.processing_status)
                }
                previewOverlay.text = status
                previewOverlay.visibility = View.VISIBLE
                retryReconstructionButton.visibility = View.GONE
                processingStatus.text = status.replace('\n', ' ')
                processingStatus.visibility = View.VISIBLE
                confirmGenerateButton.isEnabled = false
                inputStatusText.text = if (progress != null) {
                    getString(R.string.generating_scene, progress.percent, progress.stage)
                } else {
                    getString(R.string.generating_scene_queued)
                }
                inputStatusText.setTextColor(MUTED)
            }

            BackgroundReconstruction.State.READY_FOR_PREVIEW -> {
                if (!sceneGenerationConfirmed ||
                    Settings.confirmedKey(prefs) != BackgroundReconstruction.cacheKey(this) ||
                    info == null ||
                    !BackgroundReconstruction.isReady(this)
                ) {
                    reconstructionReady = false
                    previewApplyButton.isEnabled = false
                    updateConfirmationUi()
                    return
                }
                reconstructionReady = true
                previewOverlay.text = if (info.fullResolution) {
                    getString(
                        R.string.reconstruction_loading_full,
                        info.width,
                        info.height
                    )
                } else {
                    getString(
                        R.string.reconstruction_loading_reduced,
                        info.width,
                        info.height
                    )
                }
                previewOverlay.visibility = View.VISIBLE
                retryReconstructionButton.visibility = View.GONE
                processingStatus.visibility = View.GONE
                previewApplyButton.isEnabled = true
                updateConfirmationUi()
                loadPreviewTextures()
            }

            BackgroundReconstruction.State.FAILED -> {
                showPreviewError(
                    getString(
                        R.string.reconstruction_failed,
                        error ?: getString(R.string.reconstruction_failed_generic)
                    )
                )
                updateConfirmationUi()
            }

            BackgroundReconstruction.State.IDLE -> {
                reconstructionReady = false
                previewApplyButton.isEnabled = false
                if (error != null) {
                    showPreviewError(
                        getString(
                            R.string.reconstruction_failed,
                            error
                        )
                    )
                } else {
                    previewOverlay.text = getString(R.string.confirm_prompt)
                    previewOverlay.visibility = View.VISIBLE
                }
                updateConfirmationUi()
            }
        }
    }

    private fun showPreviewError(message: String) {
        reconstructionReady = false
        previewApplyButton.isEnabled = false
        previewOverlay.text = message
        previewOverlay.visibility = View.VISIBLE
        retryReconstructionButton.visibility = View.VISIBLE
        processingStatus.text = message
        processingStatus.visibility = View.VISIBLE
    }

    private fun loadPreviewTextures() {
        if (!reconstructionReady) return
        if (textureRequestPending) {
            // A load is already running; make sure the newest layers are loaded once
            // that request finishes instead of silently dropping this update.
            textureReloadQueued = true
            return
        }
        textureRequestPending = true
        textureReloadQueued = false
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
                } else if (!reconstructionReady ||
                    prepared.info.cacheKey != expectedKey ||
                    expectedKey != BackgroundReconstruction.cacheKey(this)
                ) {
                    // A newer source/settings reconstruction superseded this load.
                    prepared.recycle()
                } else {
                    surfaceNeedsLayers = false
                    previewView.queueEvent { previewRenderer.applyPrepared(prepared) }
                }
                if (textureReloadQueued && reconstructionReady) {
                    textureReloadQueued = false
                    loadPreviewTextures()
                } else if (surfaceNeedsLayers && reconstructionReady) {
                    // The surface came up while this request was in flight but the
                    // layers were superseded, so they still have to be fetched.
                    surfaceNeedsLayers = false
                    loadPreviewTextures()
                }
            },
            onError = { message ->
                textureRequestPending = false
                if (!isDestroyed && reconstructionReady) showPreviewError(message)
                if (textureReloadQueued && reconstructionReady) {
                    textureReloadQueued = false
                    loadPreviewTextures()
                }
            }
        )
    }

    private fun onPreviewFirstFrame() {
        if (isDestroyed) return
        // Match the live wallpaper: the neutral pose is the pose the user is in when
        // the first frame is actually presented, not the pose from when the sensor
        // registered (possibly seconds earlier while the layers were still loading).
        if (::previewTilt.isInitialized) previewTilt.rebase()
        if (reconstructionReady) {
            previewOverlay.visibility = View.GONE
            retryReconstructionButton.visibility = View.GONE
            previewApplyButton.isEnabled = true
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
                        lastPreviewVersion = Settings.contentVersion(prefs)
                        refreshImages()
                        invalidateConfirmation()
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
        lastPreviewVersion = Settings.contentVersion(prefs)
        refreshImages()
        invalidateConfirmation()
        Toast.makeText(this, getString(R.string.reset_done), Toast.LENGTH_SHORT).show()
    }

    private fun setImageButtonsEnabled(enabled: Boolean) {
        photoButton.isEnabled = enabled
        depthButton.isEnabled = enabled
        resetButton.isEnabled = enabled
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