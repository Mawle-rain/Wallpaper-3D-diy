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
    const val KEY_ZOOM = "zoom"
    const val KEY_FOCUS = "focus"

    /** Slider value 0..100. */
    const val DEFAULT_STRENGTH = 65
    const val DEFAULT_ZOOM = 1.15f
    const val DEFAULT_FOCUS = 0.5f

    const val MIN_ZOOM = 1.0f
    const val MAX_ZOOM = 1.3f

    /** Maximum raw shader offset factor before the safety clamp is applied. */
    const val MAX_STRENGTH_K = 0.15f

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun strength(prefs: SharedPreferences): Int =
        prefs.getInt(KEY_STRENGTH, DEFAULT_STRENGTH).coerceIn(0, 100)

    fun zoom(prefs: SharedPreferences): Float =
        prefs.getFloat(KEY_ZOOM, DEFAULT_ZOOM).coerceIn(MIN_ZOOM, MAX_ZOOM)

    fun focus(prefs: SharedPreferences): Float =
        prefs.getFloat(KEY_FOCUS, DEFAULT_FOCUS).coerceIn(0f, 1f)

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
