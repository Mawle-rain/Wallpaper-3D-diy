package com.example.wallpaper3d

import android.graphics.Bitmap
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/**
 * Complete prepared data for one frame of the 3D mesh renderer.
 *
 * Contains textures, mesh buffers, and scene metadata.
 * All data is ready for GPU upload.
 */
class PreparedMesh(
    val photo: Bitmap,
    val background: Bitmap,
    val depthVisualization: Bitmap, // for debugging/fallback
    val mask: ByteArray,
    val maskWidth: Int,
    val maskHeight: Int,

    // Foreground mesh
    val fgVertices: FloatBuffer?,
    val fgIndices: ShortBuffer?,
    val fgVertexCount: Int,
    val fgIndexCount: Int,

    // Background mesh
    val bgVertices: FloatBuffer?,
    val bgIndices: ShortBuffer?,
    val bgVertexCount: Int,
    val bgIndexCount: Int,

    // Scene bounds for camera framing
    val minX: Float,
    val maxX: Float,
    val minY: Float,
    val maxY: Float,
    val minZ: Float,
    val maxZ: Float,

    // Metadata for cache validation
    val info: BackgroundReconstruction.Info
) {

    val photoAspect: Float
        get() = photo.width.toFloat() / photo.height.toFloat()

    fun recycle() {
        if (!photo.isRecycled) photo.recycle()
        if (!background.isRecycled) background.recycle()
        if (!depthVisualization.isRecycled) depthVisualization.recycle()
    }
}

/**
 * Simplified version for when mesh generation is not yet available.
 * Falls back to the old renderer's PreparedTextures format.
 */
class PreparedTextures(
    val photo: Bitmap,
    val background: Bitmap,
    val mask: ByteArray,
    val maskWidth: Int,
    val maskHeight: Int,
    val fgDepth: ByteArray,
    val depth: DepthMap.Data,
    val info: BackgroundReconstruction.Info
) {
    val photoAspect: Float
        get() = photo.width.toFloat() / photo.height.toFloat()

    val textureWidth: Int get() = maskWidth
    val textureHeight: Int get() = maskHeight

    fun recycle() {
        if (!photo.isRecycled) photo.recycle()
        if (!background.isRecycled) background.recycle()
    }
}