package com.example.wallpaper3d

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Photo bitmap plus processed depth data, ready for a GL-thread upload. */
class PreparedTextures(val photo: Bitmap, val depth: DepthMap.Data) {
    val photoAspect: Float
        get() = photo.width.toFloat() / photo.height.toFloat()

    fun recycle() {
        if (!photo.isRecycled) photo.recycle()
    }
}

/**
 * Decodes and processes depth/photo data on a background thread. Only the newest request
 * survives, so dragging the smoothing slider cannot pile up full-resolution decodes.
 *
 * The callback runs on the main thread; callers then hand the result to the GL thread with
 * `GLSurfaceView.queueEvent { renderer.applyPrepared(prepared) }`.
 */
object TextureLoader {

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wallpaper-texture-loader").apply { isDaemon = true }
    }

    private val latestVersion = AtomicInteger(Int.MIN_VALUE)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun request(
        context: Context,
        version: Int,
        invert: Boolean,
        smoothing: Int,
        onReady: (PreparedTextures) -> Unit
    ) {
        latestVersion.set(version)
        val appContext = context.applicationContext

        executor.execute {
            if (latestVersion.get() != version) return@execute

            val prepared = loadBlockingWithFallback(appContext, invert, smoothing)
            if (prepared == null) return@execute

            if (latestVersion.get() != version) {
                prepared.recycle()
                return@execute
            }

            mainHandler.post {
                if (latestVersion.get() == version) {
                    onReady(prepared)
                } else {
                    prepared.recycle()
                }
            }
        }
    }

    /** Blocking decode used for the very first surface creation. */
    fun loadBlocking(context: Context, invert: Boolean, smoothing: Int): PreparedTextures? {
        return loadBlockingWithFallback(context, invert, smoothing)
    }

    /**
     * Attempts to load at full resolution, falling back to lower resolutions on OOM.
     * Returns the highest resolution that succeeds.
     */
    private fun loadBlockingWithFallback(
        context: Context,
        invert: Boolean,
        smoothing: Int
    ): PreparedTextures? {
        var photo: Bitmap? = null
        var maxSide = ImageStore.MAX_LOAD_PHOTO

        // Try progressively lower resolutions on OOM
        while (maxSide >= 512) {
            photo = null
            try {
                val decoded = ImageStore.decodePhotoBitmap(context, maxSide) ?: return null
                photo = decoded
                val depth = DepthMap.load(context, invert, smoothing)
                if (depth == null) {
                    decoded.recycle()
                    return null
                }
                return PreparedTextures(decoded, depth)
            } catch (e: OutOfMemoryError) {
                recycleQuietly(photo)
                maxSide = maxSide / 2
                System.gc()
            } catch (e: Exception) {
                recycleQuietly(photo)
                return null
            }
        }
        return null
    }

    private fun recycleQuietly(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
    }
}
