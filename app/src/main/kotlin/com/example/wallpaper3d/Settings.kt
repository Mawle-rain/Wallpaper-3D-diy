package com.example.wallpaper3d

import android.content.Context
import android.content.SharedPreferences
import kotlin.math.max
import kotlin.math.min

/**
 * Single source of truth for preference keys, defaults and the CPU-side parallax clamp.
 */
object Settings {
    const val PREFS_NAME = "wallpaper3d_settings"

    const val KEY_STRENGTH = "strength"
    const val KEY_ROTATION_STRENGTH = "rotation_strength"
    const val KEY_ZOOM = "zoom"
    const val KEY_FOCUS = "focus"
    const val KEY_INVERT_DEPTH = "invert_depth"
    const val KEY_DEPTH_SMOOTHING = "depth_smoothing"
    const val KEY_CONTENT_VERSION = "content_version"
    const val KEY_FILL_MODE = "fill_mode"
    const val KEY_BG_BLUR = "bg_blur"
    const val KEY_RECON_KEY = "reconstruction_key"
    const val KEY_RECON_GENERATION = "reconstruction_generation"
    const val KEY_CONFIRMED_KEY = "confirmed_cache_key"

    /** Slider value 0..100. */
    const val DEFAULT_STRENGTH = 65
    const val DEFAULT_ROTATION_STRENGTH = 65
    const val DEFAULT_ZOOM = 1.15f
    const val DEFAULT_FOCUS = 0.5f

    const val MIN_ZOOM = 1.0f
    const val MAX_ZOOM = 1.3f

    const val DEFAULT_INVERT_DEPTH = false
    // Matches the radius Stage 1 used for the bundled 735 px wide depth map.
    const val DEFAULT_DEPTH_SMOOTHING = 4
    const val MAX_DEPTH_SMOOTHING = 8

    const val FILL_STRETCH = 0
    const val FILL_ERASER = 1
    const val DEFAULT_FILL_MODE = FILL_ERASER

    const val MAX_BG_BLUR = 4

    /** Maximum raw shader offset factor before the safety clamp is applied. */
    const val MAX_STRENGTH_K = 0.15f

    /** Whether to enable automatic recentering of the reference orientation. */
    const val DEFAULT_RECENTERING_ENABLED = true
    const val KEY_RECENTERING_ENABLED = "recentering_enabled"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun strength(prefs: SharedPreferences): Int =
        prefs.getInt(KEY_STRENGTH, DEFAULT_STRENGTH).coerceIn(0, 100)

    fun rotationStrength(prefs: SharedPreferences): Int =
        prefs.getInt(KEY_ROTATION_STRENGTH, DEFAULT_ROTATION_STRENGTH).coerceIn(0, 100)

    fun zoom(prefs: SharedPreferences): Float =
        prefs.getFloat(KEY_ZOOM, DEFAULT_ZOOM).coerceIn(MIN_ZOOM, MAX_ZOOM)

    fun focus(prefs: SharedPreferences): Float =
        prefs.getFloat(KEY_FOCUS, DEFAULT_FOCUS).coerceIn(0f, 1f)

    fun invertDepth(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(KEY_INVERT_DEPTH, DEFAULT_INVERT_DEPTH)

    fun depthSmoothing(prefs: SharedPreferences): Int =
        prefs.getInt(KEY_DEPTH_SMOOTHING, DEFAULT_DEPTH_SMOOTHING)
            .coerceIn(0, MAX_DEPTH_SMOOTHING)

    fun fillMode(prefs: SharedPreferences): Int =
        prefs.getInt(KEY_FILL_MODE, DEFAULT_FILL_MODE)
            .let { if (it == FILL_ERASER) FILL_ERASER else FILL_STRETCH }

    fun bgBlur(prefs: SharedPreferences): Int =
        prefs.getInt(KEY_BG_BLUR, 0).coerceIn(0, MAX_BG_BLUR)

    fun recenteringEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(KEY_RECENTERING_ENABLED, DEFAULT_RECENTERING_ENABLED)

    fun confirmedKey(prefs: SharedPreferences): String? =
        prefs.getString(KEY_CONFIRMED_KEY, null)

    fun setConfirmedKey(prefs: SharedPreferences, key: String?) {
        prefs.edit().apply {
            if (key == null) remove(KEY_CONFIRMED_KEY) else putString(KEY_CONFIRMED_KEY, key)
        }.apply()
    }

    fun setRecenteredEnabled(prefs: SharedPreferences, enabled: Boolean) {
        if (recenteringEnabled(prefs) == enabled) return
        prefs.edit().putBoolean(KEY_RECENTERING_ENABLED, enabled).apply()
    }

    fun setFillMode(prefs: SharedPreferences, mode: Int) {
        val clamped = if (mode == FILL_ERASER) FILL_ERASER else FILL_STRETCH
        if (fillMode(prefs) == clamped) return
        // Fill mode only changes how the shader composites existing layers, so it must
        // not invalidate the reconstruction or reload textures.
        prefs.edit().putInt(KEY_FILL_MODE, clamped).apply()
    }

    /** The background texture is rebuilt with the new blur, so bump the version. */
    fun setBgBlur(prefs: SharedPreferences, radius: Int) {
        val clamped = radius.coerceIn(0, MAX_BG_BLUR)
        if (bgBlur(prefs) == clamped) return
        prefs.edit()
            .putInt(KEY_BG_BLUR, clamped)
            .putInt(KEY_CONTENT_VERSION, contentVersion(prefs) + 1)
            .apply()
    }

    fun contentVersion(prefs: SharedPreferences): Int =
        prefs.getInt(KEY_CONTENT_VERSION, 0)

    /** Bumps the counter that tells the wallpaper to reload its textures. */
    fun bumpContentVersion(prefs: SharedPreferences) {
        prefs.edit()
            .putInt(KEY_CONTENT_VERSION, contentVersion(prefs) + 1)
            .apply()
    }

    /** Saves the flag; bumps the content version when it actually changed. */
    fun setInvertDepth(prefs: SharedPreferences, invert: Boolean): Boolean {
        if (invertDepth(prefs) == invert) return false
        prefs.edit()
            .putBoolean(KEY_INVERT_DEPTH, invert)
            .putInt(KEY_CONTENT_VERSION, contentVersion(prefs) + 1)
            .apply()
        return true
    }

    /** Saves the radius; bumps the content version when it actually changed. */
    fun setDepthSmoothing(prefs: SharedPreferences, radius: Int): Boolean {
        val clamped = radius.coerceIn(0, MAX_DEPTH_SMOOTHING)
        if (depthSmoothing(prefs) == clamped) return false
        prefs.edit()
            .putInt(KEY_DEPTH_SMOOTHING, clamped)
            .putInt(KEY_CONTENT_VERSION, contentVersion(prefs) + 1)
            .apply()
        return true
    }

    /**
     * Maps the 0..100 strength slider to the shader's k and clamps it on the CPU:
     *
     *     k * max(focus, 1 - focus) <= margin
     *
     * The largest possible |d - focus| is max(focus, 1 - focus), and margin is half of the
     * extra image area revealed by the zoom. Keeping within that margin guarantees that
     * uvView + offset never leaves [0, 1], so the frame edge can never reveal empty space.
     */
    fun effectiveStrength(strengthPercent: Int, zoom: Float, focus: Float): Float {
        val s = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val margin = (1.0f - 1.0f / s) * 0.5f
        val f = focus.coerceIn(0f, 1f)
        val raw = (strengthPercent.coerceIn(0, 100) / 100f) * MAX_STRENGTH_K
        val maxAllowed = margin / max(f, 1f - f)
        return min(raw, maxAllowed)
    }
}
