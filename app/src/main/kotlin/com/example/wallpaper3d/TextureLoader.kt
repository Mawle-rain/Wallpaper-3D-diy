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

            val prepared = loadBlocking(appContext, invert, smoothing)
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
        var photo: Bitmap? = null
        return try {
            val decoded = ImageStore.decodePhotoBitmap(context, ImageStore.MAX_LOAD_PHOTO)
                ?: return null
            photo = decoded
            val depth = DepthMap.load(context, invert, smoothing)
            if (depth == null) {
                decoded.recycle()
                null
            } else {
                PreparedTextures(decoded, depth)
            }
        } catch (e: Exception) {
            recycleQuietly(photo)
            null
        } catch (e: OutOfMemoryError) {
            recycleQuietly(photo)
            null
        }
    }

    private fun recycleQuietly(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
    }
}
