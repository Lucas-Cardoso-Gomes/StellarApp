package com.astrostacker.sensors

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import com.astrostacker.data.model.LivePointingState
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class CelestialTelemetryCollector(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotationSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val fusedLocationClient = LocationServices.getFusedLocationProviderClient(context)

    private val _liveState = MutableStateFlow(LivePointingState())
    val liveState: StateFlow<LivePointingState> = _liveState.asStateFlow()

    private val rotationMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)

    // Rolling window buffers for circular-filtered pointing average during capture
    private val lock = Any()
    private var isSamplingCapture = false
    private val azTrueSamplesRad = mutableListOf<Double>()
    private val altSamplesDeg = mutableListOf<Double>()
    private val rollSamplesRad = mutableListOf<Double>()
    private val accuracySamples = mutableListOf<Int>()

    private var currentAccuracy: Int = SensorManager.SENSOR_STATUS_UNRELIABLE
    private var lastLocation: Location? = null

    fun startSensors() {
        rotationSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun stopSensors() {
        sensorManager.unregisterListener(this)
    }

    @SuppressLint("MissingPermission")
    suspend fun refreshLocation(): Location? {
        return try {
            val current = fusedLocationClient.getCurrentLocation(
                Priority.PRIORITY_HIGH_ACCURACY,
                null
            ).await() ?: fusedLocationClient.lastLocation.await()
            if (current != null) {
                lastLocation = current
                _liveState.value = _liveState.value.copy(
                    latitude = current.latitude,
                    longitude = current.longitude,
                    altitudeM = current.altitude,
                    hasGpsFix = true
                )
            }
            current
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            lastLocation
        }
    }

    fun beginCaptureAveraging() {
        synchronized(lock) {
            azTrueSamplesRad.clear()
            altSamplesDeg.clear()
            rollSamplesRad.clear()
            accuracySamples.clear()
            isSamplingCapture = true
        }
    }

    fun finishCaptureAveraging(): LivePointingState {
        synchronized(lock) {
            isSamplingCapture = false
            if (azTrueSamplesRad.isEmpty()) {
                return _liveState.value
            }
            val azMean = circularMeanDeg(azTrueSamplesRad)
            val altMean = altSamplesDeg.average().coerceIn(-90.0, 90.0)
            val rollMean = circularMeanSignedDeg(rollSamplesRad)
            val accMode = accuracySamples.maxOrNull() ?: currentAccuracy
            val cur = _liveState.value
            return cur.copy(
                azimuthTrueDeg = azMean,
                altitudeDeg = altMean,
                rollDeg = rollMean,
                sensorAccuracy = accMode
            )
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return

        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        // Remap device coordinates so rear camera optical axis (-Z) maps to Y (pointing direction)
        SensorManager.remapCoordinateSystem(
            rotationMatrix,
            SensorManager.AXIS_X,
            SensorManager.AXIS_MINUS_Z,
            remappedMatrix
        )
        SensorManager.getOrientation(remappedMatrix, orientationAngles)

        val azMagDeg = ((Math.toDegrees(orientationAngles[0].toDouble()) % 360.0) + 360.0) % 360.0
        val altDeg = (-Math.toDegrees(orientationAngles[1].toDouble())).coerceIn(-90.0, 90.0)
        val rollDeg = Math.toDegrees(orientationAngles[2].toDouble())

        val declinationDeg = lastLocation?.let { loc ->
            GeomagneticField(
                loc.latitude.toFloat(),
                loc.longitude.toFloat(),
                loc.altitude.toFloat(),
                System.currentTimeMillis()
            ).declination.toDouble()
        } ?: 0.0

        val azTrueDeg = (((azMagDeg + declinationDeg) % 360.0) + 360.0) % 360.0

        _liveState.value = _liveState.value.copy(
            azimuthMagneticDeg = azMagDeg,
            azimuthTrueDeg = azTrueDeg,
            altitudeDeg = altDeg,
            rollDeg = rollDeg,
            sensorAccuracy = currentAccuracy
        )

        synchronized(lock) {
            if (isSamplingCapture) {
                azTrueSamplesRad.add(Math.toRadians(azTrueDeg))
                altSamplesDeg.add(altDeg)
                rollSamplesRad.add(Math.toRadians(rollDeg))
                accuracySamples.add(currentAccuracy)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type == Sensor.TYPE_ROTATION_VECTOR) {
            currentAccuracy = accuracy
        }
    }

    companion object {
        fun computeFovDeg(sensorDimMm: Double, focalLengthMm: Double): Double {
            if (focalLengthMm <= 0.0 || sensorDimMm <= 0.0) return 0.0
            return Math.toDegrees(2.0 * atan(sensorDimMm / (2.0 * focalLengthMm)))
        }

        private fun circularMeanDeg(anglesRad: List<Double>): Double {
            var sumSin = 0.0
            var sumCos = 0.0
            for (r in anglesRad) {
                sumSin += sin(r)
                sumCos += cos(r)
            }
            val deg = Math.toDegrees(atan2(sumSin, sumCos))
            return ((deg % 360.0) + 360.0) % 360.0
        }

        private fun circularMeanSignedDeg(anglesRad: List<Double>): Double {
            var sumSin = 0.0
            var sumCos = 0.0
            for (r in anglesRad) {
                sumSin += sin(r)
                sumCos += cos(r)
            }
            val rad = atan2(sumSin, sumCos)
            val wrapped = if (rad > PI) rad - 2.0 * PI else rad
            return Math.toDegrees(wrapped)
        }
    }
}
