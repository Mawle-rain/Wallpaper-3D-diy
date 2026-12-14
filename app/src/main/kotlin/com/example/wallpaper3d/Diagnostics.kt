package com.example.wallpaper3d

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Writes intermediate pipeline visualizations to app-specific external/internal storage
 * so geometry, depth, and mask defects can be inspected directly via ADB.
 */
object Diagnostics {

    private const val TAG = "Diagnostics"

    fun outputDir(context: Context): File {
        val base = context.getExternalFilesDir("diagnostics") ?: File(context.filesDir, "diagnostics")
        if (!base.exists()) base.mkdirs()
        return base
    }

    fun saveFloatMap(
        context: Context,
        name: String,
        values: FloatArray,
        width: Int,
        height: Int
    ) {
        if (values.size < width * height || width <= 0 || height <= 0) return
        var minV = Float.MAX_VALUE
        var maxV = -Float.MAX_VALUE
        for (i in 0 until width * height) {
            val v = values[i]
            if (v < minV) minV = v
            if (v > maxV) maxV = v
        }
        val range = max(1e-5f, maxV - minV)
        val pixels = IntArray(width * height)
        for (i in pixels.indices) {
            val n = ((values[i] - minV) / range).coerceIn(0f, 1f)
            val g = (n * 255f).toInt().coerceIn(0, 255)
            pixels[i] = Color.rgb(g, g, g)
        }
        val bmp = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        saveBitmap(context, name, bmp)
        bmp.recycle()
    }

    fun saveMask(
        context: Context,
        name: String,
        mask: ByteArray,
        width: Int,
        height: Int
    ) {
        if (mask.size < width * height || width <= 0 || height <= 0) return
        val pixels = IntArray(width * height)
        for (i in pixels.indices) {
            val v = mask[i].toInt() and 0xFF
            pixels[i] = Color.rgb(v, v, v)
        }
        val bmp = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        saveBitmap(context, name, bmp)
        bmp.recycle()
    }

    fun saveBitmap(context: Context, name: String, bitmap: Bitmap) {
        val file = File(outputDir(context), "$name.png")
        try {
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to save diagnostic $name", t)
        }
    }

    /**
     * Visualizes per-quad mesh cell status:
     *  - Green: kept triangle pair
     *  - Red: rejected due to depth discontinuity
     *  - Dark gray: skipped due to mask
     */
    fun saveDiscontinuityMap(
        context: Context,
        name: String,
        cellStatus: ByteArray,
        cellsW: Int,
        cellsH: Int
    ) {
        if (cellStatus.size < cellsW * cellsH || cellsW <= 0 || cellsH <= 0) return
        val pixels = IntArray(cellsW * cellsH)
        for (i in pixels.indices) {
            pixels[i] = when (cellStatus[i].toInt()) {
                1 -> Color.rgb(40, 200, 80)   // kept
                2 -> Color.rgb(230, 40, 40)   // rejected by discontinuity
                else -> Color.rgb(30, 30, 35) // skipped by mask
            }
        }
        val bmp = Bitmap.createBitmap(pixels, cellsW, cellsH, Bitmap.Config.ARGB_8888)
        val scaled = Bitmap.createScaledBitmap(bmp, min(1024, cellsW * 4), min(1024, cellsH * 4), false)
        saveBitmap(context, name, scaled)
        if (scaled !== bmp) scaled.recycle()
        bmp.recycle()
    }

    /**
     * Renders mesh wireframe and depth-colored triangles in UV space for connectivity inspection.
     */
    fun saveMeshDiagnostics(
        context: Context,
        prefix: String,
        mesh: MeshGenerator.MeshData,
        outWidth: Int = 768,
        outHeight: Int = 768
    ) {
        if (mesh.vertexCount <= 0 || mesh.indexCount <= 0) return
        val w = outWidth.coerceAtLeast(256)
        val h = outHeight.coerceAtLeast(256)

        val verts = FloatArray(mesh.vertexCount * 5)
        mesh.vertices.duplicate().apply { position(0); get(verts) }
        val indices = ShortArray(mesh.indexCount)
        mesh.indices.duplicate().apply { position(0); get(indices) }

        val zRange = max(1e-5f, mesh.maxZ - mesh.minZ)

        // Save valid vertex map in UV space (white = valid emitted vertex, dark = unused)
        val vertBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val vertCanvas = Canvas(vertBmp)
        vertCanvas.drawColor(Color.rgb(18, 18, 22))
        val vertPaint = Paint().apply {
            color = Color.rgb(90, 220, 255)
            style = Paint.Style.FILL
            isAntiAlias = false
        }
        for (i in 0 until mesh.vertexCount) {
            val vx = verts[i * 5 + 3] * (w - 1)
            val vy = (1f - verts[i * 5 + 4]) * (h - 1)
            vertCanvas.drawRect(vx - 1f, vy - 1f, vx + 1f, vy + 1f, vertPaint)
        }
        saveBitmap(context, "${prefix}_valid_vertices", vertBmp)
        vertBmp.recycle()

        // 1. Untextured depth-colored triangles + wireframe
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.BLACK)

        val fillPaint = Paint().apply { style = Paint.Style.FILL; isAntiAlias = false }
        val wirePaint = Paint().apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = Color.argb(90, 0, 255, 180)
            isAntiAlias = false
        }

        val path = android.graphics.Path()
        for (t in 0 until indices.size / 3) {
            val i0 = (indices[t * 3].toInt() and 0xFFFF) * 5
            val i1 = (indices[t * 3 + 1].toInt() and 0xFFFF) * 5
            val i2 = (indices[t * 3 + 2].toInt() and 0xFFFF) * 5
            if (i0 + 4 >= verts.size || i1 + 4 >= verts.size || i2 + 4 >= verts.size) continue

            val x0 = verts[i0 + 3] * (w - 1)
            val y0 = (1f - verts[i0 + 4]) * (h - 1)
            val x1 = verts[i1 + 3] * (w - 1)
            val y1 = (1f - verts[i1 + 4]) * (h - 1)
            val x2 = verts[i2 + 3] * (w - 1)
            val y2 = (1f - verts[i2 + 4]) * (h - 1)

            val avgZ = (verts[i0 + 2] + verts[i1 + 2] + verts[i2 + 2]) / 3f
            val shade = (((avgZ - mesh.minZ) / zRange) * 220f + 35f).toInt().coerceIn(35, 255)
            fillPaint.color = Color.rgb(shade, shade, shade)

            path.reset()
            path.moveTo(x0, y0)
            path.lineTo(x1, y1)
            path.lineTo(x2, y2)
            path.close()
            canvas.drawPath(path, fillPaint)
            canvas.drawPath(path, wirePaint)
        }
        saveBitmap(context, "${prefix}_connectivity_depth", bmp)
        bmp.recycle()
    }

    fun writeReport(context: Context, name: String, content: String) {
        val file = File(outputDir(context), name)
        try {
            file.writeText(content)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to write diagnostic report $name", t)
        }
    }

    /**
     * Overlays a mask on top of the source photo:
     *  - foreground mask pixels in translucent cyan,
     *  - reconstruction hole mask pixels in translucent red.
     */
    fun saveMaskOverlay(
        context: Context,
        name: String,
        photo: Bitmap,
        fgMask: ByteArray,
        holeMask: ByteArray
    ) {
        val w = photo.width
        val h = photo.height
        if (fgMask.size < w * h || holeMask.size < w * h) return
        val pixels = IntArray(w * h)
        photo.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val c = pixels[i]
            var r = (c ushr 16) and 0xFF
            var g = (c ushr 8) and 0xFF
            var b = c and 0xFF
            val isFg = fgMask[i].toInt() != 0
            val isHole = holeMask[i].toInt() != 0
            if (isFg) {
                r = (r * 0.65f).toInt()
                g = (g * 0.65f + 90f).toInt().coerceAtMost(255)
                b = (b * 0.65f + 90f).toInt().coerceAtMost(255)
            } else if (isHole) {
                r = (r * 0.55f + 115f).toInt().coerceAtMost(255)
                g = (g * 0.55f).toInt()
                b = (b * 0.55f).toInt()
            }
            pixels[i] = Color.rgb(r, g, b)
        }
        val bmp = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        saveBitmap(context, name, bmp)
        bmp.recycle()
    }
}
