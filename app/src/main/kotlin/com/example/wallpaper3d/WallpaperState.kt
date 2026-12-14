package com.example.wallpaper3d

import android.content.SharedPreferences

/**
 * Values shared between the wallpaper engine (main thread) and the GL renderer (GL thread).
 * Every field is volatile because it is written from the sensor/preference thread and read
 * from the render thread.
 */
class WallpaperState {
    @Volatile var strength: Int = Settings.DEFAULT_STRENGTH
    @Volatile var rotationStrength: Int = Settings.DEFAULT_ROTATION_STRENGTH
    @Volatile var zoom: Float = Settings.DEFAULT_ZOOM
    @Volatile var focus: Float = Settings.DEFAULT_FOCUS

    @Volatile var invertDepth: Boolean = Settings.DEFAULT_INVERT_DEPTH
    @Volatile var depthSmoothing: Int = Settings.DEFAULT_DEPTH_SMOOTHING
    @Volatile var fillMode: Int = Settings.DEFAULT_FILL_MODE
    @Volatile var contentVersion: Int = 0
    @Volatile var recenteringEnabled: Boolean = Settings.DEFAULT_RECENTERING_ENABLED

    /** Smoothed tilt, each component in [-1, 1]. */
    @Volatile var tiltX: Float = 0f
    @Volatile var tiltY: Float = 0f

    fun load(prefs: SharedPreferences) {
        strength = Settings.strength(prefs)
        rotationStrength = Settings.rotationStrength(prefs)
        zoom = Settings.zoom(prefs)
        focus = Settings.focus(prefs)
        invertDepth = Settings.invertDepth(prefs)
        depthSmoothing = Settings.depthSmoothing(prefs)
        fillMode = Settings.fillMode(prefs)
        contentVersion = Settings.contentVersion(prefs)
        recenteringEnabled = Settings.recenteringEnabled(prefs)
    }
}
