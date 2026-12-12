package com.example.wallpaper3d

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Builds the diffusion-inpainted background layer used by the "Eraser" fill mode.
 *
 * The foreground mask is the near side of strong depth edges. It is dilated by the largest
 * possible parallax shift, then OpenCV's Telea inpainting replaces that whole band. The result
 * is written to `filesDir/bg.png` and cached against the photo/depth/settings that produced it.
 */
object BackgroundFill {

    private const val TAG = "BackgroundFill"
    private const val FILE_NAME = "bg.png"
    private const val INPAINT_RADIUS = 5.0
    private const val EDGE_THRESHOLD = 0.1f
    private const val ALGORITHM_VERSION = 1

    /** Maximum side length for inpainting. Set to Int.MAX_VALUE to disable cap (use full resolution). */
    private const val MAX_INPAINT_SIDE = Int.MAX_VALUE

    /** Memory threshold: if estimated bitmap memory exceeds this, prompt for downscale. */
    private const val MEMORY_WARNING_THRESHOLD_MB = 150

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wallpaper-bg-fill").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val cvReady = AtomicBoolean(false)
    private val buildQueued = AtomicBoolean(false)
    private val building = AtomicBoolean(false)

    private val callbackLock = Any()
    private val callbacks = mutableListOf<(Boolean) -> Unit>()

    fun file(context: Context): File = ImageStore.bgFile(context)

    fun isBuilding(): Boolean = building.get()

    /** Changes whenever the inpainted result would change. Does not include contentVersion. */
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
            append('|').append(Settings.zoom(prefs).toString())
            append('|').append(Settings.invertDepth(prefs))
            append('|').append(Settings.depthSmoothing(prefs))
        }
    }

    fun isFresh(context: Context): Boolean = isFresh(context, cacheKey(context))

    private fun isFresh(context: Context, key: String): Boolean {
        val bg = file(context)
        if (!bg.isFile || bg.length() == 0L) return false
        return Settings.prefs(context).getString(Settings.KEY_BG_KEY, null) == key
    }

    /**
     * Ensures `bg.png` matches the current inputs. [onDone] always runs on the main thread and
     * receives whether a fresh background is available. Concurrent requests share one build.
     */
    fun requestBuild(context: Context, onDone: (Boolean) -> Unit) {
        val appContext = context.applicationContext
        if (isFresh(appContext)) {
            postDone(onDone, true)
            return
        }

        synchronized(callbackLock) { callbacks.add(onDone) }
        if (buildQueued.compareAndSet(false, true)) {
            executor.execute { runBuild(appContext) }
        }
    }

    private fun runBuild(context: Context) {
        building.set(true)
        var success = false
        try {
            var attempt = 0
            while (attempt < 4) {
                val key = cacheKey(context)
                if (isFresh(context, key)) {
                    success = true
                    break
                }
                success = build(context, key)
                if (!success) break
                attempt++
            }
        } catch (e: Exception) {
            Log.e(TAG, "Background fill failed", e)
            success = false
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "Background fill ran out of memory", e)
            success = false
        } finally {
            building.set(false)
            buildQueued.set(false)
        }

        val pending = synchronized(callbackLock) {
            val snapshot = callbacks.toList()
            callbacks.clear()
            snapshot
        }
        pending.forEach { postDone(it, success) }
    }

    private fun postDone(callback: (Boolean) -> Unit, success: Boolean) {
        mainHandler.post { callback(success) }
    }

    private fun build(context: Context, key: String): Boolean {
        if (!ensureOpenCv()) return false

        var photo: Bitmap? = null
        var depthBitmap: Bitmap? = null
        var background: Bitmap? = null
        return try {
            // Decode at full resolution (no arbitrary cap)
            val decodedPhoto = ImageStore.decodePhotoBitmap(context, MAX_INPAINT_SIDE) ?: return false
            photo = decodedPhoto
            val decodedDepth = ImageStore.decodeDepthBitmap(context, MAX_INPAINT_SIDE) ?: return false
            depthBitmap = decodedDepth

            val width = decodedPhoto.width
            val height = decodedPhoto.height

            // Estimate memory usage before proceeding
            val estimatedMemoryMb = estimateMemoryMb(width, height)
            if (estimatedMemoryMb > MEMORY_WARNING_THRESHOLD_MB) {
                Log.w(TAG, "Estimated memory for inpainting: ${estimatedMemoryMb}MB, may cause OOM on low-memory devices")
            }

            val depth = if (decodedDepth.width == width && decodedDepth.height == height) {
                decodedDepth
            } else {
                Bitmap.createScaledBitmap(decodedDepth, width, height, true).also {
                    if (it !== decodedDepth) {
                        decodedDepth.recycle()
                        depthBitmap = it
                    }
                }
            }

            val prefs = Settings.prefs(context)
            val nearness = nearness(
                depth,
                Settings.invertDepth(prefs),
                Settings.depthSmoothing(prefs)
            )
            val hole = holeMask(
                nearness,
                width,
                height,
                Settings.focus(prefs),
                Settings.zoom(prefs)
            )
            val filled = inpaint(decodedPhoto, hole, width, height) ?: return false
            background = filled
            save(context, filled, key)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to build background layer", e)
            false
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "Background layer decode ran out of memory", e)
            false
        } finally {
            recycleQuietly(photo)
            recycleQuietly(depthBitmap)
            recycleQuietly(background)
        }
    }

    /** Estimates memory usage for inpainting in MB. */
    private fun estimateMemoryMb(width: Int, height: Int): Int {
        // Photo bitmap (ARGB_8888) + depth bitmap (ARGB_8888) + nearness FloatArray + hole ByteArray
        // + OpenCV Mats (multiple) + output bitmap
        val pixels = width.toLong() * height.toLong()
        val bitmapBytes = pixels * 4L * 3L // 3 bitmaps (photo, depth, output)
        val floatArrayBytes = pixels * 4L // nearness FloatArray
        val byteArrayBytes = pixels // hole ByteArray
        val opencvOverhead = pixels * 8L * 4L // ~4 Mats at 8 bytes per pixel (CV_32F/CV_8U)
        val totalBytes = bitmapBytes + floatArrayBytes + byteArrayBytes + opencvOverhead
        return (totalBytes / (1024 * 1024)).toInt()
    }

    private fun ensureOpenCv(): Boolean {
        if (cvReady.get()) return true
        return synchronized(cvReady) {
            if (cvReady.get()) return@synchronized true
            try {
                val loaded = OpenCVLoader.initDebug()
                if (loaded) {
                    cvReady.set(true)
                } else {
                    Log.e(TAG, "OpenCV native library failed to load")
                }
                loaded
            } catch (t: Throwable) {
                Log.e(TAG, "OpenCV native library is unavailable", t)
                false
            }
        }
    }

    /** Top-down nearness values (bright/depth or inverted), blurred like the render depth. */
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

    /**
     * Near-side edge pixels (`depth >= focus`) that border a jump larger than
     * [EDGE_THRESHOLD], then dilated by the maximum parallax shift plus 10% safety.
     */
    private fun holeMask(
        depth: FloatArray,
        width: Int,
        height: Int,
        focus: Float,
        zoom: Float
    ): ByteArray {
        val foreground = ByteArray(width * height)
        for (y in 0 until height) {
            val row = y * width
            val upRow = (y - 1).coerceAtLeast(0) * width
            val downRow = (y + 1).coerceAtMost(height - 1) * width
            for (x in 0 until width) {
                val i = row + x
                val value = depth[i]
                if (value < focus) continue

                val left = depth[row + (x - 1).coerceAtLeast(0)]
                val right = depth[row + (x + 1).coerceAtMost(width - 1)]
                val up = depth[upRow + x]
                val down = depth[downRow + x]
                val jump = maxOf(
                    abs(value - left),
                    abs(value - right),
                    abs(value - up),
                    abs(value - down)
                )
                if (jump > EDGE_THRESHOLD) foreground[i] = 1
            }
        }

        val safeZoom = zoom.coerceIn(Settings.MIN_ZOOM, Settings.MAX_ZOOM)
        val shift = (((1f - 1f / safeZoom) / 2f) * width * 1.1f)
            .roundToInt()
            .coerceAtLeast(1)

        // Distance to the nearest foreground pixel gives an exact dilation by `shift`.
        val inverted = ByteArray(width * height) { i ->
            if (foreground[i].toInt() == 0) 255.toByte() else 0
        }
        val invertedMat = Mat(height, width, CvType.CV_8UC1)
        val distance = Mat()
        return try {
            invertedMat.put(0, 0, inverted)
            Imgproc.distanceTransform(invertedMat, distance, Imgproc.DIST_L2, 3)
            val values = FloatArray(width * height)
            distance.get(0, 0, values)
            val limit = shift.toFloat()
            ByteArray(values.size) { i -> if (values[i] <= limit) 255.toByte() else 0 }
        } finally {
            invertedMat.release()
            distance.release()
        }
    }

    private fun inpaint(
        photo: Bitmap,
        hole: ByteArray,
        width: Int,
        height: Int
    ): Bitmap? {
        var hasHole = false
        for (value in hole) {
            if (value.toInt() != 0) {
                hasHole = true
                break
            }
        }
        if (!hasHole) {
            return photo.copy(Bitmap.Config.ARGB_8888, false)
        }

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
            Log.e(TAG, "OpenCV inpaint failed", t)
            null
        } finally {
            rgba.release()
            bgr.release()
            mask.release()
            destination.release()
            outputRgba.release()
        }
    }

    private fun save(context: Context, bitmap: Bitmap, key: String): Boolean {
        val temp = File(context.filesDir, "$FILE_NAME.tmp")
        val written = try {
            FileOutputStream(temp).use { output ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to encode background layer", e)
            false
        }

        if (!written) {
            temp.delete()
            return false
        }
        if (!ImageStore.replaceFile(temp, file(context))) {
            temp.delete()
            return false
        }
        Settings.prefs(context)
            .edit()
            .putString(Settings.KEY_BG_KEY, key)
            .apply()
        return true
    }

    /**
     * Returns the current background layer if it matches the settings, with the "Background
     * blur" slider baked in. The result is a fresh bitmap owned by the caller.
     */
    fun loadBackgroundBitmap(context: Context): Bitmap? {
        if (!isFresh(context)) return null
        val decoded = ImageStore.decodeBackgroundBitmap(context, MAX_INPAINT_SIDE) ?: return null
        val radius = Settings.bgBlur(Settings.prefs(context))
        if (radius <= 0) return decoded
        return blurBitmap(decoded, radius)
    }

    private fun blurBitmap(source: Bitmap, radius: Int): Bitmap {
        val width = source.width
        val height = source.height
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)

        val target = source.copy(Bitmap.Config.ARGB_8888, true) ?: return source
        if (target !== source) source.recycle()

        val blurred = boxBlurArgb(pixels, width, height, radius)
        target.setPixels(blurred, 0, width, 0, 0, width, height)
        return target
    }

    private fun boxBlurArgb(
        source: IntArray,
        width: Int,
        height: Int,
        radius: Int
    ): IntArray {
        val r = radius.coerceIn(0, Settings.MAX_BG_BLUR)
        if (r == 0) return source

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

    private fun recycleQuietly(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
    }
}
