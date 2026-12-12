package com.example.wallpaper3d

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import android.view.WindowManager
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Shared gyroscope/rotation-vector handler. The wallpaper engine and the settings preview
 * both feed their own [WallpaperState] through this exact code path.
 */
class TiltSensor(
    private val context: Context,
    private val state: WallpaperState
) : SensorEventListener {

    private var sensor: Sensor? = null
    private var registered = false

    // Sensor math state, reused to avoid allocations in the sensor callback.
    private val qCur = FloatArray(4)
    private val qRef = FloatArray(4)
    @Volatile private var hasReference = false
    private var lastSensorTimestampNanos = 0L
    private var filteredX = 0f
    private var filteredY = 0f

    fun start() {
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: return

        val rotationSensor = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: return

        sensor = rotationSensor
        resetAnchor()

        if (registered) return
        manager.registerListener(this, rotationSensor, SensorManager.SENSOR_DELAY_GAME)
        registered = true
    }

    fun stop() {
        if (!registered) return
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        manager?.unregisterListener(this)
        registered = false
        sensor = null
        resetAnchor()
    }

    /**
     * Drops the previous neutral pose. The next sensor event becomes the new reference,
     * so a session always starts centered at the user's current holding angle.
     */
    private fun resetAnchor() {
        hasReference = false
        lastSensorTimestampNanos = 0L
        filteredX = 0f
        filteredY = 0f
        state.tiltX = 0f
        state.tiltY = 0f
    }

    override fun onSensorChanged(event: SensorEvent) {
        val activeSensor = sensor ?: return
        if (event.sensor.type != activeSensor.type) return

        SensorManager.getQuaternionFromVector(qCur, event.values)
        normalize(qCur)

        if (!hasReference) {
            // Capture the pose at which rendering became active as "neutral".
            System.arraycopy(qCur, 0, qRef, 0, 4)
            hasReference = true
            lastSensorTimestampNanos = event.timestamp
            filteredX = 0f
            filteredY = 0f
            state.tiltX = 0f
            state.tiltY = 0f
            return
        }

        val dt = if (lastSensorTimestampNanos == 0L) {
            0.016f
        } else {
            ((event.timestamp - lastSensorTimestampNanos) / 1_000_000_000.0)
                .toFloat()
                .coerceIn(0.001f, 0.25f)
        }
        lastSensorTimestampNanos = event.timestamp

        // Quaternions q and -q are the same rotation. Flip to the same hemisphere so the
        // relative rotation never takes the long way around.
        if (dot(qCur, qRef) < 0f) {
            for (i in 0..3) qCur[i] = -qCur[i]
        }

        // Re-center slowly (time constant ~3 s) so holding the phone at a new angle
        // settles the image back to neutral instead of staying permanently shifted.
        // Only recenter if enabled in settings.
        if (state.recenteringEnabled) {
            val recenter = (1.0 - exp(-dt / RECENTER_TAU_SECONDS)).toFloat()
            nlerp(qRef, qCur, recenter)
        }

        // Relative rotation expressed in device coordinates: qRel = qRef^-1 * qCur.
        val aw = qRef[0]
        val ax = -qRef[1]
        val ay = -qRef[2]
        val az = -qRef[3]
        val bw = qCur[0]
        val bx = qCur[1]
        val by = qCur[2]
        val bz = qCur[3]

        val relW = aw * bw - ax * bx - ay * by - az * bz
        val relX = aw * bx + ax * bw + ay * bz - az * by
        val relY = aw * by - ax * bz + ay * bw + az * bx

        // Convert the relative quaternion to a rotation vector (axis * angle).
        val clampedW = relW.coerceIn(-1f, 1f)
        val sinHalf = sqrt((1f - clampedW * clampedW).coerceAtLeast(0f))
        val angleScale = if (sinHalf < 1e-6f) {
            2f
        } else {
            (2f * atan2(sinHalf, clampedW) / sinHalf)
        }
        val rx = relX * angleScale
        val ry = relY * angleScale

        // Map device axes onto the current screen axes (display rotation).
        val sx: Float
        val sy: Float
        when (displayRotation()) {
            Surface.ROTATION_90 -> {
                sx = ry
                sy = -rx
            }

            Surface.ROTATION_180 -> {
                sx = -rx
                sy = -ry
            }

            Surface.ROTATION_270 -> {
                sx = -ry
                sy = rx
            }

            else -> {
                sx = rx
                sy = ry
            }
        }

        // Horizontal = rotation about the screen's vertical axis (Android's "roll"),
        // vertical = rotation about the screen's horizontal axis (pitch).
        // +/- 15 degrees maps to +/- 1.
        val rawX = (-sy / RADIANS_15_DEGREES).coerceIn(-1f, 1f)
        val rawY = (sx / RADIANS_15_DEGREES).coerceIn(-1f, 1f)

        filteredX += (rawX - filteredX) * SMOOTHING_ALPHA
        filteredY += (rawY - filteredY) * SMOOTHING_ALPHA

        state.tiltX = filteredX.coerceIn(-1f, 1f)
        state.tiltY = filteredY.coerceIn(-1f, 1f)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int {
        return try {
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManager.defaultDisplay.rotation
        } catch (e: Exception) {
            Surface.ROTATION_0
        }
    }

    private fun dot(a: FloatArray, b: FloatArray): Float =
        a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]

    private fun normalize(q: FloatArray) {
        val length = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        if (length > 1e-6f) {
            val inv = 1f / length
            for (i in 0..3) q[i] *= inv
        }
    }

    /** Normalized lerp is accurate for the tiny per-event steps used here. */
    private fun nlerp(target: FloatArray, source: FloatArray, t: Float) {
        for (i in 0..3) {
            target[i] += (source[i] - target[i]) * t
        }
        normalize(target)
    }

    private companion object {
        const val SMOOTHING_ALPHA = 0.15f
        const val RECENTER_TAU_SECONDS = 3.0
        val RADIANS_15_DEGREES = (Math.PI / 12.0).toFloat()
    }
}
