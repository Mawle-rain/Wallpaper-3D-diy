package com.example.wallpaper3d

import android.content.SharedPreferences
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.SurfaceHolder
import java.util.Locale

class GLWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = ParallaxEngine()

    /**
     * A [GLSurfaceView] that renders into the wallpaper engine's surface instead of a
     * regular view surface. The engine owns the surface, so this view is never attached
     * to a window; the engine forwards the surface lifecycle and this view only hands the
     * borrowed holder to EGL.
     *
     * The holder cannot be passed through the constructor: [GLSurfaceView] calls
     * `getHolder()` from its own constructor (to register a callback), before subclass
     * fields are initialized. The binding therefore happens right after construction.
     */
    private class WallpaperGLSurfaceView(context: android.content.Context) :
        GLSurfaceView(context) {

        @Volatile
        private var wallpaperHolder: SurfaceHolder? = null

        fun attachToSurface(holder: SurfaceHolder) {
            wallpaperHolder = holder
        }

        override fun getHolder(): SurfaceHolder = wallpaperHolder ?: super.getHolder()

        /** Tears down the GL thread; the view is never attached, so call the hook directly. */
        fun shutdown() {
            onDetachedFromWindow()
        }
    }

    private inner class ParallaxEngine : WallpaperService.Engine(),
        SharedPreferences.OnSharedPreferenceChangeListener {

        private val state = WallpaperState()
        private val prefs by lazy { Settings.prefs(this@GLWallpaperService) }
        private val tiltSensor by lazy { TiltSensor(this@GLWallpaperService, state) }

        // Live-service diagnostics. Tag is loggable by default at INFO so a plain
        // `adb logcat` shows whether this instance is visible, rendering and receiving
        // sensor events without changing any behaviour.
        private val instanceId = Integer.toHexString(System.identityHashCode(this))
        private val mainHandler = Handler(Looper.getMainLooper())
        private var surfaceReady = false
        private var surfaceGeneration = 0
        private var diagScheduled = false
        private var lastEventCount = 0L
        private var lastEventChangeNanos = 0L
        private var starvedLogged = false

        private val diagTick = object : Runnable {
            override fun run() {
                diagScheduled = false
                val glRenderer = renderer

                // Detect a listener that is "registered" but no longer delivering
                // samples: the renderer keeps drawing while the camera stays frozen.
                val events = tiltSensor.eventCount
                val now = System.nanoTime()
                if (events != lastEventCount) {
                    lastEventCount = events
                    lastEventChangeNanos = now
                    starvedLogged = false
                } else if (visible && tiltSensor.registered &&
                    lastEventChangeNanos != 0L &&
                    now - lastEventChangeNanos > 3_000_000_000L &&
                    !starvedLogged
                ) {
                    starvedLogged = true
                    Log.w(
                        TAG,
                        "engine=$instanceId sensor starved: registered=true but zero events " +
                            "for >3s (events=$events)"
                    )
                }

                Log.i(
                    TAG,
                    "diag engine=$instanceId renderer=${glRenderer?.instanceId} " +
                        "surfaceGen=$surfaceGeneration visible=$visible surface=$surfaceReady " +
                        "sensor=${tiltSensor.sensorDescription} registered=${tiltSensor.registered} " +
                        "events=$events " +
                        "tilt=(${fmt(state.tiltX)},${fmt(state.tiltY)}) " +
                        "settings(str=${state.strength},rot=${state.rotationStrength}," +
                        "zoom=${fmt(state.zoom)},recenter=${state.recenteringEnabled}) " +
                        "frames=${glRenderer?.frameCount ?: 0L} " +
                        (glRenderer?.diagSnapshot ?: "renderer=null")
                )
                if (visible) scheduleDiag()
            }
        }

        private fun scheduleDiag() {
            if (diagScheduled) return
            diagScheduled = true
            mainHandler.postDelayed(diagTick, 1_000L)
        }

        private fun stopDiag() {
            diagScheduled = false
            mainHandler.removeCallbacks(diagTick)
        }

        private fun fmt(value: Float): String = String.format(Locale.US, "%.3f", value)

        private var glView: WallpaperGLSurfaceView? = null
        private var renderer: MeshRenderer? = null
        private var rendering = false
        private var visible = false
        private var lastContentVersion = Int.MIN_VALUE
        private var lastReconstructionGeneration = Int.MIN_VALUE
        private var textureRequestPending = false

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setOffsetNotificationsEnabled(false)

            Log.i(TAG, "engine=$instanceId onCreate isVisible=$isVisible")

            state.load(prefs)
            prefs.registerOnSharedPreferenceChangeListener(this)

            val view = WallpaperGLSurfaceView(this@GLWallpaperService)
            view.setEGLContextClientVersion(3) // GLES 3.0 for mesh renderer
            view.setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            view.preserveEGLContextOnPause = true
            val glRenderer = MeshRenderer(this@GLWallpaperService, state)
            renderer = glRenderer
            glRenderer.setOnNeedsReload { maybeReloadTextures(force = true) }
            glRenderer.setOnRenderError { message ->
                Log.e(TAG, "Wallpaper render error: $message")
            }
            // The reference pose must be the pose the user sees the wallpaper in, not the
            // pose from when the engine registered its listener (which can be seconds
            // earlier and in a different attitude). Re-base on the first presented frame.
            glRenderer.setOnFirstFrame {
                Log.i(TAG, "engine=$instanceId first frame presented")
                if (visible) tiltSensor.rebase()
            }
            view.setRenderer(glRenderer)
            view.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            view.attachToSurface(surfaceHolder)
            // The GL thread starts immediately when a renderer is set. Keep it paused
            // until the wallpaper actually becomes visible.
            view.onPause()
            glView = view

            if (isVisible) {
                visible = true
                startRendering()
                maybeReloadTextures()
                startSensors()
                scheduleDiag()
            }
        }

        override fun onVisibilityChanged(visible: Boolean) {
            Log.i(
                TAG,
                "engine=$instanceId visibility=$visible surface=$surfaceReady " +
                    "rendering=$rendering"
            )
            // If visibility state hasn't actually changed, avoid redundant work.
            if (this.visible == visible) {
                return
            }
            this.visible = visible
            if (visible) {
                startRendering()
                maybeReloadTextures()
                startSensors()
                scheduleDiag()
                // Ensure the neutral pose is the pose the user sees now, not the pose
                // from when the sensor first registered (which may have been while
                // the wallpaper was covered). Safe to call repeatedly.
                tiltSensor.rebase()
            } else {
                stopSensors()
                stopRendering()
                stopDiag()
            }
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            surfaceReady = true
            surfaceGeneration++
            // Sync visibility flag with the engine's actual state. onVisibilityChanged
            // may not have fired yet (or may be missed on some OEM builds), so we
            // defensively read isVisible here to guarantee sensors start when the
            // wallpaper is actually showing.
            val currentlyVisible = isVisible
            if (currentlyVisible != visible) {
                Log.i(TAG, "engine=$instanceId visibility sync: flag=$visible -> isVisible=$currentlyVisible")
                visible = currentlyVisible
            }
            Log.i(
                TAG,
                "engine=$instanceId surfaceCreated gen=$surfaceGeneration " +
                    "valid=${holder.surface.isValid} visible=$visible"
            )
            glView?.surfaceCreated(holder)
            if (visible) {
                startRendering()
                startSensors()
                scheduleDiag()
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            Log.i(TAG, "engine=$instanceId surfaceChanged ${width}x${height}")
            glView?.surfaceChanged(holder, format, width, height)
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            surfaceReady = false
            Log.i(TAG, "engine=$instanceId surfaceDestroyed")
            glView?.surfaceDestroyed(holder)
        }

        override fun onDestroy() {
            Log.i(TAG, "engine=$instanceId onDestroy")
            stopDiag()
            stopSensors()
            stopRendering()
            renderer?.releasePending()
            glView?.shutdown()
            glView = null
            renderer = null
            prefs.unregisterOnSharedPreferenceChangeListener(this)
            super.onDestroy()
        }

        /**
         * Reloads textures and mesh only when the preprocessing stage committed a valid set of
         * reconstruction outputs. A build that is running, failed or cancelled leaves the
         * currently displayed (last complete) layers untouched.
         */
        private fun maybeReloadTextures(force: Boolean = false) {
            val view = glView ?: return
            val glRenderer = renderer ?: return
            if (textureRequestPending) return

            if (!BackgroundReconstruction.isReady(this@GLWallpaperService)) {
                Log.w(TAG, "Reconstruction is not ready; keeping current wallpaper layers")
                // The wallpaper can also be selected directly from the system picker,
                // bypassing the app. Rebuild in the background so it heals itself once
                // the outputs are committed (KEY_RECON_GENERATION triggers a reload).
                // Do not consume the version/generation markers until a valid set is
                // available, so a failed attempt is retried on the next visibility change.
                BackgroundReconstruction.request(this@GLWallpaperService)
                return
            }

            val version = Settings.contentVersion(prefs)
            val generation = prefs.getInt(Settings.KEY_RECON_GENERATION, 0)
            if (!force &&
                version == lastContentVersion &&
                generation == lastReconstructionGeneration
            ) {
                return
            }

            textureRequestPending = true
            Log.i(TAG, "engine=$instanceId loading layers version=$version generation=$generation")
            val invert = Settings.invertDepth(prefs)
            val smoothing = Settings.depthSmoothing(prefs)
            val bgBlur = Settings.bgBlur(prefs)
            TextureLoader.request(
                this@GLWallpaperService,
                invert,
                smoothing,
                bgBlur,
                onReady = { prepared ->
                    textureRequestPending = false
                    if (glView !== view) {
                        prepared.recycle()
                    } else {
                        // Commit the markers only once a set of layers exists. If the
                        // upload is lost (surface destroyed, OOM) the renderer asks for
                        // a forced reload instead of the service skipping it.
                        lastContentVersion = version
                        lastReconstructionGeneration = generation
                        view.queueEvent { glRenderer.applyPrepared(prepared) }
                        Log.i(TAG, "engine=$instanceId layers queued for upload")
                    }
                    // Catch a reconstruction/settings change that arrived while this
                    // request was in flight.
                    maybeReloadTextures()
                },
                onError = { message ->
                    textureRequestPending = false
                    Log.e(TAG, "Unable to load wallpaper layers: $message")
                    maybeReloadTextures()
                }
            )
        }

        private fun startRendering() {
            if (rendering || !visible) return
            // Do not latch `rendering` before a view exists: a visibility callback that
            // arrives before onCreate would otherwise leave the GL thread paused forever.
            val view = glView ?: return
            view.onResume()
            rendering = true
            Log.i(TAG, "engine=$instanceId rendering resumed surfaceGen=$surfaceGeneration")
        }

        private fun stopRendering() {
            if (!rendering) return
            glView?.onPause()
            rendering = false
            state.tiltX = 0f
            state.tiltY = 0f
            Log.i(TAG, "engine=$instanceId rendering paused")
        }

        private fun startSensors() {
            if (!visible) return
            tiltSensor.start()
        }

        private fun stopSensors() {
            tiltSensor.stop()
        }

        override fun onSharedPreferenceChanged(
            sharedPreferences: SharedPreferences?,
            key: String?
        ) {
            when (key) {
                Settings.KEY_STRENGTH -> state.strength = Settings.strength(prefs)
                Settings.KEY_ROTATION_STRENGTH ->
                    state.rotationStrength = Settings.rotationStrength(prefs)
                Settings.KEY_ZOOM -> state.zoom = Settings.zoom(prefs)
                Settings.KEY_FOCUS -> state.focus = Settings.focus(prefs)
                Settings.KEY_INVERT_DEPTH -> state.invertDepth = Settings.invertDepth(prefs)
                Settings.KEY_DEPTH_SMOOTHING ->
                    state.depthSmoothing = Settings.depthSmoothing(prefs)

                Settings.KEY_FILL_MODE ->
                    state.fillMode = Settings.fillMode(prefs)

                Settings.KEY_RECENTERING_ENABLED ->
                    state.recenteringEnabled = Settings.recenteringEnabled(prefs)

                Settings.KEY_CONTENT_VERSION ->
                    if (visible) maybeReloadTextures()

                Settings.KEY_RECON_GENERATION ->
                    if (visible) maybeReloadTextures()
            }
        }
    }

    private companion object {
        const val TAG = "GLWallpaperService"
    }
}