package com.example.wallpaper3d

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix

/**
 * Loads the depth map, keeps only the red channel (Depth Anything V2 uses brighter =
 * nearer) and runs a small separable box blur. Two box passes approximate a Gaussian and
 * soften the tearing that a hard depth edge would produce.
 */
object DepthMap {

    class Data(val width: Int, val height: Int, val values: FloatArray)

    /**
     * @param invert treat darker pixels as nearer instead of brighter ones.
     * @param smoothingRadius blur radius in depth-map pixels, 0..[Settings.MAX_DEPTH_SMOOTHING].
     */
    fun load(context: Context, invert: Boolean, smoothingRadius: Int): Data? {
        val original = ImageStore.decodeDepthBitmap(context, ImageStore.MAX_LOAD_DEPTH)
            ?: return null

        // GL texture space has v = 0 at the bottom; Bitmap rows start at the top.
        val bitmap = flipVertically(original)
        if (bitmap !== original) original.recycle()

        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        bitmap.recycle()

        val depth = FloatArray(width * height)
        for (i in pixels.indices) {
            val value = ((pixels[i] ushr 16) and 0xFF) / 255f
            depth[i] = if (invert) 1f - value else value
        }

        val radius = smoothingRadius.coerceIn(0, Settings.MAX_DEPTH_SMOOTHING)
        return Data(width, height, boxBlur(depth, width, height, radius, passes = 2))
    }

    private fun flipVertically(bitmap: Bitmap): Bitmap {
        val matrix = Matrix().apply { postScale(1f, -1f) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false)
    }

    /** Two separable box passes; edges are clamped so no dark/transparent border appears. */
    internal fun boxBlur(
        source: FloatArray,
        width: Int,
        height: Int,
        radius: Int,
        passes: Int
    ): FloatArray {
        if (radius <= 0) return source
        val a = source
        val b = FloatArray(source.size)
        repeat(passes) {
            blurHorizontal(a, b, width, height, radius)
            blurVertical(b, a, width, height, radius)
        }
        return a
    }

    private fun blurHorizontal(
        src: FloatArray,
        dst: FloatArray,
        width: Int,
        height: Int,
        radius: Int
    ) {
        val norm = 1f / (radius * 2 + 1)
        for (y in 0 until height) {
            val row = y * width
            var sum = 0f
            for (i in -radius..radius) {
                sum += src[row + i.coerceIn(0, width - 1)]
            }
            for (x in 0 until width) {
                dst[row + x] = sum * norm
                val remove = (x - radius).coerceIn(0, width - 1)
                val add = (x + radius + 1).coerceIn(0, width - 1)
                sum += src[row + add] - src[row + remove]
            }
        }
    }

    private fun blurVertical(
        src: FloatArray,
        dst: FloatArray,
        width: Int,
        height: Int,
        radius: Int
    ) {
        val norm = 1f / (radius * 2 + 1)
        for (x in 0 until width) {
            var sum = 0f
            for (i in -radius..radius) {
                sum += src[i.coerceIn(0, height - 1) * width + x]
            }
            for (y in 0 until height) {
                dst[y * width + x] = sum * norm
                val remove = (y - radius).coerceIn(0, height - 1)
                val add = (y + radius + 1).coerceIn(0, height - 1)
                sum += src[add * width + x] - src[remove * width + x]
            }
        }
    }
}
