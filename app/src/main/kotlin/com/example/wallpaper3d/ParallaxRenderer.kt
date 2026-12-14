package com.example.wallpaper3d

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * One renderer for both the in-app preview and the live wallpaper.
 *
 * The reconstructed background, foreground alpha mask and foreground depth are all
 * uploaded together. Composite order is:
 *
 *   background (static clean plate)  <-  foreground (shifted by tilt)  
 *
 * so moving the foreground reveals reconstructed background instead of stretching
 * the original pixels. No image decode, blur or inpainting happens here.
 */
class ParallaxRenderer(
    context: Context,
    private val state: WallpaperState
) : GLSurfaceView.Renderer {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var program = 0
    private var aPosition = 0
    private var uPhoto = 0
    private var uDepth = 0
    private var uBg = 0
    private var uMask = 0
    private var uFgDepth = 0
    private var uZoom = 0
    private var uStrength = 0
    private var uFocus = 0
    private var uTilt = 0
    private var uMaxShift = 0
    private var uViewAspect = 0
    private var uImageAspect = 0
    private var uFillMode = 0
    private var uHasBg = 0

    private var photoTexture = 0
    private var depthTexture = 0
    private var backgroundTexture = 0
    private var maskTexture = 0
    private var fgDepthTexture = 0

    private var imageAspect = 1f
    private var viewAspect = 1f
    private var texturesReady = false

    private val pendingTextures = AtomicReference<PreparedTextures?>(null)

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
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)

        releaseGlResources()

        try {
            program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        } catch (t: Throwable) {
            Log.e(TAG, "Shader setup failed", t)
            postError("The preview renderer could not start")
            return
        }

        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        uPhoto = GLES20.glGetUniformLocation(program, "uPhoto")
        uDepth = GLES20.glGetUniformLocation(program, "uDepth")
        uBg = GLES20.glGetUniformLocation(program, "uBg")
        uMask = GLES20.glGetUniformLocation(program, "uMask")
        uFgDepth = GLES20.glGetUniformLocation(program, "uFgDepth")
        uZoom = GLES20.glGetUniformLocation(program, "uZoom")
        uStrength = GLES20.glGetUniformLocation(program, "uStrength")
        uFocus = GLES20.glGetUniformLocation(program, "uFocus")
        uTilt = GLES20.glGetUniformLocation(program, "uTilt")
        uMaxShift = GLES20.glGetUniformLocation(program, "uMaxShift")
        uViewAspect = GLES20.glGetUniformLocation(program, "uViewAspect")
        uImageAspect = GLES20.glGetUniformLocation(program, "uImageAspect")
        uFillMode = GLES20.glGetUniformLocation(program, "uFillMode")
        uHasBg = GLES20.glGetUniformLocation(program, "uHasBg")

        val pending = pendingTextures.getAndSet(null)
        if (pending != null) {
            uploadPrepared(pending)
        } else if (!texturesReady) {
            val reload = onNeedsReload
            if (reload != null) mainHandler.post { reload() }
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        viewAspect = if (height > 0) width.toFloat() / height.toFloat() else 1f
    }

    override fun onDrawFrame(gl: GL10?) {
        if (program == 0) return
        // Uploads posted by the wallpaper arrive while its surface can be gone (for
        // example while another surface covers it). A queued event then runs without a
        // current EGL context, so the upload is deferred to this point instead: a frame
        // is only drawn when the context is guaranteed to be current.
        val pending = pendingTextures.getAndSet(null)
        if (pending != null) {
            uploadPrepared(pending)
        }
        if (!texturesReady) return
        if (photoTexture == 0 || depthTexture == 0) return

        val zoom = state.zoom.coerceIn(Settings.MIN_ZOOM, Settings.MAX_ZOOM)
        val focus = state.focus.coerceIn(0f, 1f)
        val strength = Settings.effectiveStrength(state.strength, zoom, focus)
        val fillMode = state.fillMode
        val hasBg = fillMode != Settings.FILL_STRETCH &&
            backgroundTexture != 0 &&
            maskTexture != 0 &&
            fgDepthTexture != 0

        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, photoTexture)
        GLES20.glUniform1i(uPhoto, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, depthTexture)
        GLES20.glUniform1i(uDepth, 1)

        // Always bind valid textures to every sampler. Sampling an unbound
        // sampler crashes Adreno inside glDrawArrays.
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(
            GLES20.GL_TEXTURE_2D,
            if (backgroundTexture != 0) backgroundTexture else photoTexture
        )
        GLES20.glUniform1i(uBg, 2)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
        GLES20.glBindTexture(
            GLES20.GL_TEXTURE_2D,
            if (maskTexture != 0) maskTexture else photoTexture
        )
        GLES20.glUniform1i(uMask, 3)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE4)
        GLES20.glBindTexture(
            GLES20.GL_TEXTURE_2D,
            if (fgDepthTexture != 0) fgDepthTexture else depthTexture
        )
        GLES20.glUniform1i(uFgDepth, 4)

        GLES20.glUniform1f(uZoom, zoom)
        GLES20.glUniform1f(uStrength, strength)
        GLES20.glUniform1f(uFocus, focus)
        GLES20.glUniform2f(uTilt, state.tiltX, state.tiltY)
        GLES20.glUniform1f(
            uMaxShift,
            max(
                0.0005f,
                Settings.effectiveStrength(100, zoom, focus) * max(focus, 1f - focus)
            )
        )
        GLES20.glUniform1f(uViewAspect, viewAspect)
        GLES20.glUniform1f(uImageAspect, imageAspect)
        GLES20.glUniform1i(uFillMode, fillMode)
        GLES20.glUniform1i(uHasBg, if (hasBg) 1 else 0)

        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosition)

        if (firstFramePending) {
            firstFramePending = false
            val callback = onFirstFrame
            if (callback != null) mainHandler.post { callback() }
        }
    }

    /**
     * Hands prepared layers to the GL thread. The upload itself happens on the next
     * frame (or in onSurfaceCreated), where a current EGL context is guaranteed.
     */
    fun applyPrepared(prepared: PreparedTextures) {
        pendingTextures.getAndSet(prepared)?.recycle()
    }

    /** Drops prepared layers that were never uploaded. Call from the owner's teardown. */
    fun releasePending() {
        pendingTextures.getAndSet(null)?.recycle()
    }

    private fun uploadPrepared(prepared: PreparedTextures) {
        var newPhoto = 0
        var newDepth = 0
        var newBackground = 0
        var newMask = 0
        var newFgDepth = 0
        try {
            newPhoto = createColorTexture(prepared.photo)
            newDepth = createDepthTexture(prepared.depth)
            newBackground = createColorTexture(prepared.background)
            newMask = createLuminanceTexture(
                prepared.mask,
                prepared.maskWidth,
                prepared.maskHeight
            )
            newFgDepth = createLuminanceTexture(
                prepared.fgDepth,
                prepared.maskWidth,
                prepared.maskHeight
            )

            val oldIds = intArrayOf(
                photoTexture,
                depthTexture,
                backgroundTexture,
                maskTexture,
                fgDepthTexture
            )
            photoTexture = newPhoto
            depthTexture = newDepth
            backgroundTexture = newBackground
            maskTexture = newMask
            fgDepthTexture = newFgDepth
            imageAspect = prepared.photoAspect
            texturesReady = true
            firstFramePending = true

            if (oldIds.any { it != 0 }) {
                GLES20.glDeleteTextures(oldIds.size, oldIds, 0)
            }
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "Texture upload ran out of memory", e)
            deletePartial(newPhoto, newDepth, newBackground, newMask, newFgDepth)
            texturesReady = false
            postError("Not enough GPU memory for the reconstructed layers")
        } catch (t: Throwable) {
            Log.e(TAG, "Texture upload failed", t)
            deletePartial(newPhoto, newDepth, newBackground, newMask, newFgDepth)
            texturesReady = false
            postError("The reconstructed layers could not be uploaded")
        } finally {
            prepared.recycle()
        }
    }

    private fun deletePartial(vararg ids: Int) {
        val valid = ids.filter { it != 0 }
        if (valid.isEmpty()) return
        val array = valid.toIntArray()
        GLES20.glDeleteTextures(array.size, array, 0)
    }

    private fun releaseGlResources() {
        texturesReady = false
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
        val ids = intArrayOf(
            photoTexture,
            depthTexture,
            backgroundTexture,
            maskTexture,
            fgDepthTexture
        )
        if (ids.any { it != 0 }) {
            GLES20.glDeleteTextures(ids.size, ids, 0)
        }
        photoTexture = 0
        depthTexture = 0
        backgroundTexture = 0
        maskTexture = 0
        fgDepthTexture = 0
    }

    private fun postError(message: String) {
        val callback = onRenderError ?: return
        mainHandler.post { callback(message) }
    }

    private fun createColorTexture(bitmap: android.graphics.Bitmap): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        if (ids[0] == 0) error("glGenTextures failed")
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        applyTextureParameters()
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        return ids[0]
    }

    private fun createLuminanceTexture(
        pixels: ByteArray,
        width: Int,
        height: Int
    ): Int {
        val buffer = ByteBuffer
            .allocateDirect(pixels.size)
            .order(ByteOrder.nativeOrder())
            .put(pixels)
        buffer.position(0)

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        if (ids[0] == 0) error("glGenTextures failed")
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        applyTextureParameters()
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_LUMINANCE,
            width,
            height,
            0,
            GLES20.GL_LUMINANCE,
            GLES20.GL_UNSIGNED_BYTE,
            buffer
        )
        return ids[0]
    }

    private fun createDepthTexture(depth: DepthMap.Data): Int {
        val pixels = ByteArray(depth.values.size)
        for (i in depth.values.indices) {
            pixels[i] = (depth.values[i] * 255f).roundToInt().coerceIn(0, 255).toByte()
        }
        return createLuminanceTexture(pixels, depth.width, depth.height)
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
            uniform sampler2D uBg;
            uniform sampler2D uMask;
            uniform sampler2D uFgDepth;
            uniform float uZoom;
            uniform float uStrength;
            uniform float uFocus;
            uniform float uMaxShift;
            uniform vec2 uTilt;
            uniform float uViewAspect;
            uniform float uImageAspect;
            uniform int uFillMode;
            uniform int uHasBg;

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

            // Bitmaps are uploaded upright (row 0 = top), while GL v = 0 is the
            // bottom row. Flip v for every layer so all textures use one convention.
            vec2 img(vec2 uv) {
                vec2 c = cover(uv);
                return vec2(c.x, 1.0 - c.y);
            }

            void main() {
                float s = max(uZoom, 1.0);
                vec2 uvView = 0.5 + (vUv - 0.5) / s;

                float dView = texture2D(uDepth, img(uvView)).r;

                // Use the nearest foreground depth within the maximum parallax
                // distance so the object silhouette can move as a whole, not just
                // its interior texture.
                float dOffset = dView;
                if (uFillMode != 0 && uHasBg == 1 &&
                    abs(uTilt.x) + abs(uTilt.y) > 0.0001) {
                    vec2 dir = normalize(uTilt);
                    float step = max(uMaxShift, 0.0005) / 3.0;
                    dOffset = max(dOffset,
                        texture2D(uFgDepth, img(uvView + dir * step)).r);
                    dOffset = max(dOffset,
                        texture2D(uFgDepth, img(uvView - dir * step)).r);
                    dOffset = max(dOffset,
                        texture2D(uFgDepth, img(uvView + dir * step * 2.0)).r);
                    dOffset = max(dOffset,
                        texture2D(uFgDepth, img(uvView - dir * step * 2.0)).r);
                    dOffset = max(dOffset,
                        texture2D(uFgDepth, img(uvView + dir * step * 3.0)).r);
                    dOffset = max(dOffset,
                        texture2D(uFgDepth, img(uvView - dir * step * 3.0)).r);
                }

                vec2 offset = uTilt * (dOffset - uFocus) * uStrength;
                vec2 sourceUv = uvView + offset;

                vec3 foreground = texture2D(uPhoto, img(sourceUv)).rgb;
                if (uFillMode == 0 || uHasBg == 0) {
                    gl_FragColor = vec4(foreground, 1.0);
                    return;
                }

                float mask = texture2D(uMask, img(sourceUv)).r;
                float alpha = smoothstep(0.25, 0.75, mask);
                vec3 background = texture2D(uBg, img(uvView)).rgb;
                gl_FragColor = vec4(mix(background, foreground, alpha), 1.0);
            }
        """
    }
}
