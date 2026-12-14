package com.example.wallpaper3d

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 3D mesh-based renderer for depth-driven parallax wallpaper.
 *
 * Uses actual 3D geometry with perspective projection and depth testing.
 * Replaces the old 2.5D pixel-displacement approach.
 *
 * Scene structure:
 *  - Foreground mesh: rendered with photo texture, depth-tested
 *  - Background mesh: rendered with reconstructed background texture
 *  - Camera moves through the scene based on device orientation
 */
class MeshRenderer(
    context: Context,
    private val state: WallpaperState,
    private val fitMode: Boolean = false
) : GLSurfaceView.Renderer {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Identity for cross-referencing service logs with this renderer instance. */
    val instanceId: String = Integer.toHexString(System.identityHashCode(this))

    // Shader program
    private var program = 0
    private var aPosition = -1
    private var aTexCoord = -1
    private var uMVPMatrix = -1
    private var uModelMatrix = -1
    private var uTexture = -1
    private var uMaskTexture = -1
    private var uIsForeground = -1
    private var uAlpha = -1

    // Mesh data
    private var fgVertices: FloatBuffer? = null
    private var fgIndices: ShortBuffer? = null
    private var fgVertexCount = 0
    private var fgIndexCount = 0

    private var bgVertices: FloatBuffer? = null
    private var bgIndices: ShortBuffer? = null
    private var bgVertexCount = 0
    private var bgIndexCount = 0

    // Textures
    private var photoTexture = 0
    private var bgTexture = 0
    private var maskTexture = 0
    private var depthTexture = 0 // kept for potential future use

    // Scene bounds for camera framing
    private var sceneMinZ = 0.1f
    private var sceneMaxZ = 1.0f
    private var sceneCenterX = 0f
    private var sceneCenterY = 0f
    private var sceneExtentX = 1f
    private var sceneExtentY = 1f
    private var imageAspect = 1f

    // Camera
    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val modelMatrix = FloatArray(16)
    private var viewWidth = 0
    private var viewHeight = 0
    private var viewAspect = 1f

    // Camera position (virtual camera in scene)
    private var camX = 0f
    private var camY = 0f
    private var camZ = 2.5f // camera distance from scene center

    // Diagnostics (opt-in via `adb shell setprop log.tag.WallpaperRender DEBUG`)
    private var lastFrameNanos = 0L
    private var lastCameraLogNanos = 0L

    /** Frames produced by this renderer; read by the wallpaper service diagnostics. */
    @Volatile var frameCount: Long = 0L
        private set

    /** Last published camera snapshot; updated at most once per second on the GL thread. */
    @Volatile var diagSnapshot: String = "(no camera frame yet)"
        private set

    // Pending data
    private val pendingMesh = AtomicReference<PreparedMesh?>(null)

    @Volatile private var firstFramePending = false
    @Volatile private var onFirstFrame: (() -> Unit)? = null
    @Volatile private var onNeedsReload: (() -> Unit)? = null
    @Volatile private var onRenderError: ((String) -> Unit)? = null

    fun setOnFirstFrame(callback: () -> Unit) {
        onFirstFrame = callback
    }

    fun setOnNeedsReload(callback: () -> Unit) {
        onNeedsReload = callback
    }

    fun setOnRenderError(callback: (String) -> Unit) {
        onRenderError = callback
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)

        releaseGlResources()

        try {
            program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        } catch (t: Throwable) {
            Log.e(TAG, "Shader setup failed", t)
            postError("The preview renderer could not start")
            return
        }

        aPosition = GLES30.glGetAttribLocation(program, "aPosition")
        aTexCoord = GLES30.glGetAttribLocation(program, "aTexCoord")
        uMVPMatrix = GLES30.glGetUniformLocation(program, "uMVPMatrix")
        uModelMatrix = GLES30.glGetUniformLocation(program, "uModelMatrix")
        uTexture = GLES30.glGetUniformLocation(program, "uTexture")
        uMaskTexture = GLES30.glGetUniformLocation(program, "uMaskTexture")
        uIsForeground = GLES30.glGetUniformLocation(program, "uIsForeground")
        uAlpha = GLES30.glGetUniformLocation(program, "uAlpha")

        val pending = pendingMesh.getAndSet(null)
        if (pending != null) {
            uploadPrepared(pending)
        } else if (!hasMeshData()) {
            val reload = onNeedsReload
            if (reload != null) mainHandler.post { reload() }
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        viewWidth = width
        viewHeight = height
        viewAspect = if (height > 0) width.toFloat() / height.toFloat() else 1f
        updateProjectionMatrix()
    }

    override fun onDrawFrame(gl: GL10?) {
        if (program == 0) return
        frameCount++

        // Handle pending mesh upload (context guaranteed current here)
        val pending = pendingMesh.getAndSet(null)
        if (pending != null) {
            uploadPrepared(pending)
        }

        if (!hasMeshData()) return

        // Update camera from tilt
        updateCamera()

        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        GLES30.glUseProgram(program)

        // Bind photo texture
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, photoTexture)
        GLES30.glUniform1i(uTexture, 0)

        val zScale = computeZScale()

        // Render background first (behind foreground)
        if (bgIndexCount > 0 && bgTexture != 0 && bgVertices != null && bgIndices != null) {
            GLES30.glUniform1i(uIsForeground, 0)
            GLES30.glUniform1f(uAlpha, 1f)

            // Background uses reconstructed background texture
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, bgTexture)
            GLES30.glUniform1i(uTexture, 0)

            applyDepthScaleModelMatrix(zScale)
            Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, viewMatrix, 0)
            Matrix.multiplyMM(mvpMatrix, 0, mvpMatrix, 0, modelMatrix, 0)

            GLES30.glUniformMatrix4fv(uMVPMatrix, 1, false, mvpMatrix, 0)
            GLES30.glUniformMatrix4fv(uModelMatrix, 1, false, modelMatrix, 0)

            drawMesh(bgVertices!!, bgIndices!!, bgIndexCount)
        }

        // Render foreground on top
        if (fgIndexCount > 0 && photoTexture != 0 && fgVertices != null && fgIndices != null) {
            GLES30.glUniform1i(uIsForeground, 1)
            GLES30.glUniform1f(uAlpha, 1f)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, photoTexture)
            GLES30.glUniform1i(uTexture, 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(
                GLES30.GL_TEXTURE_2D,
                if (maskTexture != 0) maskTexture else photoTexture
            )
            GLES30.glUniform1i(uMaskTexture, 1)

            applyDepthScaleModelMatrix(zScale)
            Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, viewMatrix, 0)
            Matrix.multiplyMM(mvpMatrix, 0, mvpMatrix, 0, modelMatrix, 0)

            GLES30.glUniformMatrix4fv(uMVPMatrix, 1, false, mvpMatrix, 0)
            GLES30.glUniformMatrix4fv(uModelMatrix, 1, false, modelMatrix, 0)

            // Enable blending for foreground edges (mask-based alpha in shader)
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

            drawMesh(fgVertices!!, fgIndices!!, fgIndexCount)

            GLES30.glDisable(GLES30.GL_BLEND)
        }

        if (firstFramePending) {
            firstFramePending = false
            val callback = onFirstFrame
            if (callback != null) mainHandler.post { callback() }
        }
    }

    private fun drawMesh(vertices: FloatBuffer, indices: ShortBuffer, indexCount: Int) {
        vertices.position(0)
        indices.position(0)

        GLES30.glEnableVertexAttribArray(aPosition)
        GLES30.glVertexAttribPointer(aPosition, 3, GLES30.GL_FLOAT, false, 5 * 4, vertices)

        // TexCoords are at offset 3 floats (12 bytes) in the 5-float stride.
        // Use the same direct native-order buffer with a position offset.
        val texCoordBuffer = vertices.duplicate()
        texCoordBuffer.position(3)
        GLES30.glEnableVertexAttribArray(aTexCoord)
        GLES30.glVertexAttribPointer(aTexCoord, 2, GLES30.GL_FLOAT, false, 5 * 4, texCoordBuffer)

        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, GLES30.GL_UNSIGNED_SHORT, indices)

        GLES30.glDisableVertexAttribArray(aPosition)
        GLES30.glDisableVertexAttribArray(aTexCoord)
    }

    private fun computeZScale(): Float {
        val s = state.strength.coerceIn(0, 100) / 100f
        return s * MAX_DEPTH_SCALE
    }

    private fun applyDepthScaleModelMatrix(zScale: Float) {
        val sceneCenterZ = (sceneMinZ + sceneMaxZ) * 0.5f
        Matrix.setIdentityM(modelMatrix, 0)
        Matrix.translateM(modelMatrix, 0, 0f, 0f, sceneCenterZ)
        Matrix.scaleM(modelMatrix, 0, 1f, 1f, zScale)
        Matrix.translateM(modelMatrix, 0, 0f, 0f, -sceneCenterZ)
    }

    private fun updateCamera() {
        val now = System.nanoTime()
        val frameMs = if (lastFrameNanos == 0L) 0f else (now - lastFrameNanos) / 1_000_000f
        lastFrameNanos = now

        val zScale = computeZScale()
        // Recompute camera distance for current framing mode
        camZ = computeCameraDistance(viewAspect, imageAspect, zScale)

        val rotationFactor = state.rotationStrength.coerceIn(0, 100) / 100f
        val sceneCenterZ = (sceneMinZ + sceneMaxZ) * 0.5f
        val backOffset = (sceneCenterZ - sceneMinZ) * zScale
        val dBack = camZ + backOffset
        val halfFovY = Math.tan(Math.toRadians(22.5)).toFloat()
        val halfFovX = halfFovY * viewAspect

        val maxOffsetX: Float
        val maxOffsetY: Float
        if (fitMode) {
            val base = (max(sceneExtentX, sceneExtentY) * 0.25f).coerceAtMost(0.45f)
            maxOffsetX = base * rotationFactor
            maxOffsetY = base * rotationFactor
        } else {
            // Bound camera translation strictly within the overscan margin of the farthest plane
            // so areas outside the reconstructed scene are never exposed.
            val marginX = max(0f, sceneExtentX * 0.5f - dBack * halfFovX)
            val marginY = max(0f, sceneExtentY * 0.5f - dBack * halfFovY)
            maxOffsetX = marginX.coerceAtMost(0.40f) * 0.85f * rotationFactor
            maxOffsetY = marginY.coerceAtMost(0.40f) * 0.85f * rotationFactor
        }

        val targetX = -state.tiltX.coerceIn(-1f, 1f) * maxOffsetX
        val targetY = -state.tiltY.coerceIn(-1f, 1f) * maxOffsetY

        // Consume the latest filtered orientation directly. TiltSensor is the single
        // smoothing stage in the pipeline; the previous per-frame lerp (factor 0.1)
        // only added ~158 ms of catch-up lag at 60 fps without improving stability.
        camX = targetX
        camY = targetY

        // Publish a camera snapshot for the wallpaper service once per second, and emit
        // the same data to logcat only when the opt-in tag is enabled.
        if (now - lastCameraLogNanos >= 1_000_000_000L) {
            lastCameraLogNanos = now
            diagSnapshot = String.format(
                Locale.US,
                "frame=%.1fms cam=(%.4f,%.4f) target=(%.4f,%.4f) " +
                    "maxOffset=(%.4f,%.4f) rot=%.2f fit=%b zScale=%.3f camZ=%.3f",
                frameMs, camX, camY, targetX, targetY, maxOffsetX, maxOffsetY,
                rotationFactor, fitMode, zScale, camZ
            )
            if (Log.isLoggable(DEBUG_TAG, Log.DEBUG)) {
                Log.d(
                    DEBUG_TAG,
                    String.format(
                        Locale.US,
                        "tilt=(%.3f,%.3f) %s",
                        state.tiltX, state.tiltY, diagSnapshot
                    )
                )
            }
        }

        // Camera looks at scene center
        val eyeX = sceneCenterX + camX
        val eyeY = sceneCenterY + camY
        val eyeZ = sceneCenterZ + camZ
        val centerX = sceneCenterX
        val centerY = sceneCenterY
        val centerZ = sceneCenterZ
        val upX = 0f
        val upY = 1f
        val upZ = 0f

        Matrix.setLookAtM(viewMatrix, 0,
            eyeX, eyeY, eyeZ,
            centerX, centerY, centerZ,
            upX, upY, upZ)
    }

    private fun updateProjectionMatrix() {
        val fovy = 45f // degrees
        val near = 0.1f
        val far = 10f
        Matrix.perspectiveM(projMatrix, 0, fovy, viewAspect, near, far)
    }

    /**
     * Computes camera distance according to framing policy:
     *  - fitMode = true (inline preview): contain full photo without cropping.
     *  - fitMode = false (fullscreen preview & live wallpaper): cover/fill viewport with
     *    overscan margin so zero black bars appear during tilt.
     */
    private fun computeCameraDistance(viewAspect: Float, imageAspect: Float, zScale: Float = computeZScale()): Float {
        val halfFovY = Math.tan(Math.toRadians(22.5)).toFloat()
        val halfFovX = halfFovY * viewAspect
        val sceneCenterZ = (sceneMinZ + sceneMaxZ) * 0.5f

        if (fitMode) {
            val depthOffset = (sceneMaxZ - sceneCenterZ) * zScale
            val baseDistance = if (viewAspect > imageAspect) {
                (sceneExtentY * 0.5f) / halfFovY
            } else {
                (sceneExtentX * 0.5f) / halfFovX
            }
            return (baseDistance + depthOffset).coerceAtLeast(0.5f)
        }

        val zoom = state.zoom.coerceIn(Settings.MIN_ZOOM, Settings.MAX_ZOOM)
        val backOffset = (sceneCenterZ - sceneMinZ) * zScale
        val distForX = (sceneExtentX * 0.5f) / halfFovX
        val distForY = (sceneExtentY * 0.5f) / halfFovY
        val coverDistance = kotlin.math.min(distForX, distForY)
        val overscanZoom = zoom * 1.08f
        return (coverDistance / overscanZoom - backOffset).coerceAtLeast(0.5f)
    }

    private fun hasMeshData(): Boolean {
        return (fgVertexCount > 0 && fgIndexCount > 0 && fgVertices != null && fgIndices != null) ||
               (bgVertexCount > 0 && bgIndexCount > 0 && bgVertices != null && bgIndices != null)
    }

    /**
     * Hands prepared mesh and textures to the GL thread.
     * Upload happens on next frame or in onSurfaceCreated.
     */
    fun applyPrepared(prepared: PreparedMesh) {
        pendingMesh.getAndSet(prepared)?.recycle()
    }

    /** Drops prepared data that was never uploaded. */
    fun releasePending() {
        pendingMesh.getAndSet(null)?.recycle()
    }

    private fun uploadPrepared(prepared: PreparedMesh) {
        var newPhoto = 0
        var newBg = 0
        var newMask = 0
        var newDepth = 0

        try {
            newPhoto = createColorTexture(prepared.photo)
            newBg = createColorTexture(prepared.background)
            newMask = createMaskTexture(prepared.mask, prepared.maskWidth, prepared.maskHeight)
            newDepth = createColorTexture(prepared.depthVisualization)

            // Upload foreground mesh
            if (prepared.fgVertices != null && prepared.fgIndices != null) {
                fgVertices = prepared.fgVertices
                fgIndices = prepared.fgIndices
                fgVertexCount = prepared.fgVertexCount
                fgIndexCount = prepared.fgIndexCount
            }

            // Upload background mesh
            if (prepared.bgVertices != null && prepared.bgIndices != null) {
                bgVertices = prepared.bgVertices
                bgIndices = prepared.bgIndices
                bgVertexCount = prepared.bgVertexCount
                bgIndexCount = prepared.bgIndexCount
            }

            // Scene bounds for camera
            sceneMinZ = prepared.minZ
            sceneMaxZ = prepared.maxZ
            sceneCenterX = (prepared.minX + prepared.maxX) * 0.5f
            sceneCenterY = (prepared.minY + prepared.maxY) * 0.5f
            sceneExtentX = prepared.maxX - prepared.minX
            sceneExtentY = prepared.maxY - prepared.minY
            imageAspect = if (sceneExtentY > 0) sceneExtentX / sceneExtentY else 1f

            // Camera distance according to framing policy
            camZ = computeCameraDistance(viewAspect, imageAspect)

            val oldPhoto = photoTexture
            val oldBg = bgTexture
            val oldMask = maskTexture
            val oldDepth = depthTexture

            photoTexture = newPhoto
            bgTexture = newBg
            maskTexture = newMask
            depthTexture = newDepth

            if (oldPhoto != 0) GLES30.glDeleteTextures(1, intArrayOf(oldPhoto), 0)
            if (oldBg != 0) GLES30.glDeleteTextures(1, intArrayOf(oldBg), 0)
            if (oldMask != 0) GLES30.glDeleteTextures(1, intArrayOf(oldMask), 0)
            if (oldDepth != 0) GLES30.glDeleteTextures(1, intArrayOf(oldDepth), 0)

            firstFramePending = true
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "Texture/mesh upload ran out of memory", e)
            deletePartial(newPhoto, newBg, newMask, newDepth)
            postError("Not enough GPU memory for the 3D scene")
        } catch (t: Throwable) {
            Log.e(TAG, "Mesh/texture upload failed", t)
            deletePartial(newPhoto, newBg, newMask, newDepth)
            postError("The 3D scene could not be uploaded")
        } finally {
            prepared.recycle()
        }
    }

    private fun deletePartial(vararg ids: Int) {
        for (id in ids) if (id != 0) GLES30.glDeleteTextures(1, intArrayOf(id), 0)
    }

    private fun releaseGlResources() {
        if (program != 0) {
            GLES30.glDeleteProgram(program)
            program = 0
        }
        if (photoTexture != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(photoTexture), 0)
            photoTexture = 0
        }
        if (bgTexture != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(bgTexture), 0)
            bgTexture = 0
        }
        if (maskTexture != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(maskTexture), 0)
            maskTexture = 0
        }
        if (depthTexture != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(depthTexture), 0)
            depthTexture = 0
        }
        fgVertices = null
        fgIndices = null
        fgVertexCount = 0
        fgIndexCount = 0
        bgVertices = null
        bgIndices = null
        bgVertexCount = 0
        bgIndexCount = 0
    }

    private fun postError(message: String) {
        val callback = onRenderError ?: return
        mainHandler.post { callback(message) }
    }

    private fun createColorTexture(bitmap: android.graphics.Bitmap): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        if (ids[0] == 0) error("glGenTextures failed")
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
        applyTextureParameters()
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
        return ids[0]
    }

    private fun createMaskTexture(mask: ByteArray, width: Int, height: Int): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        if (ids[0] == 0) error("glGenTextures failed")
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
        applyTextureParameters()
        val buffer = ByteBuffer.allocateDirect(mask.size)
            .order(ByteOrder.nativeOrder())
            .apply {
                put(mask)
                position(0)
            }
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_R8,
            width,
            height,
            0,
            GLES30.GL_RED,
            GLES30.GL_UNSIGNED_BYTE,
            buffer
        )
        return ids[0]
    }

    private fun applyTextureParameters() {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun buildProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource)
        val fragmentShader = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource)

        val newProgram = GLES30.glCreateProgram()
        GLES30.glAttachShader(newProgram, vertexShader)
        GLES30.glAttachShader(newProgram, fragmentShader)
        GLES30.glLinkProgram(newProgram)

        val status = IntArray(1)
        GLES30.glGetProgramiv(newProgram, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(newProgram)
            GLES30.glDeleteProgram(newProgram)
            GLES30.glDeleteShader(vertexShader)
            GLES30.glDeleteShader(fragmentShader)
            error("Program link failed: $log")
        }

        GLES30.glDeleteShader(vertexShader)
        GLES30.glDeleteShader(fragmentShader)
        return newProgram
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)

        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            error("Shader compile failed: $log")
        }
        return shader
    }

    private companion object {
        const val TAG = "MeshRenderer"
        const val DEBUG_TAG = "WallpaperRender"
        /**
         * Maximum Z relief applied to the normalized depth range [0.1, 1.0].
         * At 1.0 the mesh spans the full virtual depth (0.9 units) and the camera sits
         * ~1.0 unit from the nearest surface, giving a ~46% relief-to-distance ratio.
         * The previous 0.55 flattened the scene to ~16% relief, which made the
         * camera translation produce only a few pixels of foreground/background
         * differential motion at the default strength.
         */
        const val MAX_DEPTH_SCALE = 1.5f

        const val VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec3 aPosition;
            layout(location = 1) in vec2 aTexCoord;

            uniform mat4 uMVPMatrix;
            uniform mat4 uModelMatrix;

            out vec2 vTexCoord;

            void main() {
                // Flip V: mesh UV has V=0 at image bottom, but texture uploaded via
                // GLUtils.texImage2D has V=0 at image top (Android Bitmap origin).
                vTexCoord = vec2(aTexCoord.x, 1.0 - aTexCoord.y);
                gl_Position = uMVPMatrix * vec4(aPosition, 1.0);
            }
        """

        const val FRAGMENT_SHADER = """#version 300 es
            precision highp float;

            uniform sampler2D uTexture;
            uniform sampler2D uMaskTexture;
            uniform int uIsForeground;
            uniform float uAlpha;

            in vec2 vTexCoord;

            out vec4 fragColor;

            void main() {
                vec3 color = texture(uTexture, vTexCoord).rgb;
                float alpha = uAlpha;

                if (uIsForeground == 1) {
                    alpha = texture(uMaskTexture, vTexCoord).r;
                    if (alpha < 0.02) discard;
                }

                fragColor = vec4(color, alpha);
            }
        """
    }
}