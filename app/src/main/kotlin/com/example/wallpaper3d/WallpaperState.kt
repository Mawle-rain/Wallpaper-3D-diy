package com.example.wallpaper3d

import android.content.SharedPreferences

/**
 * Values shared between the wallpaper engine (main thread) and the GL renderer (GL thread).
 * Every field is volatile because it is written from the sensor/preference thread and read
 * from the render thread.
 */
class WallpaperState {
    @Volatile var strength: Int = Settings.DEFAULT_STRENGTH
    @Volatile var zoom: Float = Settings.DEFAULT_ZOOM
    @Volatile var focus: Float = Settings.DEFAULT_FOCUS

    /** Smoothed tilt, each component in [-1, 1]. */
    @Volatile var tiltX: Float = 0f
    @Volatile var tiltY: Float = 0f

    fun load(prefs: SharedPreferences) {
        strength = Settings.strength(prefs)
        zoom = Settings.zoom(prefs)
        focus = Settings.focus(prefs)
    }
}
