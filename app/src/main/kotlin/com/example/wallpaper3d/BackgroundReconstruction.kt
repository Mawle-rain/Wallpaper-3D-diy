package com.example.wallpaper3d

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo
import java.io.File
import java.io.FileOutputStream
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Dedicated preprocessing stage that turns a photo + depth map into a small set of
 * compositing layers:
 *
 *  - a reconstructed clean-plate background (Telea for narrow gaps + patch synthesis
 *    for larger regions + seam blending),
 *  - a feathered foreground alpha mask,
 *  - foreground depth information,
 *  - JSON metadata describing the output.
 *
 * The pipeline runs on a worker thread, never in the render loop. Callers must wait
 * for [State.READY_FOR_PREVIEW] before opening the live preview.
 */
object BackgroundReconstruction {

    private const val TAG = "BackgroundReconstruction"
    const val ALGORITHM_VERSION = 10

    /** Maximum side of the coarse image used for patch search (texture copies stay full-res). */
    private const val PATCH_SEARCH_SIDE = 512
    private const val PATCH_RADIUS_FULL = 10
    private const val MAX_PATCH_COPIES = 1400
    private const val MAX_CANDIDATES = 900
    private const val LARGE_COMPONENT_AREA = 320
    private const val INPAINT_RADIUS = 5.0

    /** Safety margin multiplier for projected disocclusion mask. */
    private const val DISOCCLUSION_MARGIN = 1.15f

    enum class State { IDLE, RUNNING, READY_FOR_PREVIEW, FAILED }

    data class Progress(val stage: String, val percent: Int)

    data class Info(
        val cacheKey: String,
        val width: Int,
        val height: Int,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val fullResolution: Boolean,
        val focus: Float,
        val zoom: Float,
        val invertDepth: Boolean,
        val depthSmoothing: Int,
        val foregroundPixels: Int,
        val holePixels: Int,
        val patchedPixels: Int,
        val patchCopies: Int,
        val durationMs: Long,
        val algorithmVersion: Int,
        val complete: Boolean
    )

    fun interface Listener {
        fun onUpdate(state: State, progress: Progress?, info: Info?, error: String?)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wallpaper-reconstruction").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cancelled = AtomicBoolean(false)
    private val cvReady = AtomicBoolean(false)

    @Volatile private var state = State.IDLE
    @Volatile private var progress: Progress? = null
    @Volatile private var info: Info? = null
    @Volatile private var error: String? = null

    private var running = false
    private var pending = false
    private var runningKey: String? = null
    @Volatile private var forceRebuild = false

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
        postUpdate()
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun state(): State = state

    fun progress(): Progress? = progress

    fun lastError(): String? = error

    fun info(context: Context): Info? = readInfo(context)

    /** True only when every output exists and belongs to the current inputs/settings. */
    fun isReady(context: Context): Boolean {
        val cached = readInfo(context) ?: return false
        return isUsable(context, cached, cacheKey(context))
    }

    /** Current key; changes whenever the reconstruction inputs or mask settings change. */
    fun cacheKey(context: Context): String {
        val prefs = Settings.prefs(context)
        val photo = ImageStore.photoFile(context)
        val depth = ImageStore.depthFile(context)
        val photoTag = if (photo.isFile) {
            "f:${photo.length()}:${photo.lastModified()}"
        } else {
            "asset"
        }
        val depthTag = if (depth.isFile) {
            "f:${depth.length()}:${depth.lastModified()}"
        } else {
            "asset"
        }
        return buildString {
            append("v").append(ALGORITHM_VERSION)
            append('|').append(photoTag)
            append('|').append(depthTag)
            append('|').append(Settings.focus(prefs).toString())
            append('|').append(Settings.invertDepth(prefs))
            append('|').append(Settings.depthSmoothing(prefs))
        }
    }

    /**
     * Starts (or reuses) preprocessing. [force] ignores an existing cache and rebuilds.
     * The state only becomes [State.READY_FOR_PREVIEW] after every output has been
     * written, validated and the metadata was committed.
     */
    fun request(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        synchronized(lock) {
            val key = cacheKey(app)
            val cached = readInfo(app)
            if (!force && cached != null && isUsable(app, cached, key)) {
                state = State.READY_FOR_PREVIEW
                info = cached
                error = null
                progress = Progress("Ready", 100)
                postUpdate()
                return
            }

            // Reaching this point means the cached set is missing, stale or forced.
            // If an identical build is already in flight, let it commit instead of
            // deleting the marker it is about to write (which would leave READY with
            // no valid cache). A forced request still schedules one more rebuild.
            val sameBuildRunning = running && runningKey == key
            if (sameBuildRunning && !force) {
                pending = false
                postUpdate()
                return
            }
            if (sameBuildRunning) forceRebuild = true

            // Invalidate the commit marker before rebuilding: outputs are replaced
            // atomically later, so a failed rebuild can never look complete, and a
            // half-replaced set can never be mistaken for a valid cache.
            ImageStore.reconstructionMetadataFile(app).delete()

            pending = true
            if (running) {
                postUpdate()
                return
            }
            running = true
            runningKey = key
            forceRebuild = false
            cancelled.set(false)
            state = State.RUNNING
            error = null
            progress = Progress("Queued", 0)
            postUpdate()
            executor.execute { runBuildLoop(app) }
        }
    }

    fun cancel() {
        synchronized(lock) {
            if (!running) return
            cancelled.set(true)
            pending = false
            state = State.IDLE
            error = "Reconstruction cancelled"
            progress = null
            postUpdate()
        }
    }

    // ---------------------------------------------------------------------------------
    // Worker
    // ---------------------------------------------------------------------------------

    private fun runBuildLoop(context: Context) {
        while (true) {
            val key = cacheKey(context)
            synchronized(lock) { runningKey = key }
            val cached = readInfo(context)
            if (!forceRebuild && cached != null && isUsable(context, cached, key)) {
                synchronized(lock) {
                    running = false
                    pending = false
                    runningKey = null
                    forceRebuild = false
                    state = State.READY_FOR_PREVIEW
                    info = cached
                    error = null
                    progress = Progress("Ready", 100)
                }
                postUpdate()
                return
            }

            // This build is the requested one; a force arriving from now on asks for
            // one more pass after this result.
            synchronized(lock) { forceRebuild = false }
            val started = System.currentTimeMillis()
            val result = try {
                build(context, key, started)
            } catch (e: OutOfMemoryError) {
                Log.e(TAG, "Reconstruction ran out of memory", e)
                error = "Not enough memory to reconstruct the background"
                null
            } catch (t: Throwable) {
                Log.e(TAG, "Reconstruction failed", t)
                error = t.message ?: t.javaClass.simpleName
                null
            }

            if (cancelled.get()) {
                // A build that finished after cancellation must not leave a commit
                // marker behind, otherwise a later gate check could treat it as ready.
                ImageStore.reconstructionMetadataFile(context).delete()
                synchronized(lock) {
                    running = false
                    pending = false
                    runningKey = null
                    forceRebuild = false
                    state = State.IDLE
                    progress = null
                    if (error == null) error = "Reconstruction cancelled"
                }
                postUpdate()
                return
            }

            if (result == null) {
                synchronized(lock) {
                    running = false
                    pending = false
                    runningKey = null
                    forceRebuild = false
                    state = State.FAILED
                    progress = null
                }
                postUpdate()
                return
            }

            val currentKey = cacheKey(context)
            synchronized(lock) {
                if (currentKey == result.cacheKey && !forceRebuild) {
                    info = result
                    state = State.READY_FOR_PREVIEW
                    error = null
                    progress = Progress("Ready", 100)
                    pending = false
                    running = false
                    runningKey = null
                } else {
                    // Inputs/settings changed while building, or a forced rebuild was
                    // requested. Never publish a stale READY state that the strict
                    // preview gate would have to reject.
                    info = null
                    state = State.RUNNING
                    error = null
                    progress = Progress("Restarting", 0)
                    pending = true
                }
            }
            postUpdate()

            if (!pending) return
            // Loop and rebuild for the newest key.
        }
    }

    private fun build(context: Context, key: String, started: Long): Info? {
        if (!ensureOpenCv()) {
            error = "OpenCV could not be loaded"
            return null
        }
        val bounds = ImageStore.photoBounds(context) ?: return null
        val sourceMax = max(bounds.first, bounds.second)
        val attempts = candidateSides(sourceMax)
        var lastError = "Unable to decode the photo/depth pair"

        for ((index, side) in attempts.withIndex()) {
            if (cancelled.get()) return null
            try {
                val attemptInfo = buildAtSide(
                    context,
                    key,
                    side,
                    bounds,
                    index,
                    started
                )
                if (attemptInfo != null) return attemptInfo
            } catch (e: OutOfMemoryError) {
                lastError = "Out of memory at ${side}px"
                Log.e(TAG, lastError, e)
                System.gc()
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                Log.e(TAG, "Attempt at ${side}px failed", t)
            }
        }
        error = lastError
        return null
    }

    private fun buildAtSide(
        context: Context,
        key: String,
        side: Int,
        bounds: Pair<Int, Int>,
        attempt: Int,
        started: Long
    ): Info? {
        updateProgress("Loading images", 4 + attempt * 2)
        val photo = ImageStore.decodeStoredPhotoBitmap(context, side) ?: return null
        var depthBitmap: Bitmap? = null
        var telea: Bitmap? = null
        var patched: Bitmap? = null
        var finalBg: Bitmap? = null
        var maskBitmap: Bitmap? = null
        var depthImage: Bitmap? = null
        var bgDepthBitmap: Bitmap? = null

        try {
            if (cancelled.get()) return null
            if (photo.width.toLong() * photo.height.toLong() > 64_000_000L) {
                error = "Image is too large to process safely"
                return null
            }

            val decodedDepth = ImageStore.decodeStoredDepthBitmap(context, side) ?: return null
            val depth = if (decodedDepth.width == photo.width &&
                decodedDepth.height == photo.height
            ) {
                decodedDepth
            } else {
                Bitmap.createScaledBitmap(decodedDepth, photo.width, photo.height, true).also {
                    if (it !== decodedDepth) decodedDepth.recycle()
                }
            }
            depthBitmap = depth

            val prefs = Settings.prefs(context)
            val invert = Settings.invertDepth(prefs)
            val smoothing = Settings.depthSmoothing(prefs)
            val focus = Settings.focus(prefs)
            val zoom = Settings.zoom(prefs)

            updateProgress("Building foreground mask", 16)
            val near = nearness(depth, invert, smoothing)
            val binary = foregroundMask(near, photo.width, photo.height, focus)
            if (cancelled.get()) return null
            val foregroundPixels = countNonZero(binary)

            updateProgress("Refining mask edges", 26)
            val alpha = featherMask(binary, photo.width, photo.height)

            // Compute comprehensive hole mask including predicted disocclusion
            updateProgress("Predicting disocclusion regions", 28)
            val predictedDisocclusion = predictDisocclusionMask(binary, near, photo.width, photo.height, focus)
            val hole = computeInpaintingHole(binary, predictedDisocclusion, photo.width, photo.height)
            val holePixels = countNonZero(hole)

            updateProgress("Telea inpainting", 34)
            val teleaBitmap = inpaintTelea(photo, hole, photo.width, photo.height) ?: return null
            telea = teleaBitmap
            if (cancelled.get()) return null

            updateProgress("Patch-based texture synthesis", 52)
            val patchResult = synthesizePatches(
                photo,
                teleaBitmap,
                hole,
                photo.width,
                photo.height
            ) { stage, percent -> updateProgress(stage, percent) }
            patched = patchResult.bitmap
            if (cancelled.get()) return null

            updateProgress("Seam blending", 78)
            val blended = blendSeams(
                patchResult.bitmap,
                hole,
                photo.width,
                photo.height
            )
            finalBg = blended
            if (cancelled.get()) return null

            // Estimate background depth for reconstructed regions
            updateProgress("Estimating background depth", 82)
            val bgDepth = estimateBackgroundDepth(near, hole, binary, photo.width, photo.height, focus)
            bgDepthBitmap = floatArrayToDepthBitmap(bgDepth, photo.width, photo.height)

            updateProgress("Preparing layers", 86)
            val mask = alphaToBitmap(alpha, photo.width, photo.height)
            maskBitmap = mask
            val depthLayer = foregroundDepthBitmap(
                near,
                binary,
                photo.width,
                photo.height,
                focus
            )
            depthImage = depthLayer

            // Generate mesh data for foreground and background using reconstructed depth for background
            updateProgress("Generating 3D mesh", 90)
            val maskBytes = ByteArray(photo.width * photo.height)
            val maskPixels = IntArray(maskBytes.size)
            mask.getPixels(maskPixels, 0, photo.width, 0, 0, photo.width, photo.height)
            for (i in maskPixels.indices) {
                maskBytes[i] = if ((maskPixels[i] ushr 16 and 0xFF) > 128) 255.toByte() else 0
            }

            // Create depth data from continuous nearness and pass reconstructed background depth separately
            val depthData = DepthMap.Data(photo.width, photo.height, near)
            val meshPair = MeshGenerator.generateLayeredMeshes(
                depth = depthData,
                mask = maskBytes,
                reconstructedDepth = bgDepth,
                onFgCellStatus = { status, cw, ch ->
                    Diagnostics.saveDiscontinuityMap(context, "stageD_fg_discontinuity", status, cw, ch)
                },
                onBgCellStatus = { status, cw, ch ->
                    Diagnostics.saveDiscontinuityMap(context, "stageD_bg_discontinuity", status, cw, ch)
                }
            )
            val fgMesh = meshPair.first
            val bgMesh = meshPair.second

            // Save Stage D diagnostic visualizations
            Diagnostics.saveBitmap(context, "stageD_reconstructed_rgb", blended)
            Diagnostics.saveFloatMap(context, "stageD_confidence", patchResult.confidence, photo.width, photo.height)
            Diagnostics.saveMaskOverlay(context, "stageD_mask_overlay", photo, binary, hole)
            Diagnostics.saveFloatMap(context, "stageD_reconstructed_bg_depth", bgDepth, photo.width, photo.height)
            fgMesh?.let { Diagnostics.saveMeshDiagnostics(context, "stageD_fg", it) }
            bgMesh?.let { Diagnostics.saveMeshDiagnostics(context, "stageD_bg", it) }
            Diagnostics.writeReport(
                context,
                "stageD_report.txt",
                buildString {
                    appendLine("algorithmVersion=$ALGORITHM_VERSION")
                    appendLine("size=${photo.width}x${photo.height} source=${bounds.first}x${bounds.second}")
                    appendLine("foregroundPixels=$foregroundPixels holePixels=$holePixels")
                    appendLine("patchedPixels=${patchResult.patchedPixels} patchCopies=${patchResult.copies}")
                    appendLine("fgMesh: verts=${fgMesh?.vertexCount ?: 0} tris=${(fgMesh?.indexCount ?: 0) / 3} mesh=${fgMesh?.meshWidth}x${fgMesh?.meshHeight} z=[${fgMesh?.minZ}, ${fgMesh?.maxZ}]")
                    appendLine("bgMesh: verts=${bgMesh?.vertexCount ?: 0} tris=${(bgMesh?.indexCount ?: 0) / 3} mesh=${bgMesh?.meshWidth}x${bgMesh?.meshHeight} z=[${bgMesh?.minZ}, ${bgMesh?.maxZ}]")
                }
            )

            // Save mesh files
            if (fgMesh != null) MeshGenerator.saveMesh(context, "recon_fg_mesh", fgMesh)
            if (bgMesh != null) MeshGenerator.saveMesh(context, "recon_bg_mesh", bgMesh)

            updateProgress("Saving reconstruction", 92)
            val saved = saveOutputs(
                context,
                blended,
                mask,
                depthLayer,
                bgDepthBitmap!!,
                key,
                Info(
                    cacheKey = key,
                    width = photo.width,
                    height = photo.height,
                    sourceWidth = bounds.first,
                    sourceHeight = bounds.second,
                    fullResolution = photo.width == bounds.first && photo.height == bounds.second,
                    focus = focus,
                    zoom = zoom,
                    invertDepth = invert,
                    depthSmoothing = smoothing,
                    foregroundPixels = foregroundPixels,
                    holePixels = holePixels,
                    patchedPixels = patchResult.patchedPixels,
                    patchCopies = patchResult.copies,
                    durationMs = System.currentTimeMillis() - started,
                    algorithmVersion = ALGORITHM_VERSION,
                    complete = true
                )
            )
            if (!saved) return null

            updateProgress("Ready", 100)
            return readInfo(context)
        } catch (e: OutOfMemoryError) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "Layer build failed", t)
            return null
        } finally {
            recycleQuietly(photo)
            recycleQuietly(depthBitmap)
            recycleQuietly(telea)
            recycleQuietly(patched)
            recycleQuietly(finalBg)
            recycleQuietly(maskBitmap)
            recycleQuietly(depthImage)
        }
    }

    private fun candidateSides(sourceMax: Int): List<Int> {
        val values = LinkedHashSet<Int>()
        fun add(value: Int) {
            if (value >= 64) values.add(value)
        }
        // Try the source size first so the default output keeps full resolution.
        add(sourceMax)
        add((sourceMax * 3) / 4)
        add(sourceMax / 2)
        add(1024)
        add(768)
        add(512)
        add(384)
        return values.toList()
    }

    private fun updateProgress(stage: String, percent: Int) {
        progress = Progress(stage, percent.coerceIn(0, 100))
        postUpdate()
    }

    private fun postUpdate() {
        val s = state
        val p = progress
        val i = info
        val e = error
        mainHandler.post {
            for (listener in listeners) {
                try {
                    listener.onUpdate(s, p, i, e)
                } catch (t: Throwable) {
                    Log.w(TAG, "Listener failed", t)
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------
    // Mask generation
    // ---------------------------------------------------------------------------------

    private fun nearness(bitmap: Bitmap, invert: Boolean, smoothing: Int): FloatArray {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)

        val depth = FloatArray(pixels.size)
        for (i in pixels.indices) {
            val value = ((pixels[i] ushr 16) and 0xFF) / 255f
            depth[i] = if (invert) 1f - value else value
        }
        return DepthMap.boxBlur(depth, width, height, smoothing, passes = 2)
    }

    private fun foregroundMask(
        depth: FloatArray,
        width: Int,
        height: Int,
        focus: Float
    ): ByteArray {
        // Respect the focus setting, but never let the foreground swallow most of
        // the frame. Raising the threshold in small steps keeps background content.
        var threshold = focus.coerceIn(0.02f, 0.98f)
        val pixelCount = width.toLong() * height
        val limit = (pixelCount * 0.68).toLong()
        // A mask that is (almost) empty disables the eraser layer entirely. Focus is
        // allowed to sit at the far end of the slider, so fall back to the nearest part
        // of the depth range until the foreground covers a usable area.
        val minimum = max(1024L, (pixelCount * 0.03).toLong())
        var selected = countAbove(depth, threshold)
        var guard = 0
        while (selected > limit && threshold < 0.95f && guard < 20) {
            threshold += 0.03f
            selected = countAbove(depth, threshold)
            guard++
        }
        guard = 0
        while (selected < minimum && threshold > 0.02f && guard < 60) {
            threshold -= 0.02f
            selected = countAbove(depth, threshold)
            guard++
        }

        val raw = ByteArray(width * height)
        for (i in depth.indices) {
            if (depth[i] > threshold) raw[i] = 255.toByte()
        }

        if (!ensureOpenCv()) return raw

        val mat = Mat(height, width, CvType.CV_8UC1)
        val cleaned = Mat()
        return try {
            mat.put(0, 0, raw)
            val closeKernel = Imgproc.getStructuringElement(
                Imgproc.MORPH_ELLIPSE,
                Size(3.0, 3.0)
            )
            // Use only a gentle close to seal tiny 1px pinholes without eroding thin hair/edge details
            Imgproc.morphologyEx(mat, cleaned, Imgproc.MORPH_CLOSE, closeKernel)

            val labels = Mat()
            val stats = Mat()
            val centroids = Mat()
            try {
                val count = Imgproc.connectedComponentsWithStats(
                    cleaned,
                    labels,
                    stats,
                    centroids,
                    8,
                    CvType.CV_32S
                )
                val labelArray = IntArray(width * height)
                labels.get(0, 0, labelArray)
                val minArea = max(24.0, width.toDouble() * height * 0.0001)
                val keep = BooleanArray(count)
                for (label in 1 until count) {
                    keep[label] = stats.get(label, Imgproc.CC_STAT_AREA)[0] >= minArea
                }
                val output = ByteArray(width * height)
                for (i in labelArray.indices) {
                    val label = labelArray[i]
                    if (label in 1 until count && keep[label]) output[i] = 255.toByte()
                }
                output
            } finally {
                labels.release()
                stats.release()
                centroids.release()
            }
        } finally {
            mat.release()
            cleaned.release()
        }
    }

    private fun countAbove(depth: FloatArray, threshold: Float): Long {
        var count = 0L
        for (value in depth) if (value > threshold) count++
        return count
    }

    private fun featherMask(binary: ByteArray, width: Int, height: Int): ByteArray {
        val sigma = max(1.0, min(width, height) * 0.0012)
        if (!ensureOpenCv()) return binary
        val source = Mat(height, width, CvType.CV_8UC1)
        val blurred = Mat()
        return try {
            source.put(0, 0, binary)
            Imgproc.GaussianBlur(source, blurred, Size(0.0, 0.0), sigma)
            val output = ByteArray(width * height)
            blurred.get(0, 0, output)
            output
        } finally {
            source.release()
            blurred.release()
        }
    }

    private fun edgeDilation(width: Int, height: Int): Int =
        max(3, (min(width, height) * 0.004f).roundToInt())

    /**
     * Estimates the maximum disocclusion region based on camera movement and depth
     * discontinuities. Returns a mask covering all pixels that could become visible
     * during camera translation.
     */
    /**
     * Predicts disocclusion regions using the actual MeshRenderer camera projection:
     * only foreground pixels within the projected parallax displacement of an
     * occlusion boundary can become exposed when the camera translates within its bounds.
     */
    private fun predictDisocclusionMask(
        binaryMask: ByteArray,
        depth: FloatArray,
        width: Int,
        height: Int,
        focus: Float
    ): ByteArray {
        val isForeground = BooleanArray(binaryMask.size) { binaryMask[it].toInt() != 0 }

        // Compute depth range to map nearness -> virtual scene Z [0.1, 1.0]
        var minD = Float.MAX_VALUE
        var maxD = -Float.MAX_VALUE
        for (d in depth) {
            if (d < minD) minD = d
            if (d > maxD) maxD = d
        }
        val dRange = max(1e-4f, maxD - minD)

        // Match MeshRenderer camera geometry
        val aspect = width.toFloat() / max(1, height).toFloat()
        val sceneExtentX = 2f * aspect
        val sceneExtentY = 2f
        val sceneMinZ = 0.1f
        val sceneMaxZ = 1.0f
        val sceneCenterZ = (sceneMinZ + sceneMaxZ) * 0.5f
        val halfFovY = kotlin.math.tan(Math.toRadians(45.0 / 2.0)).toFloat()
        val baseDistance = (sceneExtentY / 2f) / halfFovY
        val camZ = (baseDistance + (sceneMaxZ - sceneCenterZ)).coerceAtLeast(0.5f)
        val eyeZ = sceneCenterZ + camZ
        val maxCamOffset = (max(sceneExtentX, sceneExtentY) * 0.3f).coerceAtMost(0.5f)
        val pxPerSceneUnit = height.toFloat() / sceneExtentY

        // Multi-source BFS inward from foreground-background occlusion boundaries,
        // carrying each boundary's projected parallax shift budget.
        val remainingShift = FloatArray(depth.size) { -1f }
        val queue = ArrayDeque<Int>()
        val baseMargin = edgeDilation(width, height).toFloat()

        for (y in 1 until height - 1) {
            for (x in 1 until width - 1) {
                val idx = y * width + x
                if (!isForeground[idx]) continue

                var maxBgJump = 0f
                var minBgDepth = depth[idx]
                var touchesBg = false
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nIdx = (y + dy) * width + (x + dx)
                        if (!isForeground[nIdx]) {
                            touchesBg = true
                            val jump = abs(depth[idx] - depth[nIdx])
                            if (jump > maxBgJump) {
                                maxBgJump = jump
                                minBgDepth = depth[nIdx]
                            }
                        }
                    }
                }
                if (!touchesBg) continue

                val zFg = sceneMinZ + ((depth[idx] - minD) / dRange) * (sceneMaxZ - sceneMinZ)
                val zBg = sceneMinZ + ((minBgDepth - minD) / dRange) * (sceneMaxZ - sceneMinZ)
                val dFg = max(0.2f, eyeZ - zFg)
                val dBg = max(0.2f, eyeZ - zBg)
                val sceneShift = maxCamOffset * camZ * max(0f, zFg - zBg) / (dFg * dBg)
                val pxShift = (sceneShift * pxPerSceneUnit * DISOCCLUSION_MARGIN + baseMargin)
                    .coerceAtMost(max(width, height) * 0.2f)

                if (pxShift > remainingShift[idx]) {
                    remainingShift[idx] = pxShift
                    queue.addLast(idx)
                }
            }
        }

        val dx4 = intArrayOf(-1, 1, 0, 0, -1, 1, -1, 1)
        val dy4 = intArrayOf(0, 0, -1, 1, -1, -1, 1, 1)
        val stepCost = floatArrayOf(1f, 1f, 1f, 1f, 1.414f, 1.414f, 1.414f, 1.414f)

        while (queue.isNotEmpty()) {
            val idx = queue.removeFirst()
            val rem = remainingShift[idx]
            if (rem <= 0f) continue
            val x = idx % width
            val y = idx / width

            for (k in 0 until 8) {
                val nx = x + dx4[k]
                val ny = y + dy4[k]
                if (nx !in 0 until width || ny !in 0 until height) continue
                val nIdx = ny * width + nx
                if (!isForeground[nIdx]) continue
                val nextRem = rem - stepCost[k]
                if (nextRem > remainingShift[nIdx]) {
                    remainingShift[nIdx] = nextRem
                    queue.addLast(nIdx)
                }
            }
        }

        val result = ByteArray(depth.size)
        for (i in remainingShift.indices) {
            if (remainingShift[i] >= 0f) result[i] = 255.toByte()
        }
        return result
    }

    /**
     * Estimates background depth for hole regions by interpolating from
     * surrounding valid background depth samples.
     */
    private fun estimateBackgroundDepth(
        near: FloatArray,
        hole: ByteArray,
        binary: ByteArray,
        width: Int,
        height: Int,
        focus: Float
    ): FloatArray {
        var bgDepth = FloatArray(near.size)
        val isHole = BooleanArray(hole.size) { hole[it].toInt() != 0 }
        val isForeground = BooleanArray(binary.size) { binary[it].toInt() != 0 }
        val filled = BooleanArray(near.size) { !isHole[it] && !isForeground[it] }

        val fallbackDepth = focus.coerceIn(0f, 1f)
        for (i in near.indices) {
            bgDepth[i] = if (filled[i]) near[i] else fallbackDepth
        }

        // Propagate valid background depth inward across the entire hole/foreground region
        val iterations = max(width, height)
        val newlyFilled = BooleanArray(near.size)
        for (iter in 0 until iterations) {
            val updated = bgDepth.copyOf()
            newlyFilled.fill(false)
            var changed = false

            for (y in 0 until height) {
                val yMin = max(0, y - 1)
                val yMax = min(height - 1, y + 1)
                for (x in 0 until width) {
                    val idx = y * width + x
                    if (filled[idx]) continue

                    var sum = 0f
                    var count = 0
                    val xMin = max(0, x - 1)
                    val xMax = min(width - 1, x + 1)
                    for (ny in yMin..yMax) {
                        val row = ny * width
                        for (nx in xMin..xMax) {
                            if (nx == x && ny == y) continue
                            val nIdx = row + nx
                            if (filled[nIdx]) {
                                sum += bgDepth[nIdx]
                                count++
                            }
                        }
                    }
                    if (count > 0) {
                        updated[idx] = sum / count
                        newlyFilled[idx] = true
                        changed = true
                    }
                }
            }
            bgDepth = updated
            if (!changed) break
            for (i in newlyFilled.indices) {
                if (newlyFilled[i]) filled[i] = true
            }
        }

        // Keep reconstructed background strictly behind foreground to prevent z-fighting/bleed-through
        for (i in bgDepth.indices) {
            if (isForeground[i]) {
                bgDepth[i] = min(bgDepth[i], near[i] - 0.02f).coerceIn(0f, 1f)
            } else {
                bgDepth[i] = bgDepth[i].coerceIn(0f, 1f)
            }
        }

        return bgDepth
    }

    /**
     * Combines the projected disocclusion region with a small outward edge-bleed guard
     * around the foreground boundary so foreground pixels do not contaminate the clean plate.
     */
    private fun computeInpaintingHole(
        binary: ByteArray,
        predictedDisocclusion: ByteArray,
        width: Int,
        height: Int
    ): ByteArray {
        val edgeGuard = dilateMask(binary, width, height, edgeDilation(width, height))
        val result = ByteArray(binary.size)
        for (i in binary.indices) {
            val isEdgeGuard = edgeGuard[i].toInt() != 0 && binary[i].toInt() == 0
            val isPredicted = predictedDisocclusion[i].toInt() != 0
            result[i] = if (isEdgeGuard || isPredicted) 255.toByte() else 0
        }
        return result
    }

    private fun dilateMask(
        binary: ByteArray,
        width: Int,
        height: Int,
        radius: Int
    ): ByteArray {
        if (radius <= 0 || !ensureOpenCv()) return binary
        val source = Mat(height, width, CvType.CV_8UC1)
        val output = Mat()
        return try {
            source.put(0, 0, binary)
            val kernel = Imgproc.getStructuringElement(
                Imgproc.MORPH_ELLIPSE,
                Size((radius * 2 + 1).toDouble(), (radius * 2 + 1).toDouble())
            )
            Imgproc.dilate(source, output, kernel)
            val bytes = ByteArray(width * height)
            output.get(0, 0, bytes)
            bytes
        } finally {
            source.release()
            output.release()
        }
    }

    // ---------------------------------------------------------------------------------
    // Telea + patch synthesis + seams
    // ---------------------------------------------------------------------------------

    private fun inpaintTelea(
        photo: Bitmap,
        hole: ByteArray,
        width: Int,
        height: Int
    ): Bitmap? {
        if (!hasNonZero(hole)) return photo.copy(Bitmap.Config.ARGB_8888, true)
        val rgba = Mat()
        val bgr = Mat()
        val mask = Mat(height, width, CvType.CV_8UC1)
        val destination = Mat()
        val outputRgba = Mat()
        return try {
            Utils.bitmapToMat(photo, rgba)
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
            mask.put(0, 0, hole)
            Photo.inpaint(bgr, mask, destination, INPAINT_RADIUS, Photo.INPAINT_TELEA)
            Imgproc.cvtColor(destination, outputRgba, Imgproc.COLOR_BGR2RGBA)
            val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(outputRgba, output)
            output
        } catch (t: Throwable) {
            Log.e(TAG, "Telea inpainting failed", t)
            null
        } finally {
            rgba.release()
            bgr.release()
            mask.release()
            destination.release()
            outputRgba.release()
        }
    }

    private class PatchOutput(
        val bitmap: Bitmap,
        val copies: Int,
        val patchedPixels: Int,
        val confidence: FloatArray
    )

    /**
     * Exemplar patch synthesis. Targets are filled boundary-first; each patch is matched
     * against already known/already filled context. Candidate sources are searched on a
     * coarse image for speed, then copied from the full-resolution photo. A per-source
     * usage map discourages visibly repeating the same patch.
     */
    private fun synthesizePatches(
        photo: Bitmap,
        base: Bitmap,
        hole: ByteArray,
        width: Int,
        height: Int,
        progress: (String, Int) -> Unit
    ): PatchOutput {
        val result = IntArray(width * height)
        base.getPixels(result, 0, width, 0, 0, width, height)
        val source = IntArray(width * height)
        photo.getPixels(source, 0, width, 0, 0, width, height)
        val remaining = hole.copyOf()
        val confidence = FloatArray(width * height) { i ->
            if (hole[i].toInt() == 0) 1f else 0f
        }
        if (!hasNonZero(remaining) || !ensureOpenCv()) {
            return PatchOutput(base.copy(Bitmap.Config.ARGB_8888, true), 0, 0, confidence)
        }

        val maxSide = max(width, height)
        val scale = max(1f, maxSide.toFloat() / PATCH_SEARCH_SIDE)
        val sw = max(1, (width / scale).roundToInt())
        val sh = max(1, (height / scale).roundToInt())

        val smallPhotoBitmap = Bitmap.createScaledBitmap(photo, sw, sh, true)
        val smallBaseBitmap = Bitmap.createScaledBitmap(base, sw, sh, true)
        val smallPhoto = IntArray(sw * sh)
        val smallResult = IntArray(sw * sh)
        smallPhotoBitmap.getPixels(smallPhoto, 0, sw, 0, 0, sw, sh)
        smallBaseBitmap.getPixels(smallResult, 0, sw, 0, 0, sw, sh)
        if (smallPhotoBitmap !== photo) smallPhotoBitmap.recycle()
        if (smallBaseBitmap !== base) smallBaseBitmap.recycle()

        val smallHole = BooleanArray(sw * sh)
        for (y in 0 until sh) {
            val fy = min(height - 1, (y * scale).toInt())
            val row = fy * width
            for (x in 0 until sw) {
                val fx = min(width - 1, (x * scale).toInt())
                smallHole[y * sw + x] = hole[row + fx].toInt() != 0
            }
        }
        val smallKnown = BooleanArray(sw * sh) { !smallHole[it] }
        val smallConfidence = FloatArray(sw * sh) { if (smallKnown[it]) 1f else 0f }
        val usage = IntArray(sw * sh)

        fun luma(argb: Int): Float {
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            return 0.299f * r + 0.587f * g + 0.114f * b
        }

        val smallPhotoGradX = FloatArray(sw * sh)
        val smallPhotoGradY = FloatArray(sw * sh)
        val smallResultGradX = FloatArray(sw * sh)
        val smallResultGradY = FloatArray(sw * sh)
        for (y in 1 until sh - 1) {
            val row = y * sw
            for (x in 1 until sw - 1) {
                val idx = row + x
                smallPhotoGradX[idx] = (luma(smallPhoto[idx + 1]) - luma(smallPhoto[idx - 1])) * 0.5f
                smallPhotoGradY[idx] = (luma(smallPhoto[idx + sw]) - luma(smallPhoto[idx - sw])) * 0.5f
                smallResultGradX[idx] = (luma(smallResult[idx + 1]) - luma(smallResult[idx - 1])) * 0.5f
                smallResultGradY[idx] = (luma(smallResult[idx + sw]) - luma(smallResult[idx - sw])) * 0.5f
            }
        }

        val rFull = max(PATCH_RADIUS_FULL, min(24, min(width, height) / 120))
        val rSmall = max(2, min(4, (rFull / scale).roundToInt()))
        val candidateStep = max(
            1,
            ceil(sqrt((sw.toDouble() * sh) / MAX_CANDIDATES)).toInt()
        )

        val maskMat = Mat(height, width, CvType.CV_8UC1)
        val labels = Mat()
        val stats = Mat()
        val centroids = Mat()
        var copies = 0
        var patchedPixels = 0

        try {
            maskMat.put(0, 0, hole)
            val componentCount = Imgproc.connectedComponentsWithStats(
                maskMat,
                labels,
                stats,
                centroids,
                8,
                CvType.CV_32S
            )
            val labelArray = IntArray(width * height)
            labels.get(0, 0, labelArray)

            for (component in 1 until componentCount) {
                if (copies >= MAX_PATCH_COPIES) break
                if (cancelled.get()) break
                val area = stats.get(component, Imgproc.CC_STAT_AREA)[0]
                if (area < LARGE_COMPONENT_AREA) continue

                val left = stats.get(component, Imgproc.CC_STAT_LEFT)[0].toInt()
                val top = stats.get(component, Imgproc.CC_STAT_TOP)[0].toInt()
                val boxWidth = stats.get(component, Imgproc.CC_STAT_WIDTH)[0].toInt()
                val boxHeight = stats.get(component, Imgproc.CC_STAT_HEIGHT)[0].toInt()
                if (boxWidth < 3 || boxHeight < 3) continue

                val step = max(rFull, min(32, min(boxWidth, boxHeight) / 4))
                val right = min(width - 1, left + boxWidth - 1)
                val bottom = min(height - 1, top + boxHeight - 1)

                val queue = ArrayDeque<Int>()
                val queued = HashSet<Int>()
                fun enqueue(cx: Int, cy: Int) {
                    if (cx < 0 || cy < 0 || cx >= width || cy >= height) return
                    val index = cy * width + cx
                    if (labelArray[index] != component) return
                    if (!queued.add(index)) return
                    if (!hasRemaining(remaining, width, height, cx, cy, rFull)) return
                    queue.add(index)
                }

                var y = top
                while (y <= bottom) {
                    var x = left
                    while (x <= right) {
                        if (hasKnown(remaining, width, height, x, y, rFull)) {
                            enqueue(x, y)
                        }
                        x += step
                    }
                    y += step
                }

                // If no grid center touches a known pixel (thin/degenerate component),
                // seed with the bounding-box corners.
                if (queue.isEmpty()) {
                    enqueue(left, top)
                    enqueue(right, top)
                    enqueue(left, bottom)
                    enqueue(right, bottom)
                }

                var guard = 0
                while (queue.isNotEmpty() && copies < MAX_PATCH_COPIES && guard < 20_000) {
                    if (cancelled.get()) break
                    guard++
                    val index = queue.removeFirst()
                    val cx = index % width
                    val cy = index / width
                    if (!hasRemaining(remaining, width, height, cx, cy, rFull)) continue
                    if (!hasKnown(remaining, width, height, cx, cy, rFull)) continue

                    val sx = (cx / scale).roundToInt().coerceIn(0, sw - 1)
                    val sy = (cy / scale).roundToInt().coerceIn(0, sh - 1)
                    val best = findBestSource(
                        sx,
                        sy,
                        sw,
                        sh,
                        rSmall,
                        candidateStep,
                        smallResult,
                        smallPhoto,
                        smallKnown,
                        smallConfidence,
                        smallResultGradX,
                        smallResultGradY,
                        smallPhotoGradX,
                        smallPhotoGradY,
                        smallHole,
                        usage
                    )
                    if (best < 0) continue

                    val bestX = best % sw
                    val bestY = best / sw
                    val srcCx = (bestX * width / sw.toFloat()).roundToInt().coerceIn(0, width - 1)
                    val srcCy = (bestY * height / sh.toFloat()).roundToInt().coerceIn(0, height - 1)
                    val dx = srcCx - cx
                    val dy = srcCy - cy
                    val patchConfidence = (smallConfidence[best] * 0.92f).coerceIn(0.25f, 0.95f)

                    var copied = 0
                    for (oy in -rFull..rFull) {
                        val ty = cy + oy
                        if (ty < 0 || ty >= height) continue
                        for (ox in -rFull..rFull) {
                            val tx = cx + ox
                            if (tx < 0 || tx >= width) continue
                            val targetIndex = ty * width + tx
                            if (remaining[targetIndex].toInt() == 0) continue
                            val sourceX = (tx + dx).coerceIn(0, width - 1)
                            val sourceY = (ty + dy).coerceIn(0, height - 1)
                            val weight = 0.55f + 0.45f * (
                                1f - max(abs(ox), abs(oy)).toFloat() / rFull
                                )
                            result[targetIndex] = blendColor(
                                result[targetIndex],
                                source[sourceY * width + sourceX],
                                weight
                            )
                            confidence[targetIndex] = max(confidence[targetIndex], patchConfidence * weight)
                            remaining[targetIndex] = 0
                            copied++
                        }
                    }
                    patchedPixels += copied
                    if (copied > 0) copies++

                    // Keep the coarse guide image, confidence, and gradients in sync.
                    for (oy in -rSmall..rSmall) {
                        val ty = sy + oy
                        if (ty < 0 || ty >= sh) continue
                        for (ox in -rSmall..rSmall) {
                            val tx = sx + ox
                            if (tx < 0 || tx >= sw) continue
                            val tIdx = ty * sw + tx
                            if (smallKnown[tIdx] && !smallHole[tIdx]) continue
                            val sourceX = (bestX + ox).coerceIn(0, sw - 1)
                            val sourceY = (bestY + oy).coerceIn(0, sh - 1)
                            val sIdx = sourceY * sw + sourceX
                            smallResult[tIdx] = smallPhoto[sIdx]
                            smallResultGradX[tIdx] = smallPhotoGradX[sIdx]
                            smallResultGradY[tIdx] = smallPhotoGradY[sIdx]
                            smallKnown[tIdx] = true
                            smallConfidence[tIdx] = max(smallConfidence[tIdx], patchConfidence)
                        }
                    }

                    // Penalize reuse of this source area.
                    val usageRadius = rSmall * 3
                    for (oy in -usageRadius..usageRadius) {
                        val ty = bestY + oy
                        if (ty < 0 || ty >= sh) continue
                        for (ox in -usageRadius..usageRadius) {
                            val tx = bestX + ox
                            if (tx < 0 || tx >= sw) continue
                            usage[ty * sw + tx]++
                        }
                    }

                    // Continue filling outwards.
                    enqueue(cx + step, cy)
                    enqueue(cx - step, cy)
                    enqueue(cx, cy + step)
                    enqueue(cx, cy - step)

                    if (copies % 40 == 0) {
                        val pct = 52 + (26 * copies / MAX_PATCH_COPIES).coerceIn(0, 26)
                        progress("Patch-based texture synthesis", pct)
                    }
                }
            }
        } finally {
            maskMat.release()
            labels.release()
            stats.release()
            centroids.release()
        }

        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        output.setPixels(result, 0, width, 0, 0, width, height)
        return PatchOutput(output, copies, patchedPixels, confidence)
    }

    private fun findBestSource(
        sx: Int,
        sy: Int,
        sw: Int,
        sh: Int,
        rSmall: Int,
        candidateStep: Int,
        smallResult: IntArray,
        smallPhoto: IntArray,
        smallKnown: BooleanArray,
        smallConfidence: FloatArray,
        smallResultGradX: FloatArray,
        smallResultGradY: FloatArray,
        smallPhotoGradX: FloatArray,
        smallPhotoGradY: FloatArray,
        smallHole: BooleanArray,
        usage: IntArray
    ): Int {
        var bestScore = Float.MAX_VALUE
        var best = -1
        val maxDistSq = (sw * sw + sh * sh).toFloat().coerceAtLeast(1f)
        var cy = rSmall
        while (cy < sh - rSmall) {
            var cx = rSmall
            while (cx < sw - rSmall) {
                if (!patchIsSource(smallHole, sw, sh, cx, cy, rSmall)) {
                    var weightedSsd = 0f
                    var gradError = 0f
                    var weightSum = 0f
                    var count = 0
                    for (oy in -rSmall..rSmall) {
                        val ty = sy + oy
                        if (ty < 0 || ty >= sh) continue
                        for (ox in -rSmall..rSmall) {
                            val tx = sx + ox
                            if (tx < 0 || tx >= sw) continue
                            val tIdx = ty * sw + tx
                            if (!smallKnown[tIdx]) continue
                            val conf = smallConfidence[tIdx]
                            if (conf <= 0.05f) continue
                            val sIdx = (cy + oy) * sw + (cx + ox)
                            val a = smallResult[tIdx]
                            val b = smallPhoto[sIdx]
                            val dr = ((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF)
                            val dg = ((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF)
                            val db = (a and 0xFF) - (b and 0xFF)
                            weightedSsd += conf * (dr * dr + dg * dg + db * db).toFloat()
                            val gxDiff = abs(smallResultGradX[tIdx] - smallPhotoGradX[sIdx])
                            val gyDiff = abs(smallResultGradY[tIdx] - smallPhotoGradY[sIdx])
                            gradError += conf * (gxDiff + gyDiff)
                            weightSum += conf
                            count++
                        }
                    }
                    if (count >= max(3, rSmall * 2 + 1) && weightSum > 0.1f) {
                        val ddx = (cx - sx).toFloat()
                        val ddy = (cy - sy).toFloat()
                        val distPenalty = ((ddx * ddx + ddy * ddy) / maxDistSq) * 120f
                        val score = (weightedSsd / weightSum) +
                            (gradError / weightSum) * 1.5f +
                            distPenalty +
                            usage[cy * sw + cx] * 28f
                        if (score < bestScore) {
                            bestScore = score
                            best = cy * sw + cx
                        }
                    }
                }
                cx += candidateStep
            }
            cy += candidateStep
        }
        return best
    }

    private fun patchIsSource(
        smallHole: BooleanArray,
        sw: Int,
        sh: Int,
        cx: Int,
        cy: Int,
        radius: Int
    ): Boolean {
        for (oy in -radius..radius) {
            val y = cy + oy
            if (y < 0 || y >= sh) return false
            for (ox in -radius..radius) {
                val x = cx + ox
                if (x < 0 || x >= sw) return false
                if (smallHole[y * sw + x]) return false
            }
        }
        return true
    }

    private fun hasRemaining(
        remaining: ByteArray,
        width: Int,
        height: Int,
        cx: Int,
        cy: Int,
        radius: Int
    ): Boolean {
        for (y in max(0, cy - radius)..min(height - 1, cy + radius)) {
            val row = y * width
            for (x in max(0, cx - radius)..min(width - 1, cx + radius)) {
                if (remaining[row + x].toInt() != 0) return true
            }
        }
        return false
    }

    private fun hasKnown(
        remaining: ByteArray,
        width: Int,
        height: Int,
        cx: Int,
        cy: Int,
        radius: Int
    ): Boolean {
        for (y in max(0, cy - radius)..min(height - 1, cy + radius)) {
            val row = y * width
            for (x in max(0, cx - radius)..min(width - 1, cx + radius)) {
                if (remaining[row + x].toInt() == 0) return true
            }
        }
        return false
    }

    private fun blendColor(dst: Int, src: Int, weight: Float): Int {
        val w = weight.coerceIn(0f, 1f)
        val iw = 1f - w
        val a = (((dst ushr 24) and 0xFF) * iw + ((src ushr 24) and 0xFF) * w).toInt()
        val r = (((dst ushr 16) and 0xFF) * iw + ((src ushr 16) and 0xFF) * w).toInt()
        val g = (((dst ushr 8) and 0xFF) * iw + ((src ushr 8) and 0xFF) * w).toInt()
        val b = ((dst and 0xFF) * iw + (src and 0xFF) * w).toInt()
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    /**
     * Softens the transition between patched and original pixels. The seam mask and the
     * blur reference are computed on a coarse copy so this pass stays memory-light even
     * for full-resolution photos.
     */
    private fun blendSeams(
        synthesized: Bitmap,
        hole: ByteArray,
        width: Int,
        height: Int
    ): Bitmap {
        val maxSide = max(width, height)
        val scale = max(1f, maxSide.toFloat() / 512f)
        val sw = max(4, (width / scale).roundToInt())
        val sh = max(4, (height / scale).roundToInt())
        val band = max(2, (min(width, height) * 0.003f).roundToInt())
        val smallBand = max(1, (band / scale).roundToInt())

        val smallMask = ByteArray(sw * sh)
        for (y in 0 until sh) {
            val fy = min(height - 1, ((y + 0.5f) * height / sh).toInt())
            val row = fy * width
            for (x in 0 until sw) {
                val fx = min(width - 1, ((x + 0.5f) * width / sw).toInt())
                if (hole[row + fx].toInt() != 0) smallMask[y * sw + x] = 0xFF.toByte()
            }
        }
        val blurredMask = boxBlurBytes(smallMask, sw, sh, smallBand)

        val smallBitmap = try {
            Bitmap.createScaledBitmap(synthesized, sw, sh, true)
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Seam blend skipped: out of memory", e)
            return synthesized
        }
        val smallPixels = IntArray(sw * sh)
        smallBitmap.getPixels(smallPixels, 0, sw, 0, 0, sw, sh)
        if (smallBitmap !== synthesized) smallBitmap.recycle()
        val smallBlur = boxBlurArgb(smallPixels, sw, sh, smallBand)

        val pixels = try {
            IntArray(width * height).also {
                synthesized.getPixels(it, 0, width, 0, 0, width, height)
            }
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Seam blend skipped: out of memory", e)
            return synthesized
        }

        for (y in 0 until height) {
            val fy = (y + 0.5f) * sh / height - 0.5f
            val y0 = fy.toInt().coerceIn(0, sh - 1)
            val y1 = (y0 + 1).coerceAtMost(sh - 1)
            val ty = (fy - y0).coerceIn(0f, 1f)
            val row = y * width
            for (x in 0 until width) {
                if (hole[row + x].toInt() == 0) continue // Preserve original pixels outside mask
                val fx = (x + 0.5f) * sw / width - 0.5f
                val x0 = fx.toInt().coerceIn(0, sw - 1)
                val x1 = (x0 + 1).coerceAtMost(sw - 1)
                val tx = (fx - x0).coerceIn(0f, 1f)

                val maskValue = bilinearByte(blurredMask, sw, x0, x1, y0, y1, tx, ty)
                val proximity = 1f - abs(maskValue * 2f - 1f)
                if (proximity <= 0.02f) continue
                val color = bilinearColor(smallBlur, sw, x0, x1, y0, y1, tx, ty)
                pixels[row + x] = blendColor(pixels[row + x], color, 0.35f * proximity)
            }
        }

        synthesized.setPixels(pixels, 0, width, 0, 0, width, height)
        return synthesized
    }

    private fun bilinearByte(
        source: ByteArray,
        width: Int,
        x0: Int,
        x1: Int,
        y0: Int,
        y1: Int,
        tx: Float,
        ty: Float
    ): Float {
        val top = (source[y0 * width + x0].toInt() and 0xFF) * (1f - tx) +
            (source[y0 * width + x1].toInt() and 0xFF) * tx
        val bottom = (source[y1 * width + x0].toInt() and 0xFF) * (1f - tx) +
            (source[y1 * width + x1].toInt() and 0xFF) * tx
        return (top * (1f - ty) + bottom * ty) / 255f
    }

    private fun bilinearColor(
        source: IntArray,
        width: Int,
        x0: Int,
        x1: Int,
        y0: Int,
        y1: Int,
        tx: Float,
        ty: Float
    ): Int {
        val c00 = source[y0 * width + x0]
        val c10 = source[y0 * width + x1]
        val c01 = source[y1 * width + x0]
        val c11 = source[y1 * width + x1]
        fun channel(shift: Int): Int {
            val top = ((c00 ushr shift) and 0xFF) * (1f - tx) +
                ((c10 ushr shift) and 0xFF) * tx
            val bottom = ((c01 ushr shift) and 0xFF) * (1f - tx) +
                ((c11 ushr shift) and 0xFF) * tx
            return (top * (1f - ty) + bottom * ty).roundToInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or
            (channel(16) shl 16) or
            (channel(8) shl 8) or
            channel(0)
    }

    private fun boxBlurBytes(
        source: ByteArray,
        width: Int,
        height: Int,
        radius: Int
    ): ByteArray {
        val r = radius.coerceAtLeast(1)
        val window = r * 2 + 1
        val horizontal = IntArray(source.size)

        for (y in 0 until height) {
            val row = y * width
            var sum = 0
            for (i in -r..r) {
                sum += source[row + i.coerceIn(0, width - 1)].toInt() and 0xFF
            }
            for (x in 0 until width) {
                horizontal[row + x] = sum / window
                val remove = source[row + (x - r).coerceIn(0, width - 1)].toInt() and 0xFF
                val add = source[row + (x + r + 1).coerceIn(0, width - 1)].toInt() and 0xFF
                sum += add - remove
            }
        }

        val output = ByteArray(source.size)
        for (x in 0 until width) {
            var sum = 0
            for (i in -r..r) {
                sum += horizontal[i.coerceIn(0, height - 1) * width + x]
            }
            for (y in 0 until height) {
                output[y * width + x] = (sum / window).toByte()
                val remove = horizontal[(y - r).coerceIn(0, height - 1) * width + x]
                val add = horizontal[(y + r + 1).coerceIn(0, height - 1) * width + x]
                sum += add - remove
            }
        }
        return output
    }

    private fun boxBlurArgb(
        source: IntArray,
        width: Int,
        height: Int,
        radius: Int
    ): IntArray {
        val r = radius.coerceAtLeast(1)
        val window = r * 2 + 1
        val horizontal = IntArray(source.size)

        for (y in 0 until height) {
            val row = y * width
            var red = 0
            var green = 0
            var blue = 0
            for (i in -r..r) {
                val color = source[row + i.coerceIn(0, width - 1)]
                red += (color ushr 16) and 0xFF
                green += (color ushr 8) and 0xFF
                blue += color and 0xFF
            }
            for (x in 0 until width) {
                horizontal[row + x] = (0xFF shl 24) or
                    ((red / window) shl 16) or
                    ((green / window) shl 8) or
                    (blue / window)
                val remove = source[row + (x - r).coerceIn(0, width - 1)]
                val add = source[row + (x + r + 1).coerceIn(0, width - 1)]
                red += ((add ushr 16) and 0xFF) - ((remove ushr 16) and 0xFF)
                green += ((add ushr 8) and 0xFF) - ((remove ushr 8) and 0xFF)
                blue += (add and 0xFF) - (remove and 0xFF)
            }
        }

        val output = IntArray(source.size)
        for (x in 0 until width) {
            var red = 0
            var green = 0
            var blue = 0
            for (i in -r..r) {
                val color = horizontal[i.coerceIn(0, height - 1) * width + x]
                red += (color ushr 16) and 0xFF
                green += (color ushr 8) and 0xFF
                blue += color and 0xFF
            }
            for (y in 0 until height) {
                output[y * width + x] = (0xFF shl 24) or
                    ((red / window) shl 16) or
                    ((green / window) shl 8) or
                    (blue / window)
                val remove = horizontal[(y - r).coerceIn(0, height - 1) * width + x]
                val add = horizontal[(y + r + 1).coerceIn(0, height - 1) * width + x]
                red += ((add ushr 16) and 0xFF) - ((remove ushr 16) and 0xFF)
                green += ((add ushr 8) and 0xFF) - ((remove ushr 8) and 0xFF)
                blue += (add and 0xFF) - (remove and 0xFF)
            }
        }
        return output
    }

    // ---------------------------------------------------------------------------------
    // Layer encoding / metadata
    // ---------------------------------------------------------------------------------

    private fun alphaToBitmap(alpha: ByteArray, width: Int, height: Int): Bitmap {
        val pixels = IntArray(width * height)
        for (i in pixels.indices) {
            val v = alpha[i].toInt() and 0xFF
            pixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }

    private fun foregroundDepthBitmap(
        near: FloatArray,
        binary: ByteArray,
        width: Int,
        height: Int,
        focus: Float
    ): Bitmap {
        val pixels = IntArray(width * height)
        val base = (focus.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        for (i in pixels.indices) {
            val v = if (binary[i].toInt() != 0) {
                (near[i].coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
            } else {
                base
            }
            pixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }

    /**
     * Converts a float depth array to an ARGB_8888 bitmap (grayscale in RGB channels).
     */
    private fun floatArrayToDepthBitmap(depth: FloatArray, width: Int, height: Int): Bitmap {
        val pixels = IntArray(width * height)
        for (i in pixels.indices) {
            val v = (depth[i].coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
            pixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }

    private fun saveOutputs(
        context: Context,
        background: Bitmap,
        mask: Bitmap,
        depth: Bitmap,
        bgDepth: Bitmap,
        key: String,
        metadata: Info
    ): Boolean {
        val bgFile = ImageStore.reconstructionBackgroundFile(context)
        val maskFile = ImageStore.reconstructionMaskFile(context)
        val depthFile = ImageStore.reconstructionDepthFile(context)
        val bgDepthFile = ImageStore.reconstructionBgDepthFile(context)
        val metaFile = ImageStore.reconstructionMetadataFile(context)

        if (!encodeTo(background, bgFile, Bitmap.CompressFormat.JPEG, 92)) return false
        if (!encodeTo(mask, maskFile, Bitmap.CompressFormat.PNG, 100)) return false
        if (!encodeTo(depth, depthFile, Bitmap.CompressFormat.PNG, 100)) return false
        if (!encodeTo(bgDepth, bgDepthFile, Bitmap.CompressFormat.PNG, 100)) return false

        val json = JSONObject().apply {
            put("complete", true)
            put("algorithmVersion", metadata.algorithmVersion)
            put("cacheKey", metadata.cacheKey)
            put("width", metadata.width)
            put("height", metadata.height)
            put("sourceWidth", metadata.sourceWidth)
            put("sourceHeight", metadata.sourceHeight)
            put("fullResolution", metadata.fullResolution)
            put("focus", metadata.focus.toDouble())
            put("zoom", metadata.zoom.toDouble())
            put("invertDepth", metadata.invertDepth)
            put("depthSmoothing", metadata.depthSmoothing)
            put("foregroundPixels", metadata.foregroundPixels)
            put("holePixels", metadata.holePixels)
            put("patchedPixels", metadata.patchedPixels)
            put("patchCopies", metadata.patchCopies)
            put("durationMs", metadata.durationMs)
        }

        val temp = File(context.filesDir, "${ImageStore.RECON_META_FILE}.tmp")
        val written = try {
            FileOutputStream(temp).use { output ->
                output.write(json.toString().toByteArray(Charsets.UTF_8))
                output.flush()
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Unable to write reconstruction metadata", e)
            false
        }
        if (!written || !ImageStore.replaceFile(temp, metaFile)) {
            temp.delete()
            return false
        }

        // This is the commit point. The preview gate checks both the key and this file.
        Settings.prefs(context).edit()
            .putString(Settings.KEY_RECON_KEY, key)
            .putInt(
                Settings.KEY_RECON_GENERATION,
                Settings.prefs(context).getInt(Settings.KEY_RECON_GENERATION, 0) + 1
            )
            .apply()
        return true
    }

    private fun encodeTo(
        bitmap: Bitmap,
        target: File,
        format: Bitmap.CompressFormat,
        quality: Int
    ): Boolean {
        val temp = File(target.parentFile, "${target.name}.tmp")
        val written = try {
            FileOutputStream(temp).use { output ->
                bitmap.compress(format, quality, output)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to encode ${target.name}", e)
            false
        }
        if (!written || !ImageStore.replaceFile(temp, target)) {
            temp.delete()
            return false
        }
        return true
    }

    fun readInfo(context: Context): Info? {
        val file = ImageStore.reconstructionMetadataFile(context)
        if (!file.isFile || file.length() == 0L) return null
        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            if (!json.optBoolean("complete", false)) return null
            Info(
                cacheKey = json.optString("cacheKey", ""),
                width = json.optInt("width", 0),
                height = json.optInt("height", 0),
                sourceWidth = json.optInt("sourceWidth", 0),
                sourceHeight = json.optInt("sourceHeight", 0),
                fullResolution = json.optBoolean("fullResolution", false),
                focus = json.optDouble("focus", 0.5).toFloat(),
                zoom = json.optDouble("zoom", 1.0).toFloat(),
                invertDepth = json.optBoolean("invertDepth", false),
                depthSmoothing = json.optInt("depthSmoothing", 0),
                foregroundPixels = json.optInt("foregroundPixels", 0),
                holePixels = json.optInt("holePixels", 0),
                patchedPixels = json.optInt("patchedPixels", 0),
                patchCopies = json.optInt("patchCopies", 0),
                durationMs = json.optLong("durationMs", 0L),
                algorithmVersion = json.optInt("algorithmVersion", 0),
                complete = true
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to read reconstruction metadata", t)
            null
        }
    }

    private fun isUsable(context: Context, info: Info, expectedKey: String): Boolean {
        if (!info.complete) return false
        if (info.algorithmVersion != ALGORITHM_VERSION) return false
        if (info.cacheKey != expectedKey) return false
        if (info.width <= 0 || info.height <= 0) return false
        val files = listOf(
            ImageStore.reconstructionBackgroundFile(context),
            ImageStore.reconstructionMaskFile(context),
            ImageStore.reconstructionDepthFile(context),
            ImageStore.reconstructionBgDepthFile(context),
            ImageStore.reconstructionMetadataFile(context)
        )
        return files.all { it.isFile && it.length() > 0L }
    }

    private fun ensureOpenCv(): Boolean {
        if (cvReady.get()) return true
        return synchronized(cvReady) {
            if (cvReady.get()) return@synchronized true
            try {
                val loaded = OpenCVLoader.initDebug()
                if (loaded) cvReady.set(true) else Log.e(TAG, "OpenCV failed to load")
                loaded
            } catch (t: Throwable) {
                Log.e(TAG, "OpenCV unavailable", t)
                false
            }
        }
    }

    private fun countNonZero(values: ByteArray): Int {
        var count = 0
        for (value in values) if (value.toInt() != 0) count++
        return count
    }

    private fun hasNonZero(values: ByteArray): Boolean {
        for (value in values) if (value.toInt() != 0) return true
        return false
    }

    private fun recycleQuietly(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
    }
}
