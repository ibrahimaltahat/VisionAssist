package com.visionassist.ai.navigation

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure-JVM circular exponential moving average smoother for compass azimuth angles [0.0, 360.0).
 * Operates in unit-circle (sin, cos) space so transitions across 359° <-> 0° never wrap backwards.
 */
internal class CircularHeadingSmoother(
    private val alpha: Double = DEFAULT_ALPHA
) {
    private val clampedAlpha: Double = alpha.coerceIn(0.01, 1.0)
    private var initialized: Boolean = false
    private var sinEma: Double = 0.0
    private var cosEma: Double = 0.0

    @Synchronized
    fun update(rawDegrees: Double): Double {
        if (!rawDegrees.isFinite()) {
            return if (initialized) {
                RouteGeometry.normalizeBearingDegrees(Math.toDegrees(atan2(sinEma, cosEma)))
            } else {
                0.0
            }
        }
        val normalized = RouteGeometry.normalizeBearingDegrees(rawDegrees)
        val radians = Math.toRadians(normalized)
        val sampleSin = sin(radians)
        val sampleCos = cos(radians)

        if (!initialized) {
            sinEma = sampleSin
            cosEma = sampleCos
            initialized = true
        } else {
            sinEma = clampedAlpha * sampleSin + (1.0 - clampedAlpha) * sinEma
            cosEma = clampedAlpha * sampleCos + (1.0 - clampedAlpha) * cosEma
            if (sinEma * sinEma + cosEma * cosEma < DEGENERATE_VECTOR_EPSILON) {
                sinEma = sampleSin
                cosEma = sampleCos
            }
        }

        val smoothedDegrees = Math.toDegrees(atan2(sinEma, cosEma))
        return RouteGeometry.normalizeBearingDegrees(smoothedDegrees)
    }

    @Synchronized
    fun reset() {
        initialized = false
        sinEma = 0.0
        cosEma = 0.0
    }

    companion object {
        const val DEFAULT_ALPHA: Double = 0.25
        private const val DEGENERATE_VECTOR_EPSILON: Double = 1e-12
    }
}

/**
 * Android fused rear-camera True-North compass provider implementing [HeadingPort].
 *
 * Uses [Sensor.TYPE_ROTATION_VECTOR] (Gyroscope + Magnetometer + Accelerometer) when available,
 * automatically falling back to [Sensor.TYPE_ACCELEROMETER] + [Sensor.TYPE_MAGNETIC_FIELD].
 * Applies rear-camera portrait axis remapping (`AXIS_X`, `AXIS_Z`) when held upright/tilted,
 * with flat-hold gimbal-lock protection (`abs(rotationMatrix[8]) >= 0.707f`), geomagnetic
 * declination correction to True North, and circular smoothing across 359°/0°.
 */
class AndroidCameraHeadingProvider(
    context: Context
) : HeadingPort {

    private val appContext: Context = context.applicationContext
    private val sensorManager: SensorManager? =
        appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val _currentHeadingDegrees = MutableStateFlow<Double?>(null)
    override val currentHeadingDegrees: StateFlow<Double?> = _currentHeadingDegrees.asStateFlow()

    private val smoother = CircularHeadingSmoother()
    private val rotationMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private val lastAccelerometer = FloatArray(3)
    private val lastMagnetometer = FloatArray(3)

    @Volatile
    private var declinationDegrees: Float = 0f

    @Volatile
    private var isStarted: Boolean = false

    private var usingRotationVector: Boolean = false
    private var hasAccelerometer: Boolean = false
    private var hasMagnetometer: Boolean = false

    private val sensorEventListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            handleSensorEvent(event)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    @Synchronized
    override fun start() {
        if (isStarted) return
        val manager = sensorManager ?: return

        hasAccelerometer = false
        hasMagnetometer = false
        smoother.reset()

        val rotationVectorSensor = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (rotationVectorSensor != null) {
            val registered = manager.registerListener(
                sensorEventListener,
                rotationVectorSensor,
                SensorManager.SENSOR_DELAY_UI
            )
            if (registered) {
                usingRotationVector = true
                isStarted = true
                return
            }
        }

        val accelerometer = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val magnetometer = manager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        if (accelerometer != null && magnetometer != null) {
            val accelRegistered = manager.registerListener(
                sensorEventListener,
                accelerometer,
                SensorManager.SENSOR_DELAY_UI
            )
            val magRegistered = manager.registerListener(
                sensorEventListener,
                magnetometer,
                SensorManager.SENSOR_DELAY_UI
            )
            if (accelRegistered && magRegistered) {
                usingRotationVector = false
                isStarted = true
            } else {
                manager.unregisterListener(sensorEventListener)
            }
        }
    }

    override fun updateLocationForDeclination(point: GeoPoint) {
        if (!point.latitude.isFinite() || !point.longitude.isFinite()) return
        val field = GeomagneticField(
            point.latitude.toFloat(),
            point.longitude.toFloat(),
            0f,
            System.currentTimeMillis()
        )
        val dec = field.declination
        if (dec.isFinite()) {
            declinationDegrees = dec
        }
    }

    @Synchronized
    override fun stop() {
        if (isStarted) {
            sensorManager?.unregisterListener(sensorEventListener)
            isStarted = false
        }
        usingRotationVector = false
        hasAccelerometer = false
        hasMagnetometer = false
        smoother.reset()
        _currentHeadingDegrees.value = null
    }

    @Synchronized
    private fun handleSensorEvent(event: SensorEvent) {
        if (!isStarted) return
        val values = event.values
        if (values.size < 3 || !values[0].isFinite() || !values[1].isFinite() || !values[2].isFinite()) {
            return
        }

        val matrixReady = when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                if (!usingRotationVector) return
                for (i in values.indices) {
                    if (!values[i].isFinite()) return
                }
                SensorManager.getRotationMatrixFromVector(rotationMatrix, values)
                true
            }

            Sensor.TYPE_ACCELEROMETER -> {
                if (usingRotationVector) return
                System.arraycopy(values, 0, lastAccelerometer, 0, 3)
                hasAccelerometer = true
                hasMagnetometer && SensorManager.getRotationMatrix(
                    rotationMatrix,
                    null,
                    lastAccelerometer,
                    lastMagnetometer
                )
            }

            Sensor.TYPE_MAGNETIC_FIELD -> {
                if (usingRotationVector) return
                System.arraycopy(values, 0, lastMagnetometer, 0, 3)
                hasMagnetometer = true
                hasAccelerometer && SensorManager.getRotationMatrix(
                    rotationMatrix,
                    null,
                    lastAccelerometer,
                    lastMagnetometer
                )
            }

            else -> false
        }

        if (!matrixReady) return
        for (entry in rotationMatrix) {
            if (!entry.isFinite()) return
        }

        val orientationSource = if (abs(rotationMatrix[8]) < FLAT_HOLD_Z_THRESHOLD &&
            SensorManager.remapCoordinateSystem(
                rotationMatrix,
                SensorManager.AXIS_X,
                SensorManager.AXIS_Z,
                remappedMatrix
            )
        ) {
            remappedMatrix
        } else {
            rotationMatrix
        }

        SensorManager.getOrientation(orientationSource, orientationAngles)
        val azimuthRad = orientationAngles[0]
        if (!azimuthRad.isFinite()) return

        val magneticDegrees = Math.toDegrees(azimuthRad.toDouble())
        val trueNorthDegrees = RouteGeometry.normalizeBearingDegrees(
            magneticDegrees + declinationDegrees.toDouble()
        )
        _currentHeadingDegrees.value = smoother.update(trueNorthDegrees)
    }

    companion object {
        private const val FLAT_HOLD_Z_THRESHOLD: Float = 0.707f
    }
}
