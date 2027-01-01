package com.astrostacker.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * telemetry.json contract (Android -> Observatório). All fields added in v2 are optional and
 * nullable so old telemetry files still decode and the server keeps backward compatibility.
 * Nulls are NEVER written (see [TelemetryJson]) because the backend parses numbers with
 * JsonElement.GetDouble() which throws on JSON null.
 */
object TelemetryJson {
    val writer: Json = Json {
        prettyPrint = true
        encodeDefaults = true
        explicitNulls = false
    }
    val reader: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
    }
}

@Serializable
data class DeviceInfo(
    @SerialName("manufacturer") val manufacturer: String,
    @SerialName("model") val model: String,
    @SerialName("sensor_orientation_deg") val sensorOrientationDeg: Int? = null,
    @SerialName("camera_id") val cameraId: String? = null
)

@Serializable
data class LocationTelemetry(
    @SerialName("latitude") val latitude: Double = 0.0,
    @SerialName("longitude") val longitude: Double = 0.0,
    @SerialName("altitude_m") val altitudeM: Double = 0.0,
    @SerialName("accuracy_m") val accuracyM: Double? = null,
    @SerialName("gps_fix") val gpsFix: Boolean? = null,
    @SerialName("fix_age_sec") val fixAgeSec: Double? = null
)

@Serializable
data class PointingTelemetry(
    @SerialName("azimuth_true_deg") val azimuthTrueDeg: Double = 0.0,
    @SerialName("altitude_deg") val altitudeDeg: Double = 0.0,
    @SerialName("roll_deg") val rollDeg: Double = 0.0,
    /** Legacy field (kept for old servers): now holds the WORST accuracy seen during sampling. */
    @SerialName("sensor_accuracy") val sensorAccuracy: Int = 0,
    @SerialName("azimuth_std_deg") val azimuthStdDeg: Double? = null,
    @SerialName("altitude_std_deg") val altitudeStdDeg: Double? = null,
    @SerialName("sensor_accuracy_worst") val sensorAccuracyWorst: Int? = null,
    @SerialName("magnetometer_accuracy_worst") val magnetometerAccuracyWorst: Int? = null,
    @SerialName("heading_accuracy_deg") val headingAccuracyDeg: Double? = null,
    @SerialName("compass_offset_applied_deg") val compassOffsetAppliedDeg: Double? = null,
    @SerialName("altitude_offset_applied_deg") val altitudeOffsetAppliedDeg: Double? = null,
    @SerialName("roll_offset_applied_deg") val rollOffsetAppliedDeg: Double? = null,
    @SerialName("magnetic_declination_deg") val magneticDeclinationDeg: Double? = null,
    @SerialName("sample_count") val sampleCount: Int? = null
)

@Serializable
data class ImageTelemetry(
    @SerialName("width") val width: Int,
    @SerialName("height") val height: Int
)

@Serializable
data class OpticsTelemetry(
    @SerialName("focal_length_mm") val focalLengthMm: Double = 0.0,
    @SerialName("sensor_width_mm") val sensorWidthMm: Double = 0.0,
    @SerialName("sensor_height_mm") val sensorHeightMm: Double = 0.0,
    @SerialName("fov_horizontal_deg") val fovHorizontalDeg: Double = 0.0,
    @SerialName("fov_vertical_deg") val fovVerticalDeg: Double = 0.0,
    @SerialName("aperture") val aperture: Double = 0.0,
    @SerialName("focal_length_35mm_equiv") val focalLength35mmEquiv: Double? = null,
    @SerialName("pixel_pitch_um") val pixelPitchUm: Double? = null
)

@Serializable
data class StackInfoTelemetry(
    @SerialName("frame_count") val frameCount: Int = 0,
    @SerialName("single_exposure_sec") val singleExposureSec: Double = 0.0,
    @SerialName("total_integration_sec") val totalIntegrationSec: Double = 0.0,
    @SerialName("iso") val iso: Int = 0,
    @SerialName("sigma_kappa") val sigmaKappa: Double = 2.5,
    @SerialName("frames_requested") val framesRequested: Int? = null,
    @SerialName("frames_aligned") val framesAligned: Int? = null,
    @SerialName("frames_skipped") val framesSkipped: Int? = null,
    @SerialName("frames_failed_capture") val framesFailedCapture: Int? = null,
    @SerialName("star_count") val starCount: Int? = null,
    @SerialName("fwhm_px") val fwhmPx: Double? = null,
    @SerialName("exposure_start_utc") val exposureStartUtc: String? = null,
    @SerialName("exposure_end_utc") val exposureEndUtc: String? = null,
    @SerialName("dark_subtracted") val darkSubtracted: Boolean? = null,
    @SerialName("flat_applied") val flatApplied: Boolean? = null,
    @SerialName("stack_mode") val stackMode: String? = null
)

@Serializable
data class AstroTelemetryPayload(
    @SerialName("capture_id") val captureId: String,
    /** Mid-exposure instant of the reference (alignment) frame, ISO-8601 UTC. */
    @SerialName("timestamp_utc") val timestampUtc: String,
    @SerialName("device") val device: DeviceInfo,
    @SerialName("location") val location: LocationTelemetry,
    @SerialName("pointing") val pointing: PointingTelemetry,
    @SerialName("optics") val optics: OpticsTelemetry,
    @SerialName("stack_info") val stackInfo: StackInfoTelemetry,
    @SerialName("image") val image: ImageTelemetry? = null,
    @SerialName("app_version") val appVersion: String? = null
)
