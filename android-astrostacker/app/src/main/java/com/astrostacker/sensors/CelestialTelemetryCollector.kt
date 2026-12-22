package com.astrostacker.sensors

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.SystemClock
import com.astrostacker.data.model.LivePointingState
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

data class PointingCaptureSummary(
    val azimuthTrueDeg: Double,
    val altitudeDeg: Double,
    val rollDeg: Double,
    val azimuthStdDeg: Double,
    val altitudeStdDeg: Double,
    val sensorAccuracyWorst: Int,
    val magnetometerAccuracyWorst: Int?,
    val headingAccuracyDeg: Double?,
    val compassOffsetAppliedDeg: Double,
    val altitudeOffsetAppliedDeg: Double,
    val rollOffsetAppliedDeg: Double,
    val magneticDeclinationDeg: Double,
    val sampleCount: Int,
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Double,
    val hasGpsFix: Boolean,
    val gpsAccuracyM: Double?,
    val fixAgeSec: Double?
)

class CelestialTelemetryCollector(
    context: Context,
    private val calibrationStore: CompassCalibrationStore? = null
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotationSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val magnetometerSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val fusedLocationClient = LocationServices.getFusedLocationProviderClient(context)

    private val _liveState = MutableStateFlow(LivePointingState())
    val liveState: StateFlow<LivePointingState> = _liveState.asStateFlow()

    private val rotationMatrix = FloatArray(9)

    // Cached geomagnetic declination (recomputed only when location changes significantly or ages)
    private var cachedDeclinationDeg: Double = 0.0
    private var cachedDeclLat: Double = Double.NaN
    private var cachedDeclLon: Double = Double.NaN
    private var cachedDeclAlt: Double = Double.NaN
    private var cachedDeclTimeMs: Long = 0L

    // Gyroscope 2-second rolling window for tripod steadiness detection (mosaic auto-trigger)
    private val gyroLock = Any()
    private val gyroWindow = ArrayDeque<Pair<Long, Double>>() // (elapsedMs, omegaSq)

    // Rolling window buffers for circular-filtered pointing average during capture
    private val lock = Any()
    private var isSamplingCapture = false
    private val azTrueSamplesRad = mutableListOf<Double>()
    private val altSamplesDeg = mutableListOf<Double>()
    private val rollSamplesRad = mutableListOf<Double>()
    private val accuracySamples = mutableListOf<Int>()
    private val magAccuracySamples = mutableListOf<Int>()
    private val headingAccSamples = mutableListOf<Double>()

    @Volatile
    private var currentAccuracy: Int = SensorManager.SENSOR_STATUS_UNRELIABLE
    @Volatile
    private var currentMagAccuracy: Int = -1
    @Volatile
    private var currentHeadingAccDeg: Double? = null
    @Volatile
    private var lastLocation: Location? = null
    @Volatile
    private var lastValidAzMagRad: Double = 0.0

    fun startSensors() {
        rotationSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        magnetometerSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        gyroSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun stopSensors() {
        sensorManager.unregisterListener(this)
    }

    @SuppressLint("MissingPermission")
    suspend fun refreshLocation(timeoutMs: Long = 4500L): Location? {
        _liveState.value = _liveState.value.copy(waitingForGps = true)
        return try {
            val current = withTimeoutOrNull(timeoutMs) {
                runCatching {
                    fusedLocationClient.getCurrentLocation(
                        Priority.PRIORITY_HIGH_ACCURACY,
                        null
                    ).await()
                }.getOrNull()
            } ?: runCatching { fusedLocationClient.lastLocation.await() }.getOrNull()

            if (current != null && isValidCoordinate(current.latitude, current.longitude)) {
                lastLocation = current
                updateDeclinationCacheIfNeeded(current)
                val accM = if (current.hasAccuracy()) current.accuracy.toDouble() else null
                _liveState.value = _liveState.value.copy(
                    latitude = current.latitude,
                    longitude = current.longitude,
                    altitudeM = current.altitude,
                    hasGpsFix = true,
                    gpsAccuracyM = accM,
                    gpsFixTimeMs = current.time.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    gpsFixElapsedNanos = current.elapsedRealtimeNanos,
                    waitingForGps = false,
                    magneticDeclinationDeg = cachedDeclinationDeg
                )
            } else {
                _liveState.value = _liveState.value.copy(waitingForGps = false)
            }
            lastLocation
        } catch (_: SecurityException) {
            _liveState.value = _liveState.value.copy(waitingForGps = false)
            null
        } catch (_: Exception) {
            _liveState.value = _liveState.value.copy(waitingForGps = false)
            lastLocation
        }
    }

    fun currentFixAgeSec(): Double? {
        val loc = lastLocation ?: return null
        val elapsedNs = loc.elapsedRealtimeNanos
        if (elapsedNs > 0L) {
            val ageNs = (SystemClock.elapsedRealtimeNanos() - elapsedNs).coerceAtLeast(0L)
            return ageNs / 1_000_000_000.0
        }
        val tMs = loc.time
        return if (tMs > 0L) {
            ((System.currentTimeMillis() - tMs).coerceAtLeast(0L)) / 1000.0
        } else {
            null
        }
    }

    fun beginCaptureAveraging() {
        synchronized(lock) {
            azTrueSamplesRad.clear()
            altSamplesDeg.clear()
            rollSamplesRad.clear()
            accuracySamples.clear()
            magAccuracySamples.clear()
            headingAccSamples.clear()
            isSamplingCapture = true
        }
    }

    fun finishCaptureAveraging(): PointingCaptureSummary {
        val cal = calibrationStore?.calibration?.value ?: CompassCalibration()
        val cur = _liveState.value
        val fixAge = currentFixAgeSec()
        synchronized(lock) {
            isSamplingCapture = false
            val sampleCount = azTrueSamplesRad.size
            if (sampleCount == 0) {
                return PointingCaptureSummary(
                    azimuthTrueDeg = cur.azimuthTrueDeg,
                    altitudeDeg = cur.altitudeDeg,
                    rollDeg = cur.rollDeg,
                    azimuthStdDeg = 0.0,
                    altitudeStdDeg = 0.0,
                    sensorAccuracyWorst = currentAccuracy,
                    magnetometerAccuracyWorst = currentMagAccuracy.takeIf { it >= 0 },
                    headingAccuracyDeg = currentHeadingAccDeg,
                    compassOffsetAppliedDeg = cal.azOffsetDeg,
                    altitudeOffsetAppliedDeg = cal.altOffsetDeg,
                    rollOffsetAppliedDeg = cal.rollOffsetDeg,
                    magneticDeclinationDeg = cachedDeclinationDeg,
                    sampleCount = 0,
                    latitude = if (cur.hasGpsFix) cur.latitude else 0.0,
                    longitude = if (cur.hasGpsFix) cur.longitude else 0.0,
                    altitudeM = if (cur.hasGpsFix) cur.altitudeM else 0.0,
                    hasGpsFix = cur.hasGpsFix,
                    gpsAccuracyM = cur.gpsAccuracyM,
                    fixAgeSec = fixAge
                )
            }
            val azMean = circularMeanDeg(azTrueSamplesRad)
            val altMean = altSamplesDeg.average().coerceIn(-90.0, 90.0)
            val rollMean = circularMeanSignedDeg(rollSamplesRad)
            val azStd = AstronomyMath.circularStdDevDeg(azTrueSamplesRad)
            val altStd = AstronomyMath.stdDev(altSamplesDeg)
            // Record WORST (minimum) accuracy seen during the exposure window!
            val worstAcc = accuracySamples.minOrNull() ?: currentAccuracy
            val worstMagAcc = magAccuracySamples.minOrNull() ?: currentMagAccuracy.takeIf { it >= 0 }
            val worstHeadingAcc = headingAccSamples.maxOrNull() ?: currentHeadingAccDeg

            return PointingCaptureSummary(
                azimuthTrueDeg = azMean,
                altitudeDeg = altMean,
                rollDeg = rollMean,
                azimuthStdDeg = azStd,
                altitudeStdDeg = altStd,
                sensorAccuracyWorst = worstAcc,
                magnetometerAccuracyWorst = worstMagAcc,
                headingAccuracyDeg = worstHeadingAcc,
                compassOffsetAppliedDeg = cal.azOffsetDeg,
                altitudeOffsetAppliedDeg = cal.altOffsetDeg,
                rollOffsetAppliedDeg = cal.rollOffsetDeg,
                magneticDeclinationDeg = cachedDeclinationDeg,
                sampleCount = sampleCount,
                latitude = if (cur.hasGpsFix) cur.latitude else 0.0,
                longitude = if (cur.hasGpsFix) cur.longitude else 0.0,
                altitudeM = if (cur.hasGpsFix) cur.altitudeM else 0.0,
                hasGpsFix = cur.hasGpsFix,
                gpsAccuracyM = cur.gpsAccuracyM,
                fixAgeSec = fixAge
            )
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                val wx = event.values[0].toDouble()
                val wy = event.values[1].toDouble()
                val wz = event.values[2].toDouble()
                val omegaSq = wx * wx + wy * wy + wz * wz
                val nowMs = SystemClock.elapsedRealtime()
                val rms = synchronized(gyroLock) {
                    gyroWindow.addLast(nowMs to omegaSq)
                    while (gyroWindow.isNotEmpty() && nowMs - gyroWindow.first().first > 2000L) {
                        gyroWindow.removeFirst()
                    }
                    if (gyroWindow.isEmpty()) 0.0 else sqrt(gyroWindow.sumOf { it.second } / gyroWindow.size)
                }
                _liveState.value = _liveState.value.copy(gyroRmsRadPerSec = rms)
            }

            Sensor.TYPE_MAGNETIC_FIELD -> {
                currentMagAccuracy = event.accuracy
                _liveState.value = _liveState.value.copy(magnetometerAccuracy = event.accuracy)
            }

            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                if (event.values.size >= 5) {
                    val hRad = event.values[4].toDouble()
                    if (hRad.isFinite() && hRad >= 0.0) {
                        currentHeadingAccDeg = Math.toDegrees(hRad)
                    }
                }

                // Direct rotation matrix camera optical axis (-Z in device frame) mapped to world ENU:
                // R is row-major device -> world (row 0 = East, row 1 = North, row 2 = Up).
                // Camera optical axis = (0, 0, -1) => look = (-R[2], -R[5], -R[8]).
                // Camera top (device +Y)           => up   = ( R[1],  R[4],  R[7]).
                // Camera right (device +X)         => right= ( R[0],  R[3],  R[6]).
                val lookE = -rotationMatrix[2].toDouble()
                val lookN = -rotationMatrix[5].toDouble()
                val lookU = (-rotationMatrix[8].toDouble()).coerceIn(-1.0, 1.0)

                val altRawDeg = Math.toDegrees(asin(lookU)).coerceIn(-90.0, 90.0)
                val horizNorm = hypot(lookE, lookN)

                // Near-zenith azimuth stability: smoothly blend to device-top horizontal projection
                // when the optical axis approaches vertical (avoiding getOrientation gimbal lock).
                val azMagRad = if (horizNorm > 0.08) {
                    val a = atan2(lookE, lookN)
                    lastValidAzMagRad = a
                    a
                } else {
                    // Use device -Y (or +Y) projected onto horizontal plane when pointing straight up
                    val upE = rotationMatrix[1].toDouble()
                    val upN = rotationMatrix[4].toDouble()
                    val upHoriz = hypot(upE, upN)
                    if (upHoriz > 0.1) {
                        // When phone lies flat facing sky, top of phone points opposite to look horizontal
                        val fallbackAz = atan2(-upE, -upN)
                        val t = (horizNorm / 0.08).coerceIn(0.0, 1.0)
                        val directAz = atan2(lookE, lookN)
                        val blended = atan2(
                            t * sin(directAz) + (1.0 - t) * sin(fallbackAz),
                            t * cos(directAz) + (1.0 - t) * cos(fallbackAz)
                        )
                        lastValidAzMagRad = blended
                        blended
                    } else {
                        lastValidAzMagRad
                    }
                }
                val azMagDeg = AstronomyMath.wrap360(Math.toDegrees(azMagRad))

                // Roll angle: angle of world Up (0,0,1) in the camera image plane (right, up)
                val upInCamX = rotationMatrix[6].toDouble()
                val upInCamY = rotationMatrix[7].toDouble()
                val rollRawDeg = if (hypot(upInCamX, upInCamY) > 0.05) {
                    Math.toDegrees(atan2(upInCamX, upInCamY))
                } else {
                    0.0
                }

                lastLocation?.let { updateDeclinationCacheIfNeeded(it) }
                val cal = calibrationStore?.calibration?.value ?: CompassCalibration()

                val azTrueDeg = AstronomyMath.wrap360(azMagDeg + cachedDeclinationDeg + cal.azOffsetDeg)
                val altDeg = (altRawDeg + cal.altOffsetDeg).coerceIn(-90.0, 90.0)
                val rollDeg = AstronomyMath.wrapSigned180(rollRawDeg + cal.rollOffsetDeg)

                _liveState.value = _liveState.value.copy(
                    azimuthMagneticDeg = azMagDeg,
                    azimuthTrueDeg = azTrueDeg,
                    altitudeDeg = altDeg,
                    rollDeg = rollDeg,
                    sensorAccuracy = currentAccuracy,
                    magnetometerAccuracy = currentMagAccuracy,
                    headingAccuracyDeg = currentHeadingAccDeg,
                    rotationMatrix = rotationMatrix.copyOf(),
                    compassOffsetAzDeg = cal.azOffsetDeg,
                    compassOffsetAltDeg = cal.altOffsetDeg,
                    compassOffsetRollDeg = cal.rollOffsetDeg,
                    magneticDeclinationDeg = cachedDeclinationDeg
                )

                synchronized(lock) {
                    if (isSamplingCapture) {
                        azTrueSamplesRad.add(Math.toRadians(azTrueDeg))
                        altSamplesDeg.add(altDeg)
                        rollSamplesRad.add(Math.toRadians(rollDeg))
                        accuracySamples.add(currentAccuracy)
                        if (currentMagAccuracy >= 0) {
                            magAccuracySamples.add(currentMagAccuracy)
                        }
                        currentHeadingAccDeg?.let { headingAccSamples.add(it) }
                    }
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        when (sensor?.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                currentAccuracy = accuracy
                _liveState.value = _liveState.value.copy(sensorAccuracy = accuracy)
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                currentMagAccuracy = accuracy
                _liveState.value = _liveState.value.copy(magnetometerAccuracy = accuracy)
            }
        }
    }

    private fun updateDeclinationCacheIfNeeded(loc: Location) {
        val nowMs = System.currentTimeMillis()
        val moved = cachedDeclLat.isNaN() ||
            abs(loc.latitude - cachedDeclLat) > 0.05 ||
            abs(loc.longitude - cachedDeclLon) > 0.05 ||
            abs(loc.altitude - cachedDeclAlt) > 200.0 ||
            (nowMs - cachedDeclTimeMs) > 6 * 3600 * 1000L
        if (moved) {
            cachedDeclinationDeg = GeomagneticField(
                loc.latitude.toFloat(),
                loc.longitude.toFloat(),
                loc.altitude.toFloat(),
                nowMs
            ).declination.toDouble()
            cachedDeclLat = loc.latitude
            cachedDeclLon = loc.longitude
            cachedDeclAlt = loc.altitude
            cachedDeclTimeMs = nowMs
        }
    }

    private fun isValidCoordinate(lat: Double, lon: Double): Boolean {
        if (!lat.isFinite() || !lon.isFinite()) return false
        if (lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0) return false
        // Reject exact (0, 0) uninitialized sentinel
        if (lat == 0.0 && lon == 0.0) return false
        return true
    }

    companion object {
        fun computeFovDeg(sensorDimMm: Double, focalLengthMm: Double): Double {
            if (focalLengthMm <= 0.0 || sensorDimMm <= 0.0) return 0.0
            return Math.toDegrees(2.0 * kotlin.math.atan(sensorDimMm / (2.0 * focalLengthMm)))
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
