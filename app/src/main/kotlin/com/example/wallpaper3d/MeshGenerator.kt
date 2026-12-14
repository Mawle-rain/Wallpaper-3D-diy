package com.example.wallpaper3d

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Generates 3D mesh geometry from depth map and foreground mask.
 *
 * The mesh is built as a regular grid in UV space [0,1] x [0,1], with vertex
 * positions computed from depth values. Triangles crossing large depth
 * discontinuities are rejected to prevent stretching across object boundaries.
 *
 * Outputs:
 *  - vertices: FloatBuffer with (x, y, z, u, v) per vertex
 *  - indices: ShortBuffer with triangle indices
 *  - bounds: scene bounding box for camera framing
 */
object MeshGenerator {

    private const val TAG = "MeshGenerator"

    /** Maximum mesh resolution (224x224 = 50,176 vertices, within GL_UNSIGNED_SHORT). */
    private const val MAX_MESH_DIM = 224

    /** Depth discontinuity threshold as fraction of depth range. */
    private const val DISCONTINUITY_THRESHOLD = 0.15f

    /** Minimum triangle area to keep (in UV space). */
    private const val MIN_TRIANGLE_AREA = 1e-6f

    data class MeshData(
        val vertices: FloatBuffer,    // (x, y, z, u, v) per vertex
        val indices: ShortBuffer,     // triangle indices
        val vertexCount: Int,
        val indexCount: Int,
        val minX: Float, val maxX: Float,
        val minY: Float, val maxY: Float,
        val minZ: Float, val maxZ: Float,
        val meshWidth: Int,           // grid width in vertices
        val meshHeight: Int           // grid height in vertices
    )

    data class MeshBuffers(
        val vertices: FloatArray,
        val indices: ShortArray,
        val vertexCount: Int,
        val indexCount: Int,
        val meshWidth: Int,
        val meshHeight: Int,
        val bounds: Bounds
    )

    data class Bounds(
        val minX: Float, val maxX: Float,
        val minY: Float, val maxY: Float,
        val minZ: Float, val maxZ: Float
    )

    /**
     * Generates mesh from depth map and optional foreground mask.
     * If mask is provided, only foreground vertices are generated (background handled separately).
     */
    fun generateMesh(
        depth: DepthMap.Data,
        mask: ByteArray?,           // null = full mesh, non-null = foreground only
        foreground: Boolean = true, // true = keep masked areas, false = keep unmasked
        globalMinDepth: Float? = null,
        globalMaxDepth: Float? = null,
        rejectDiscontinuities: Boolean = true,
        onCellStatus: ((ByteArray, Int, Int) -> Unit)? = null
    ): MeshData? {
        val width = depth.width
        val height = depth.height
        val depthValues = depth.values

        // Determine grid resolution
        val meshW = min(width, MAX_MESH_DIM)
        val meshH = min(height, MAX_MESH_DIM)

        // Sample depth at grid vertices
        val gridDepth = FloatArray(meshW * meshH)
        val gridU = FloatArray(meshW * meshH)
        val gridV = FloatArray(meshW * meshH)

        for (gy in 0 until meshH) {
            val fy = (gy.toFloat() / (meshH - 1)) * (height - 1)
            val fy0 = fy.toInt().coerceIn(0, height - 2)
            val fy1 = fy0 + 1
            val fyFrac = fy - fy0
            for (gx in 0 until meshW) {
                val fx = (gx.toFloat() / (meshW - 1)) * (width - 1)
                val fx0 = fx.toInt().coerceIn(0, width - 2)
                val fx1 = fx0 + 1
                val fxFrac = fx - fx0

                // Bilinear depth sample
                val d00 = depthValues[fy0 * width + fx0]
                val d10 = depthValues[fy0 * width + fx1]
                val d01 = depthValues[fy1 * width + fx0]
                val d11 = depthValues[fy1 * width + fx1]
                val dTop = d00 + (d10 - d00) * fxFrac
                val dBot = d01 + (d11 - d01) * fxFrac
                val d = dTop + (dBot - dTop) * fyFrac

                val idx = gy * meshW + gx
                gridDepth[idx] = d
                gridU[idx] = gx.toFloat() / (meshW - 1)
                // Flip V so that V=0 corresponds to bottom of image (OpenGL convention).
                // gy=0 is top of image → V=1; gy=H-1 is bottom → V=0.
                gridV[idx] = 1f - gy.toFloat() / (meshH - 1)
            }
        }

        // Sample mask with cell-footprint coverage so thin foreground features are not missed
        val gridMask = if (mask != null) {
            val m = BooleanArray(meshW * meshH)
            val halfCellX = max(1, (width / (meshW * 2)).coerceAtLeast(1))
            val halfCellY = max(1, (height / (meshH * 2)).coerceAtLeast(1))
            for (gy in 0 until meshH) {
                val cy = ((gy.toFloat() / (meshH - 1)) * (height - 1)).roundToInt().coerceIn(0, height - 1)
                val y0 = max(0, cy - halfCellY)
                val y1 = min(height - 1, cy + halfCellY)
                for (gx in 0 until meshW) {
                    val cx = ((gx.toFloat() / (meshW - 1)) * (width - 1)).roundToInt().coerceIn(0, width - 1)
                    val x0 = max(0, cx - halfCellX)
                    val x1 = min(width - 1, cx + halfCellX)
                    var anySet = false
                    var allSet = true
                    for (sy in y0..y1) {
                        val row = sy * width
                        for (sx in x0..x1) {
                            val v = mask[row + sx].toInt() != 0
                            if (v) anySet = true else allSet = false
                        }
                    }
                    m[gy * meshW + gx] = if (foreground) anySet else allSet
                }
            }
            m
        } else {
            null
        }

        // Compute depth range for normalization (use shared global range when provided)
        var minDepth = globalMinDepth ?: Float.MAX_VALUE
        var maxDepth = globalMaxDepth ?: -Float.MAX_VALUE
        if (globalMinDepth == null || globalMaxDepth == null) {
            for (d in gridDepth) {
                if (d < minDepth) minDepth = d
                if (d > maxDepth) maxDepth = d
            }
        }
        val depthRange = maxDepth - minDepth
        if (depthRange < 1e-4f) return null // Flat depth, no geometry

        // Normalize depth to virtual scene depth [0.1, 1.0] (near=1.0, far=0.1)
        // This preserves relative ordering across foreground and background meshes
        val virtualMin = 0.1f
        val virtualMax = 1.0f
        val virtualRange = virtualMax - virtualMin
        val gridZ = FloatArray(meshW * meshH)
        for (i in gridDepth.indices) {
            val normalized = ((gridDepth[i] - minDepth) / depthRange).coerceIn(0f, 1f)
            gridZ[i] = virtualMin + normalized * virtualRange
        }

        // Convert UV [0,1] to camera space [-1,1] with aspect correction
        // X, Y in NDC-like space, Z is virtual depth
        val aspect = width.toFloat() / height.toFloat()
        val gridX = FloatArray(meshW * meshH)
        val gridY = FloatArray(meshW * meshH)
        for (gy in 0 until meshH) {
            for (gx in 0 until meshW) {
                val idx = gy * meshW + gx
                // Map [0,1] to [-1,1] with aspect correction
                gridX[idx] = (gridU[idx] * 2f - 1f) * aspect
                gridY[idx] = gridV[idx] * 2f - 1f
            }
        }

        // First pass: boundary-aware per-triangle selection
        val maxZJump = virtualRange * DISCONTINUITY_THRESHOLD
        fun inMask(idx: Int): Boolean =
            gridMask?.let { if (foreground) it[idx] else !it[idx] } ?: true

        fun triValid(a: Int, b: Int, c: Int): Boolean {
            if (gridMask != null && !inMask(a) && !inMask(b) && !inMask(c)) return false
            if (rejectDiscontinuities) {
                val za = gridZ[a]
                val zb = gridZ[b]
                val zc = gridZ[c]
                val zMax = max(za, max(zb, zc))
                val zMin = min(za, min(zb, zc))
                if (zMax - zMin > maxZJump) return false
            }
            return true
        }

        val neededVertex = BooleanArray(meshW * meshH)
        val rawIndices = mutableListOf<Int>()
        val cellStatus = if (onCellStatus != null) ByteArray((meshW - 1) * (meshH - 1)) else null

        for (gy in 0 until meshH - 1) {
            for (gx in 0 until meshW - 1) {
                val i00 = gy * meshW + gx
                val i10 = gy * meshW + gx + 1
                val i01 = (gy + 1) * meshW + gx
                val i11 = (gy + 1) * meshW + gx + 1
                val cellIdx = gy * (meshW - 1) + gx

                if (gridMask != null && !inMask(i00) && !inMask(i10) && !inMask(i01) && !inMask(i11)) {
                    continue
                }

                // Evaluate both diagonal splits to preserve foreground triangles up to discontinuities
                val t1 = triValid(i00, i10, i11)
                val t2 = triValid(i11, i01, i00)
                val t3 = triValid(i00, i10, i01)
                val t4 = triValid(i10, i11, i01)

                val countSplit1 = (if (t1) 1 else 0) + (if (t2) 1 else 0)
                val countSplit2 = (if (t3) 1 else 0) + (if (t4) 1 else 0)

                if (countSplit1 == 0 && countSplit2 == 0) {
                    if (cellStatus != null) cellStatus[cellIdx] = 2
                    continue
                }

                if (cellStatus != null) cellStatus[cellIdx] = 1

                if (countSplit1 >= countSplit2) {
                    if (t1) {
                        rawIndices.add(i00); rawIndices.add(i10); rawIndices.add(i11)
                        neededVertex[i00] = true; neededVertex[i10] = true; neededVertex[i11] = true
                    }
                    if (t2) {
                        rawIndices.add(i11); rawIndices.add(i01); rawIndices.add(i00)
                        neededVertex[i11] = true; neededVertex[i01] = true; neededVertex[i00] = true
                    }
                } else {
                    if (t3) {
                        rawIndices.add(i00); rawIndices.add(i10); rawIndices.add(i01)
                        neededVertex[i00] = true; neededVertex[i10] = true; neededVertex[i01] = true
                    }
                    if (t4) {
                        rawIndices.add(i10); rawIndices.add(i11); rawIndices.add(i01)
                        neededVertex[i10] = true; neededVertex[i11] = true; neededVertex[i01] = true
                    }
                }
            }
        }
        onCellStatus?.invoke(cellStatus!!, meshW - 1, meshH - 1)

        if (rawIndices.isEmpty()) return null

        // Second pass: emit only referenced vertices
        val verticesList = mutableListOf<Float>()
        val vertexMap = IntArray(meshW * meshH) { -1 }

        var bounds = Bounds(Float.MAX_VALUE, -Float.MAX_VALUE,
                           Float.MAX_VALUE, -Float.MAX_VALUE,
                           Float.MAX_VALUE, -Float.MAX_VALUE)

        for (idx in 0 until meshW * meshH) {
            if (!neededVertex[idx]) continue

            val x = gridX[idx]
            val y = gridY[idx]
            val z = gridZ[idx]
            val u = gridU[idx]
            val v = gridV[idx]

            vertexMap[idx] = verticesList.size / 5
            verticesList.add(x)
            verticesList.add(y)
            verticesList.add(z)
            verticesList.add(u)
            verticesList.add(v)

            if (x < bounds.minX) bounds = bounds.copy(minX = x)
            if (x > bounds.maxX) bounds = bounds.copy(maxX = x)
            if (y < bounds.minY) bounds = bounds.copy(minY = y)
            if (y > bounds.maxY) bounds = bounds.copy(maxY = y)
            if (z < bounds.minZ) bounds = bounds.copy(minZ = z)
            if (z > bounds.maxZ) bounds = bounds.copy(maxZ = z)
        }

        if (verticesList.isEmpty()) return null

        val indicesList = MutableList(rawIndices.size) { i -> vertexMap[rawIndices[i]].toShort() }

        // Convert to buffers
        val vertices = verticesList.toFloatArray()
        val indices = indicesList.toShortArray()

        val vertexBuffer = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(vertices); position(0) }

        val indexBuffer = ByteBuffer.allocateDirect(indices.size * 2)
            .order(ByteOrder.nativeOrder())
            .asShortBuffer().apply { put(indices); position(0) }

        return MeshData(
            vertices = vertexBuffer,
            indices = indexBuffer,
            vertexCount = vertices.size / 5,
            indexCount = indices.size,
            minX = bounds.minX, maxX = bounds.maxX,
            minY = bounds.minY, maxY = bounds.maxY,
            minZ = bounds.minZ, maxZ = bounds.maxZ,
            meshWidth = meshW,
            meshHeight = meshH
        )
    }

    /**
     * Generates both foreground and background meshes in a shared depth coordinate space.
     * Foreground uses the mask with discontinuity rejection; background is a full-frame
     * continuous surface using reconstructed background depth so it stays behind foreground.
     */
    fun generateLayeredMeshes(
        depth: DepthMap.Data,
        mask: ByteArray,
        reconstructedDepth: FloatArray? = null,
        onFgCellStatus: ((ByteArray, Int, Int) -> Unit)? = null,
        onBgCellStatus: ((ByteArray, Int, Int) -> Unit)? = null
    ): Pair<MeshData?, MeshData?> {
        var globalMin = Float.MAX_VALUE
        var globalMax = -Float.MAX_VALUE
        for (d in depth.values) {
            if (d < globalMin) globalMin = d
            if (d > globalMax) globalMax = d
        }
        if (reconstructedDepth != null) {
            for (d in reconstructedDepth) {
                if (d < globalMin) globalMin = d
                if (d > globalMax) globalMax = d
            }
        }

        val fgMesh = generateMesh(
            depth = depth,
            mask = mask,
            foreground = true,
            globalMinDepth = globalMin,
            globalMaxDepth = globalMax,
            rejectDiscontinuities = true,
            onCellStatus = onFgCellStatus
        )

        val bgDepth = if (reconstructedDepth != null) {
            DepthMap.Data(depth.width, depth.height, reconstructedDepth)
        } else {
            depth
        }
        val bgMesh = generateMesh(
            depth = bgDepth,
            mask = null,
            foreground = false,
            globalMinDepth = globalMin,
            globalMaxDepth = globalMax,
            rejectDiscontinuities = false,
            onCellStatus = onBgCellStatus
        )

        return fgMesh to bgMesh
    }

    /**
     * Saves mesh buffers to disk for caching.
     */
    fun saveMesh(context: Context, name: String, mesh: MeshData): Boolean {
        val file = File(context.filesDir, "$name.mesh")
        return try {
            val temp = File(context.filesDir, "$name.mesh.tmp")
            val fos = FileOutputStream(temp)
            try {
                // Write header: magic + version + vertexCount + indexCount + meshW + meshH + bounds
                fos.write("MESH".toByteArray())
                fos.write(intToBytes(1)) // version
                fos.write(intToBytes(mesh.vertexCount))
                fos.write(intToBytes(mesh.indexCount))
                fos.write(intToBytes(mesh.meshWidth))
                fos.write(intToBytes(mesh.meshHeight))
                fos.write(floatToBytes(mesh.minX))
                fos.write(floatToBytes(mesh.maxX))
                fos.write(floatToBytes(mesh.minY))
                fos.write(floatToBytes(mesh.maxY))
                fos.write(floatToBytes(mesh.minZ))
                fos.write(floatToBytes(mesh.maxZ))

                // Write vertices - copy from FloatBuffer to FloatArray then to bytes
                val vertArray = FloatArray(mesh.vertexCount * 5)
                mesh.vertices.position(0)
                mesh.vertices.get(vertArray)
                val vb = ByteArray(vertArray.size * 4)
                ByteBuffer.wrap(vb).order(ByteOrder.nativeOrder()).asFloatBuffer().put(vertArray)
                fos.write(vb)

                // Write indices
                val idxArray = ShortArray(mesh.indexCount)
                mesh.indices.position(0)
                mesh.indices.get(idxArray)
                val ib = ByteArray(idxArray.size * 2)
                ByteBuffer.wrap(ib).order(ByteOrder.nativeOrder()).asShortBuffer().put(idxArray)
                fos.write(ib)

                fos.flush()
            } finally {
                fos.close()
            }
            ImageStore.replaceFile(temp, file)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save mesh $name", e)
            false
        }
    }

    /**
     * Loads mesh buffers from disk.
     */
    fun loadMesh(context: Context, name: String): MeshData? {
        val file = File(context.filesDir, "$name.mesh")
        if (!file.isFile) return null
        return try {
            val fis = file.inputStream()
            try {
                val magic = ByteArray(4)
                if (fis.read(magic) != 4 || String(magic) != "MESH") return null

                val version = readInt(fis)
                if (version != 1) return null

                val vertexCount = readInt(fis)
                val indexCount = readInt(fis)
                val meshW = readInt(fis)
                val meshH = readInt(fis)
                val minX = readFloat(fis)
                val maxX = readFloat(fis)
                val minY = readFloat(fis)
                val maxY = readFloat(fis)
                val minZ = readFloat(fis)
                val maxZ = readFloat(fis)

                val vertSize = vertexCount * 5 * 4
                val vertBytes = ByteArray(vertSize)
                if (fis.read(vertBytes) != vertSize) return null
                val vertices = ByteBuffer.allocateDirect(vertSize)
                    .order(ByteOrder.nativeOrder())
                    .apply { put(vertBytes); position(0) }
                    .asFloatBuffer()

                val idxSize = indexCount * 2
                val idxBytes = ByteArray(idxSize)
                if (fis.read(idxBytes) != idxSize) return null
                val indices = ByteBuffer.allocateDirect(idxSize)
                    .order(ByteOrder.nativeOrder())
                    .apply { put(idxBytes); position(0) }
                    .asShortBuffer()

                MeshData(
                    vertices = vertices,
                    indices = indices,
                    vertexCount = vertexCount,
                    indexCount = indexCount,
                    minX = minX, maxX = maxX,
                    minY = minY, maxY = maxY,
                    minZ = minZ, maxZ = maxZ,
                    meshWidth = meshW,
                    meshHeight = meshH
                )
            } finally {
                fis.close()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load mesh $name", e)
            null
        }
    }

    private fun intToBytes(value: Int): ByteArray = ByteArray(4) {
        (value shr (24 - it * 8) and 0xFF).toByte()
    }

    private fun floatToBytes(value: Float): ByteArray = ByteArray(4) {
        val bits = java.lang.Float.floatToRawIntBits(value)
        (bits shr (24 - it * 8) and 0xFF).toByte()
    }

    private fun readInt(fis: java.io.InputStream): Int {
        val b = ByteArray(4)
        if (fis.read(b) != 4) throw Exception("EOF")
        return ((b[0].toInt() and 0xFF) shl 24) or
               ((b[1].toInt() and 0xFF) shl 16) or
               ((b[2].toInt() and 0xFF) shl 8) or
               (b[3].toInt() and 0xFF)
    }

    private fun readFloat(fis: java.io.InputStream): Float {
        return java.lang.Float.intBitsToFloat(readInt(fis))
    }
}