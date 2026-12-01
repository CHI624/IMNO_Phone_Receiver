package com.victoragbara.imno_glasses_streamer

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Streams orientation-independent camera forward yaw in clockwise-positive degrees (`[-180, 180)`)
 * using `TYPE_GAME_ROTATION_VECTOR` (gyro-fused, immune to indoor magnetic anomalies) with fallback
 * to `TYPE_ROTATION_VECTOR`.
 */
class GlassesImuTracker(
    context: Context,
    private val onYawSample: (yawDeg: Float, timestampMs: Long) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val rotationMatrix = FloatArray(9)
    @Volatile private var running = false
    private var lastEmitMs = 0L
    private var lastEmitYawDeg = Float.NaN

    fun start() {
        if (running) return
        val sm = sensorManager ?: return
        val sensor = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: return
        running = true
        lastEmitMs = 0L
        lastEmitYawDeg = Float.NaN
        sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        if (!running) return
        running = false
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!running) return
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        val yawDeg = cameraForwardYawFromRotationMatrix(rotationMatrix) ?: return
        val nowMs = System.currentTimeMillis()
        val deltaYaw = if (lastEmitYawDeg.isNaN()) 999f else abs(normalizeAngleDeg(yawDeg - lastEmitYawDeg))
        if (nowMs - lastEmitMs >= MIN_EMIT_INTERVAL_MS || (deltaYaw >= 2.0f && nowMs - lastEmitMs >= 50L)) {
            lastEmitMs = nowMs
            lastEmitYawDeg = yawDeg
            onYawSample(yawDeg, nowMs)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val MIN_EMIT_INTERVAL_MS = 100L

        fun normalizeAngleDeg(deg: Float): Float {
            var a = deg % 360f
            if (a >= 180f) a -= 360f
            if (a < -180f) a += 360f
            return a
        }

        /**
         * Projects device camera forward (`-Z_device`) onto world horizontal XY via `R * [0, 0, -1]^T`.
         * Positive delta = clockwise / turning right, matching iOS CoreMotion & `VisualPlaceLocalizer`.
         */
        fun cameraForwardYawFromRotationMatrix(r: FloatArray): Float? {
            if (r.size < 9) return null
            val fx = -r[2]
            val fy = -r[5]
            if (hypot(fx.toDouble(), fy.toDouble()) < 0.25) return null
            val deg = (atan2(fx.toDouble(), fy.toDouble()) * (180.0 / PI)).toFloat()
            return normalizeAngleDeg(deg)
        }
    }
}
