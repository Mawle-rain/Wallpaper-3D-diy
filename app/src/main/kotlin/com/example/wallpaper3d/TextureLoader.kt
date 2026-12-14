package com.example.wallpaper3d

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Decodes the reconstruction layers and generates 3D mesh buffers off the GL thread.
 * The preprocessing stage must already be complete; this class never runs inpainting.
 */
object TextureLoader {

    private const val TAG = "TextureLoader"

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wallpaper-texture-loader").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    fun request(
        context: Context,
        invert: Boolean,
        smoothing: Int,
        bgBlur: Int,
        onReady: (PreparedMesh) -> Unit,
        onError: (String) -> Unit
    ) {
        val appContext = context.applicationContext
        executor.execute {
            val result = try {
                load(appContext, invert, smoothing, bgBlur)
            } catch (e: OutOfMemoryError) {
                Log.e(TAG, "Texture/mesh load ran out of memory", e)
                null
            } catch (t: Throwable) {
                Log.e(TAG, "Texture/mesh load failed", t)
                null
            }
            mainHandler.post {
                if (result == null) {
                    onError("Unable to load the reconstructed layers and mesh")
                } else {
                    onReady(result)
                }
            }
        }
    }

    private fun load(
        context: Context,
        invert: Boolean,
        smoothing: Int,
        bgBlur: Int
    ): PreparedMesh? {
        val info = BackgroundReconstruction.readInfo(context) ?: return null
        if (!BackgroundReconstruction.isReady(context)) return null

        val sides = mutableListOf(max(info.width, info.height))
        var side = max(info.width, info.height)
        while (side > 640) {
            side = (side * 3) / 4
            if (side >= 512) sides.add(side)
        }
        sides.add(1024)
        sides.add(768)
        sides.add(512)

        var lastError: Throwable? = null
        for (candidate in sides.distinct()) {
            try {
                return loadAt(context, info, invert, smoothing, bgBlur, candidate)
            } catch (e: OutOfMemoryError) {
                lastError = e
                System.gc()
            } catch (t: Throwable) {
                lastError = t
            }
        }
        Log.e(TAG, "All texture/mesh sizes failed", lastError)
        return null
    }

    private fun loadAt(
        context: Context,
        info: BackgroundReconstruction.Info,
        invert: Boolean,
        smoothing: Int,
        bgBlur: Int,
        side: Int
    ): PreparedMesh? {
        val photo = ImageStore.decodeStoredPhotoBitmap(context, side) ?: return null
        if (photo.width <= 1 || photo.height <= 1) {
            photo.recycle()
            return null
        }

        var background: Bitmap? = null
        var maskBitmap: Bitmap? = null
        var fgDepthBitmap: Bitmap? = null
        var bgDepthBitmap: Bitmap? = null
        var success = false
        try {
            background = ImageStore.decodeReconstructionBackground(context, side) ?: return null
            maskBitmap = ImageStore.decodeReconstructionMask(context, side) ?: return null
            fgDepthBitmap = ImageStore.decodeReconstructionDepth(context, side) ?: return null
            bgDepthBitmap = ImageStore.decodeReconstructionBgDepth(context, side) ?: return null

            val bg = background ?: return null
            val maskSource = maskBitmap ?: return null
            val fgSource = fgDepthBitmap ?: return null

            // Validate aspect ratios match
            val photoAspect = photo.width.toFloat() / photo.height.toFloat()
            if (!sameAspect(photoAspect, info.width, info.height) ||
                !sameAspect(photoAspect, bg.width, bg.height) ||
                !sameAspect(photoAspect, maskSource.width, maskSource.height) ||
                !sameAspect(photoAspect, fgSource.width, fgSource.height)
            ) {
                return null
            }

            // Extract mask and fgDepth as byte arrays
            val maskWidth = maskSource.width
            val maskHeight = maskSource.height
            val mask = extractLuminance(maskSource, maskWidth, maskHeight)
            maskBitmap.recycle()
            maskBitmap = null
            val fgDepth = extractLuminance(fgSource, maskWidth, maskHeight)
            fgDepthBitmap.recycle()
            fgDepthBitmap = null

            // Extract background depth for reconstructed regions
            val bgDepthSource = bgDepthBitmap ?: return null
            val bgDepth = extractLuminance(bgDepthSource, maskWidth, maskHeight)
            bgDepthBitmap.recycle()
            bgDepthBitmap = null

            // Load depth map for mesh generation
            val depth = DepthMap.load(context, invert, smoothing, side) ?: return null

            // Convert bgDepth byte array to FloatArray (0-1 range)
            val bgDepthFloat = FloatArray(bgDepth.size)
            for (i in bgDepth.indices) {
                bgDepthFloat[i] = (bgDepth[i].toInt() and 0xFF) / 255f
            }

            // Try to load cached meshes first
            var fgMesh = MeshGenerator.loadMesh(context, "recon_fg_mesh")
            var bgMesh = MeshGenerator.loadMesh(context, "recon_bg_mesh")

            // Generate if not cached
            if (fgMesh == null || bgMesh == null) {
                val meshPair = MeshGenerator.generateLayeredMeshes(depth, mask, bgDepthFloat)
                fgMesh = meshPair.first
                bgMesh = meshPair.second
                if (fgMesh != null) MeshGenerator.saveMesh(context, "recon_fg_mesh", fgMesh)
                if (bgMesh != null) MeshGenerator.saveMesh(context, "recon_bg_mesh", bgMesh)
            }

            // Apply background blur
            val blurred = applyBackgroundBlur(bg, bgBlur)
            background = blurred

            // Create depth visualization for debugging
            val depthVis = createDepthVisualization(depth, photo.width, photo.height)

            // Scene bounds
            var minX = Float.MAX_VALUE
            var maxX = -Float.MAX_VALUE
            var minY = Float.MAX_VALUE
            var maxY = -Float.MAX_VALUE
            var minZ = Float.MAX_VALUE
            var maxZ = -Float.MAX_VALUE

            fgMesh?.let {
                if (it.minX < minX) minX = it.minX
                if (it.maxX > maxX) maxX = it.maxX
                if (it.minY < minY) minY = it.minY
                if (it.maxY > maxY) maxY = it.maxY
                if (it.minZ < minZ) minZ = it.minZ
                if (it.maxZ > maxZ) maxZ = it.maxZ
            }
            bgMesh?.let {
                if (it.minX < minX) minX = it.minX
                if (it.maxX > maxX) maxX = it.maxX
                if (it.minY < minY) minY = it.minY
                if (it.maxY > maxY) maxY = it.maxY
                if (it.minZ < minZ) minZ = it.minZ
                if (it.maxZ > maxZ) maxZ = it.maxZ
            }

            // Fallback bounds if no mesh
            if (minX == Float.MAX_VALUE) {
                minX = -1f; maxX = 1f; minY = -1f; maxY = 1f; minZ = 0.1f; maxZ = 1f
            }

            val prepared = PreparedMesh(
                photo = photo,
                background = blurred,
                depthVisualization = depthVis,
                mask = mask,
                maskWidth = maskWidth,
                maskHeight = maskHeight,
                fgVertices = fgMesh?.vertices,
                fgIndices = fgMesh?.indices,
                fgVertexCount = fgMesh?.vertexCount ?: 0,
                fgIndexCount = fgMesh?.indexCount ?: 0,
                bgVertices = bgMesh?.vertices,
                bgIndices = bgMesh?.indices,
                bgVertexCount = bgMesh?.vertexCount ?: 0,
                bgIndexCount = bgMesh?.indexCount ?: 0,
                minX = minX, maxX = maxX,
                minY = minY, maxY = maxY,
                minZ = minZ, maxZ = maxZ,
                info = info
            )
            success = true
            Log.d(TAG, "loaded at side=$side layer=${maskWidth}x$maskHeight fgTris=${fgMesh?.indexCount ?: 0}/3 bgTris=${bgMesh?.indexCount ?: 0}/3")
            return prepared
        } finally {
            if (!success) {
                recycleLayer(background)
                recycleLayer(maskBitmap)
                recycleLayer(fgDepthBitmap)
                recycleLayer(bgDepthBitmap)
                if (!photo.isRecycled) photo.recycle()
            }
        }
    }

    private fun sameAspect(aspect: Float, width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val other = width.toFloat() / height.toFloat()
        return kotlin.math.abs(aspect - other) / kotlin.math.max(aspect, other) <= 0.02f
    }

    private fun recycleLayer(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
    }

    /** Creates a grayscale visualization of the depth map for debugging. */
    private fun createDepthVisualization(depth: DepthMap.Data, width: Int, height: Int): Bitmap {
        val scaleX = depth.width.toFloat() / width
        val scaleY = depth.height.toFloat() / height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val sx = (x * scaleX).toInt().coerceIn(0, depth.width - 1)
                val sy = (y * scaleY).toInt().coerceIn(0, depth.height - 1)
                val d = depth.values[sy * depth.width + sx]
                val v = (d * 255).toInt().coerceIn(0, 255)
                pixels[y * width + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }

    /** Extracts the red channel as upright luminance, scaling to the target size if needed. */
    private fun extractLuminance(source: Bitmap, width: Int, height: Int): ByteArray {
        val bitmap = if (source.width != width || source.height != height) {
            Bitmap.createScaledBitmap(source, width, height, true)
        } else {
            source
        }
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        if (bitmap !== source) bitmap.recycle()
        return ByteArray(w * h) { i -> ((pixels[i] ushr 16) and 0xFF).toByte() }
    }

    private fun applyBackgroundBlur(source: Bitmap, radius: Int): Bitmap {
        val r = radius.coerceIn(0, Settings.MAX_BG_BLUR)
        if (r <= 0) return source
        val width = source.width
        val height = source.height
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)
        val blurred = boxBlurArgb(pixels, width, height, r)
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        output.setPixels(blurred, 0, width, 0, 0, width, height)
        source.recycle()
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
}