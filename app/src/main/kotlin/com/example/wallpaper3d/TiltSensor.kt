package com.example.wallpaper3d

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import java.util.Locale
import kotlin.math.abs
import kotlin.math.acos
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
    @Volatile var registered = false
        private set

    @Volatile var sensorDescription: String = "none"
        private set

    @Volatile var eventCount: Long = 0L
        private set

    private val retryHandler = Handler(Looper.getMainLooper())
    private var retryAttempts = 0

    private val retryRegistration = Runnable {
        if (!registered && retryAttempts < MAX_RETRY_ATTEMPTS) {
            retryAttempts++
            Log.w(TAG, "retrying sensor registration (attempt $retryAttempts)")
            start()
        }
    }

    // Sensor math state, reused to avoid allocations in the sensor callback.
    private val qCur = FloatArray(4)
    private val qRef = FloatArray(4)
    private val qPrev = FloatArray(4)
    @Volatile private var hasReference = false
    private var hasPrev = false
    private var lastSensorTimestampNanos = 0L
    private var filteredX = 0f
    private var filteredY = 0f
    private var lastDebugLogNanos = 0L
    private var lastLargeAngleWarnNanos = 0L

    fun start() {
        // A repeated start must be a no-op. Lifecycle callbacks (visibility true and
        // surface created) can both call this, and re-baselining while the listener is
        // already running would discard the current neutral pose and snap the camera.
        if (registered) return

        val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        if (manager == null) {
            Log.e(TAG, "SensorManager unavailable; wallpaper cannot move")
            return
        }

        val gameRotation = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        val rotationVector = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val rotationSensor = gameRotation ?: rotationVector
        if (rotationSensor == null) {
            Log.e(
                TAG,
                "No rotation sensor available " +
                    "(GAME_ROTATION_VECTOR=null, ROTATION_VECTOR=null)"
            )
            return
        }
        if (gameRotation == null) {
            Log.w(
                TAG,
                "GAME_ROTATION_VECTOR unavailable; falling back to ROTATION_VECTOR " +
                    "${rotationVector?.name}"
            )
        }

        sensor = rotationSensor
        sensorDescription = buildString {
            append(rotationSensor.name)
            append(" type=").append(rotationSensor.type)
            append(" vendor=").append(rotationSensor.vendor)
        }
        resetAnchor()

        registered = manager.registerListener(
            this,
            rotationSensor,
            SensorManager.SENSOR_DELAY_GAME
        )
        if (registered) {
            retryAttempts = 0
            retryHandler.removeCallbacks(retryRegistration)
            Log.i(TAG, "registered $sensorDescription rateUs=SENSOR_DELAY_GAME")
        } else {
            // Never latch a failed registration as success: that leaves the wallpaper
            // rendering forever with a frozen camera. Retry a few times instead.
            Log.e(TAG, "registerListener FAILED for $sensorDescription")
            retryHandler.removeCallbacks(retryRegistration)
            retryHandler.postDelayed(retryRegistration, RETRY_DELAY_MS)
        }
    }

    fun stop() {
        retryHandler.removeCallbacks(retryRegistration)
        retryAttempts = 0
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        if (registered) {
            manager?.unregisterListener(this)
            Log.i(TAG, "unregistered listener")
        }
        // Always clear the identity, including after a failed registration, so the
        // service diagnostics never report a sensor that is not actually listening.
        registered = false
        sensor = null
        sensorDescription = "stopped"
        resetAnchor()
    }

    /**
     * Re-captures the neutral pose from the next sensor event. Called when the wallpaper
     * first presents a frame, so the reference is the pose the user is actually looking
     * at rather than the pose from when the engine/sensor started (which can be seconds
     * earlier and in a completely different attitude, e.g. phone still on a table).
     */
    fun rebase() {
        if (!registered) return
        resetAnchor()
        Log.i(TAG, "orientation baseline cleared; next event becomes neutral")
    }

    /**
     * Drops the previous neutral pose. The next sensor event becomes the new reference,
     * so a session always starts centered at the user's current holding angle.
     */
    private fun resetAnchor() {
        hasReference = false
        hasPrev = false
        lastSensorTimestampNanos = 0L
        lastDebugLogNanos = 0L
        lastLargeAngleWarnNanos = 0L
        filteredX = 0f
        filteredY = 0f
        state.tiltX = 0f
        state.tiltY = 0f
    }

    override fun onSensorChanged(event: SensorEvent) {
        val activeSensor = sensor ?: return
        if (event.sensor.type != activeSensor.type) return
        eventCount++

        SensorManager.getQuaternionFromVector(qCur, event.values)
        normalize(qCur)

        if (!hasReference) {
            // Capture the pose at which rendering became active as "neutral".
            System.arraycopy(qCur, 0, qRef, 0, 4)
            System.arraycopy(qCur, 0, qPrev, 0, 4)
            hasReference = true
            hasPrev = true
            lastSensorTimestampNanos = event.timestamp
            filteredX = 0f
            filteredY = 0f
            state.tiltX = 0f
            state.tiltY = 0f
            Log.i(
                TAG,
                String.format(
                    Locale.US,
                    "baseline captured qRef=(%.3f,%.3f,%.3f,%.3f) rot=%d",
                    qRef[0], qRef[1], qRef[2], qRef[3], displayRotation()
                )
            )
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

        // Measure how fast the raw orientation is actually changing. The recenter
        // below must NOT run while the device is being moved: chasing qCur with a
        // 1.2 s time constant would low-pass the whole motion, adding ~1.2 s of lag
        // and shrinking sustained displacement. It only runs when the device is
        // essentially still, which is exactly when "return to neutral" is desired.
        val cosHalfStep = abs(dot(qCur, qPrev)).coerceIn(0f, 1f)
        val angularSpeed = (2f * acos(cosHalfStep)) / dt
        val moving = hasPrev && angularSpeed > MOTION_THRESHOLD_RAD_PER_SEC
        System.arraycopy(qCur, 0, qPrev, 0, 4)
        hasPrev = true

        // Re-center smoothly (time constant ~1.2 s) so holding the phone at a new angle
        // settles the image back to neutral instead of staying permanently shifted.
        // Only recenter if enabled in settings and the device is not being moved.
        if (state.recenteringEnabled && !moving) {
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
        val relZ = aw * bz + ax * by - ay * bx + az * bw

        val relAngleDeg = (2.0 * acos(abs(relW).coerceIn(0f, 1f)) * 180.0 / Math.PI).toFloat()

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
        val rotation = displayRotation()
        val sx: Float
        val sy: Float
        when (rotation) {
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
        // +/- 10 degrees maps to +/- 1. The previous +/- 15 degree scale meant a
        // natural 5-8 degree tilt only used ~1/3 to ~1/2 of the available camera
        // travel. 10 degrees reaches the same (safe) limit at a natural tilt,
        // increasing displacement per degree by ~50% without touching geometry.
        val rawX = (-sy / RADIANS_10_DEGREES).coerceIn(-1f, 1f)
        val rawY = (sx / RADIANS_10_DEGREES).coerceIn(-1f, 1f)

        // Single frame-rate-independent low-pass. `dt` is the real time since the
        // previous event, so responsiveness is identical on devices that deliver
        // sensor samples at different rates. This is the ONLY orientation filter in
        // the pipeline: the renderer consumes state.tiltX/Y directly.
        val alpha = (1.0 - exp(-dt / SMOOTHING_TAU_SECONDS)).toFloat()
        filteredX += (rawX - filteredX) * alpha
        filteredY += (rawY - filteredY) * alpha

        state.tiltX = filteredX.coerceIn(-1f, 1f)
        state.tiltY = filteredY.coerceIn(-1f, 1f)

        // A relative pose this large means the baseline was captured in a very different
        // attitude than the current one (e.g. phone on a table when the engine started).
        // The camera mapping saturates in that state, so report the transition.
        if (relAngleDeg > LARGE_ANGLE_WARN_DEGREES &&
            event.timestamp - lastLargeAngleWarnNanos >= 2_000_000_000L
        ) {
            lastLargeAngleWarnNanos = event.timestamp
            Log.w(
                DEBUG_TAG,
                String.format(
                    Locale.US,
                    "large relative rotation %.1fdeg from baseline; camera saturating",
                    relAngleDeg
                )
            )
        }

        // Opt-in, throttled instrumentation. Enable on-device with:
        //   adb shell setprop log.tag.WallpaperTilt DEBUG
        if (event.timestamp - lastDebugLogNanos >= 500_000_000L &&
            Log.isLoggable(DEBUG_TAG, Log.DEBUG)
        ) {
            lastDebugLogNanos = event.timestamp
            Log.d(
                DEBUG_TAG,
                String.format(
                    Locale.US,
                    "dt=%.1fms rot=%d raw=(%.3f,%.3f) filt=(%.3f,%.3f) moving=%b " +
                        "angle=%.1f qCur=(%.3f,%.3f,%.3f,%.3f) " +
                        "qRef=(%.3f,%.3f,%.3f,%.3f) qRel=(%.3f,%.3f,%.3f,%.3f)",
                    dt * 1000f, rotation, rawX, rawY, filteredX, filteredY, moving,
                    relAngleDeg,
                    qCur[0], qCur[1], qCur[2], qCur[3],
                    qRef[0], qRef[1], qRef[2], qRef[3],
                    relW, relX, relY, relZ
                )
            )
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun displayRotation(): Int {
        return try {
            val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            // DISPLAY_DEFAULT is API 30+, use 0 for default display on older APIs
            val display = displayManager.getDisplay(0)
            display?.rotation ?: Surface.ROTATION_0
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
        // Single orientation low-pass time constant (seconds). An event arriving after
        // `dt` advances by 1 - exp(-dt / tau), so this behaves the same regardless of the
        // sensor's actual delivery rate. ~30 ms follows intentional motion promptly while
        // still rejecting sub-frame sensor noise. Do NOT add another filter downstream in
        // the renderer; that reintroduces catch-up lag.
        const val SMOOTHING_TAU_SECONDS = 0.03

        // Angular speed (rad/s) above which the device is considered "moving" and the
        // recenter anchor is frozen. ~1.1 deg/s: below the level of deliberate panning,
        // above the fused rotation vector's resting noise.
        const val MOTION_THRESHOLD_RAD_PER_SEC = 0.02f

        // Time constant of the exponential return-to-neutral blend. The activation
        // point is unchanged (recentering starts as soon as it is enabled); only the
        // return speed is faster than the previous 3.0 s.
        const val RECENTER_TAU_SECONDS = 1.2
        val RADIANS_10_DEGREES = (Math.PI / 18.0).toFloat()

        const val DEBUG_TAG = "WallpaperTilt"
        const val TAG = "WallpaperSensor"

        const val MAX_RETRY_ATTEMPTS = 5
        const val RETRY_DELAY_MS = 2_000L

        /** Relative pose beyond this is reported as a saturated mapping. */
        const val LARGE_ANGLE_WARN_DEGREES = 40f
    }
}
