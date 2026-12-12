package com.example.wallpaper3d

import android.content.SharedPreferences
import android.opengl.GLSurfaceView
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder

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

        private var glView: WallpaperGLSurfaceView? = null
        private var renderer: ParallaxRenderer? = null
        private var rendering = false
        private var visible = false
        private var lastContentVersion = Int.MIN_VALUE

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setOffsetNotificationsEnabled(false)

            state.load(prefs)
            lastContentVersion = Settings.contentVersion(prefs)
            prefs.registerOnSharedPreferenceChangeListener(this)

            val view = WallpaperGLSurfaceView(this@GLWallpaperService)
            view.setEGLContextClientVersion(2)
            view.setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            view.preserveEGLContextOnPause = true
            val glRenderer = ParallaxRenderer(this@GLWallpaperService, state)
            renderer = glRenderer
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
                startSensors()
            }
        }

        override fun onVisibilityChanged(visible: Boolean) {
            this.visible = visible
            if (visible) {
                startRendering()
                maybeReloadTextures()
                startSensors()
            } else {
                stopSensors()
                stopRendering()
            }
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            glView?.surfaceCreated(holder)
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            glView?.surfaceChanged(holder, format, width, height)
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            glView?.surfaceDestroyed(holder)
        }

        override fun onDestroy() {
            stopSensors()
            stopRendering()
            glView?.shutdown()
            glView = null
            renderer = null
            prefs.unregisterOnSharedPreferenceChangeListener(this)
            super.onDestroy()
        }

        /**
         * The settings screen bumps [Settings.KEY_CONTENT_VERSION] whenever the photo, depth
         * map, invert flag or smoothing radius changes. Compare on every visibility change,
         * then decode off the GL thread and upload on it.
         */
        private fun maybeReloadTextures() {
            val view = glView ?: return
            val glRenderer = renderer ?: return

            val version = Settings.contentVersion(prefs)
            if (version == lastContentVersion) return
            lastContentVersion = version

            val invert = Settings.invertDepth(prefs)
            val smoothing = Settings.depthSmoothing(prefs)
            TextureLoader.request(
                this@GLWallpaperService,
                version,
                invert,
                smoothing
            ) { prepared ->
                if (glView !== view) {
                    prepared.recycle()
                } else {
                    view.queueEvent { glRenderer.applyPrepared(prepared) }
                }
            }
        }

        private fun startRendering() {
            if (rendering || !visible) return
            glView?.onResume()
            rendering = true
        }

        private fun stopRendering() {
            if (!rendering) return
            glView?.onPause()
            rendering = false
            state.tiltX = 0f
            state.tiltY = 0f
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
            }
        }
    }
}
