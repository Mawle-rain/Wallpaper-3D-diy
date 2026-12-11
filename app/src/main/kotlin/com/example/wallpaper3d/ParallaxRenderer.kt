package com.example.wallpaper3d

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.roundToInt

/**
 * Draws one fullscreen quad. The photo is "cover"-cropped in the shader (never stretched),
 * and a small offset proportional to depth creates the parallax. The offset is clamped to
 * the zoom margin both in the shader and on the CPU.
 *
 * The same renderer is used by the wallpaper engine and by the in-app live preview. Texture
 * reloads are prepared off the GL thread by [TextureLoader] and uploaded here on the GL
 * thread, so a large photo never stalls the render loop.
 */
class ParallaxRenderer(
    context: Context,
    private val state: WallpaperState
) : GLSurfaceView.Renderer {

    private val appContext = context.applicationContext

    private var program = 0
    private var aPosition = 0
    private var uPhoto = 0
    private var uDepth = 0
    private var uZoom = 0
    private var uStrength = 0
    private var uFocus = 0
    private var uTilt = 0
    private var uViewAspect = 0
    private var uImageAspect = 0

    private var photoTexture = 0
    private var depthTexture = 0

    private var imageAspect = 1f
    private var viewAspect = 1f

    private val pendingTextures = AtomicReference<PreparedTextures?>(null)

    private val quad: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD.size * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD)
            position(0)
        }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
        // Depth rows are one byte per pixel and may not be 4-byte aligned.
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)

        // A context may be lost and recreated; release the previous GPU objects first.
        releaseGlResources()

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        uPhoto = GLES20.glGetUniformLocation(program, "uPhoto")
        uDepth = GLES20.glGetUniformLocation(program, "uDepth")
        uZoom = GLES20.glGetUniformLocation(program, "uZoom")
        uStrength = GLES20.glGetUniformLocation(program, "uStrength")
        uFocus = GLES20.glGetUniformLocation(program, "uFocus")
        uTilt = GLES20.glGetUniformLocation(program, "uTilt")
        uViewAspect = GLES20.glGetUniformLocation(program, "uViewAspect")
        uImageAspect = GLES20.glGetUniformLocation(program, "uImageAspect")

        val pending = pendingTextures.getAndSet(null)
        if (pending != null) {
            uploadPrepared(pending)
        } else {
            val prefs = Settings.prefs(appContext)
            val prepared = TextureLoader.loadBlocking(
                appContext,
                Settings.invertDepth(prefs),
                Settings.depthSmoothing(prefs)
            )
            if (prepared != null) {
                uploadPrepared(prepared)
            } else {
                Log.e(TAG, "Unable to decode the initial photo/depth pair")
            }
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        viewAspect = if (height > 0) width.toFloat() / height.toFloat() else 1f
    }

    override fun onDrawFrame(gl: GL10?) {
        if (program == 0 || photoTexture == 0 || depthTexture == 0) return

        val zoom = state.zoom.coerceIn(Settings.MIN_ZOOM, Settings.MAX_ZOOM)
        val focus = state.focus.coerceIn(0f, 1f)
        // CPU-side safety clamp: guarantees k * max(f, 1 - f) <= margin.
        val strength = Settings.effectiveStrength(state.strength, zoom, focus)

        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, depthTexture)
        GLES20.glUniform1i(uDepth, 1)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, photoTexture)
        GLES20.glUniform1i(uPhoto, 0)

        GLES20.glUniform1f(uZoom, zoom)
        GLES20.glUniform1f(uStrength, strength)
        GLES20.glUniform1f(uFocus, focus)
        GLES20.glUniform2f(uTilt, state.tiltX, state.tiltY)
        GLES20.glUniform1f(uViewAspect, viewAspect)
        GLES20.glUniform1f(uImageAspect, imageAspect)

        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosition)
    }

    /**
     * Must be called on the GL thread (for example via `GLSurfaceView.queueEvent`).
     * If the GL context is not ready yet, the prepared data is kept for `onSurfaceCreated`.
     */
    fun applyPrepared(prepared: PreparedTextures) {
        if (program == 0) {
            pendingTextures.getAndSet(prepared)?.recycle()
            return
        }
        uploadPrepared(prepared)
    }

    private fun uploadPrepared(prepared: PreparedTextures) {
        try {
            val newPhoto = createPhotoTexture(prepared.photo)
            val newDepth = createDepthTexture(prepared.depth)
            val newAspect = prepared.photoAspect

            val oldPhoto = photoTexture
            val oldDepth = depthTexture
            photoTexture = newPhoto
            depthTexture = newDepth
            imageAspect = newAspect

            if (oldPhoto != 0 || oldDepth != 0) {
                val ids = intArrayOf(oldPhoto, oldDepth)
                GLES20.glDeleteTextures(2, ids, 0)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Texture upload failed", e)
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "Texture upload ran out of memory", e)
        } finally {
            prepared.recycle()
        }
    }

    private fun releaseGlResources() {
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
        if (photoTexture != 0 || depthTexture != 0) {
            val ids = intArrayOf(photoTexture, depthTexture)
            GLES20.glDeleteTextures(2, ids, 0)
            photoTexture = 0
            depthTexture = 0
        }
    }

    private fun createPhotoTexture(bitmap: Bitmap): Int {
        val flipped = flipVertically(bitmap)
        try {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
            applyTextureParameters()
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, flipped, 0)
            return ids[0]
        } finally {
            if (flipped !== bitmap) flipped.recycle()
        }
    }

    private fun createDepthTexture(depth: DepthMap.Data): Int {
        val pixels = ByteArray(depth.values.size)
        for (i in depth.values.indices) {
            pixels[i] = (depth.values[i] * 255f).roundToInt().coerceIn(0, 255).toByte()
        }

        val buffer = ByteBuffer
            .allocateDirect(pixels.size)
            .order(ByteOrder.nativeOrder())
            .put(pixels)
        buffer.position(0)

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        applyTextureParameters()
        // LUMINANCE samples as (r, r, r, 1), so the shader can read .r directly.
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_LUMINANCE,
            depth.width,
            depth.height,
            0,
            GLES20.GL_LUMINANCE,
            GLES20.GL_UNSIGNED_BYTE,
            buffer
        )
        return ids[0]
    }

    private fun applyTextureParameters() {
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
    }

    private fun flipVertically(bitmap: Bitmap): Bitmap {
        // GL texture space has v = 0 at the bottom; Bitmap rows start at the top.
        val matrix = Matrix().apply { postScale(1f, -1f) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false)
    }

    private fun buildProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)

        val newProgram = GLES20.glCreateProgram()
        GLES20.glAttachShader(newProgram, vertexShader)
        GLES20.glAttachShader(newProgram, fragmentShader)
        GLES20.glLinkProgram(newProgram)

        val status = IntArray(1)
        GLES20.glGetProgramiv(newProgram, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(newProgram)
            GLES20.glDeleteProgram(newProgram)
            GLES20.glDeleteShader(vertexShader)
            GLES20.glDeleteShader(fragmentShader)
            error("Program link failed: $log")
        }

        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        return newProgram
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)

        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            error("Shader compile failed: $log")
        }
        return shader
    }

    private companion object {
        const val TAG = "ParallaxRenderer"

        // Fullscreen triangle strip: (x, y) pairs.
        val QUAD = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )

        const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            varying vec2 vUv;

            void main() {
                vUv = aPosition * 0.5 + 0.5;
                gl_Position = vec4(aPosition, 0.0, 1.0);
            }
        """

        const val FRAGMENT_SHADER = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif

            uniform sampler2D uPhoto;
            uniform sampler2D uDepth;
            uniform float uZoom;
            uniform float uStrength;
            uniform float uFocus;
            uniform vec2 uTilt;
            uniform float uViewAspect;
            uniform float uImageAspect;

            varying vec2 vUv;

            // Center-crop ("cover") mapping: fills the screen without stretching.
            vec2 cover(vec2 uv) {
                vec2 scale = vec2(1.0);
                if (uViewAspect > uImageAspect) {
                    scale.y = uImageAspect / uViewAspect;
                } else {
                    scale.x = uViewAspect / uImageAspect;
                }
                return (uv - 0.5) * scale + 0.5;
            }

            void main() {
                float s = max(uZoom, 1.0);
                vec2 uvView = 0.5 + (vUv - 0.5) / s;

                float d = texture2D(uDepth, cover(uvView)).r;

                float margin = (1.0 - 1.0 / s) * 0.5;
                vec2 offset = clamp(
                    uTilt * (d - uFocus) * uStrength,
                    vec2(-margin),
                    vec2(margin)
                );

                vec3 color = texture2D(uPhoto, cover(uvView + offset)).rgb;
                gl_FragColor = vec4(color, 1.0);
            }
        """
    }
}
