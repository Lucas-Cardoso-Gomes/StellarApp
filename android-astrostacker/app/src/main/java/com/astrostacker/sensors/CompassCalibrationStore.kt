package com.astrostacker.sensors

import android.content.Context
import com.astrostacker.data.model.AstroTelemetryPayload
import com.astrostacker.data.model.TelemetryJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.time.Instant
import kotlin.math.abs

@Serializable
data class CompassCalibrationSample(
    val captureId: String,
    val azOffsetDeg: Double,
    val altOffsetDeg: Double,
    val rollOffsetDeg: Double = 0.0,
    val timestampMs: Long = 0L
)

data class CompassCalibration(
    val azOffsetDeg: Double = 0.0,
    val altOffsetDeg: Double = 0.0,
    val rollOffsetDeg: Double = 0.0,
    val sampleCount: Int = 0
)

/**
 * Maintains a running robust median compass/pointing offset (azimuth, altitude, roll) per device
 * derived from completed server plate-solves compared against the raw sensor telemetry.
 */
class CompassCalibrationStore(context: Context) {

    private val prefs = context.getSharedPreferences("astro_compass_cal", Context.MODE_PRIVATE)
    private val keySamples = "samples_v1"
    private val maxSamples = 25

    private val lock = Any()
    private val samples = mutableListOf<CompassCalibrationSample>()

    private val _calibration = MutableStateFlow(CompassCalibration())
    val calibration: StateFlow<CompassCalibration> = _calibration.asStateFlow()

    init {
        load()
    }

    /**
     * Records a calibration measurement from a plate-solved capture.
     * Returns true if a valid new sample was incorporated.
     */
    fun recordFromPlateSolve(
        captureId: String,
        solvedRaDeg: Double,
        solvedDecDeg: Double,
        solvedRotationDeg: Double?,
        telemetry: AstroTelemetryPayload
    ): Boolean {
        val loc = telemetry.location
        val hasGps = loc.gpsFix ?: (loc.latitude != 0.0 || loc.longitude != 0.0)
        if (!hasGps) return false

        val epochMs = runCatching { Instant.parse(telemetry.timestampUtc).toEpochMilli() }.getOrNull()
            ?: return false

        val (solvedAlt, solvedAz) = AstronomyMath.raDecToAltAz(
            raDeg = solvedRaDeg,
            decDeg = solvedDecDeg,
            latDeg = loc.latitude,
            lonDeg = loc.longitude,
            epochMs = epochMs
        )
        // Near zenith (>82°), azimuth is ill-conditioned for compass calibration
        if (solvedAlt > 82.0 || solvedAlt < -5.0) return false

        val prevAzOffset = telemetry.pointing.compassOffsetAppliedDeg ?: 0.0
        val prevAltOffset = telemetry.pointing.altitudeOffsetAppliedDeg ?: 0.0
        val prevRollOffset = telemetry.pointing.rollOffsetAppliedDeg ?: 0.0

        val rawAz = AstronomyMath.wrap360(telemetry.pointing.azimuthTrueDeg - prevAzOffset)
        val rawAlt = telemetry.pointing.altitudeDeg - prevAltOffset

        val deltaAz = AstronomyMath.wrapSigned180(solvedAz - rawAz)
        val deltaAlt = solvedAlt - rawAlt

        // Reject wildly corrupted readings (e.g. phone moved during exposure or wrong GPS/clock)
        if (abs(deltaAz) > 60.0 || abs(deltaAlt) > 30.0) return false

        val deltaRoll = if (solvedRotationDeg != null && solvedRotationDeg.isFinite()) {
            val rawRoll = AstronomyMath.wrapSigned180(telemetry.pointing.rollDeg - prevRollOffset)
            val d = AstronomyMath.wrapSigned180(solvedRotationDeg - rawRoll)
            if (abs(d) <= 45.0) d else 0.0
        } else {
            0.0
        }

        val sample = CompassCalibrationSample(
            captureId = captureId,
            azOffsetDeg = deltaAz,
            altOffsetDeg = deltaAlt,
            rollOffsetDeg = deltaRoll,
            timestampMs = System.currentTimeMillis()
        )

        synchronized(lock) {
            samples.removeAll { it.captureId == captureId }
            samples.add(sample)
            while (samples.size > maxSamples) {
                samples.removeAt(0)
            }
            saveLocked()
            recomputeLocked()
        }
        return true
    }

    fun reset() {
        synchronized(lock) {
            samples.clear()
            prefs.edit().remove(keySamples).apply()
            _calibration.value = CompassCalibration()
        }
    }

    private fun load() {
        synchronized(lock) {
            val raw = prefs.getString(keySamples, null)
            if (!raw.isNullOrBlank()) {
                runCatching {
                    val decoded = TelemetryJson.reader.decodeFromString<List<CompassCalibrationSample>>(raw)
                    samples.clear()
                    samples.addAll(decoded.takeLast(maxSamples))
                }
            }
            recomputeLocked()
        }
    }

    private fun saveLocked() {
        runCatching {
            val encoded = TelemetryJson.writer.encodeToString(samples.toList())
            prefs.edit().putString(keySamples, encoded).apply()
        }
    }

    private fun recomputeLocked() {
        if (samples.isEmpty()) {
            _calibration.value = CompassCalibration()
            return
        }
        val azMed = AstronomyMath.circularMedianSignedDeg(samples.map { it.azOffsetDeg })
            .coerceIn(-45.0, 45.0)
        val altMed = AstronomyMath.median(samples.map { it.altOffsetDeg })
            .coerceIn(-25.0, 25.0)
        val rollSamples = samples.map { it.rollOffsetDeg }.filter { it != 0.0 }
        val rollMed = if (rollSamples.isNotEmpty()) {
            AstronomyMath.circularMedianSignedDeg(rollSamples).coerceIn(-45.0, 45.0)
        } else {
            0.0
        }
        _calibration.value = CompassCalibration(
            azOffsetDeg = azMed,
            altOffsetDeg = altMed,
            rollOffsetDeg = rollMed,
            sampleCount = samples.size
        )
    }
}
