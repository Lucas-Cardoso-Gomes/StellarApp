package com.astrostacker.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class DeviceInfo(
    @SerialName("manufacturer") val manufacturer: String,
    @SerialName("model") val model: String
)

@Serializable
data class LocationTelemetry(
    @SerialName("latitude") val latitude: Double,
    @SerialName("longitude") val longitude: Double,
    @SerialName("altitude_m") val altitudeM: Double
)

@Serializable
data class PointingTelemetry(
    @SerialName("azimuth_true_deg") val azimuthTrueDeg: Double,
    @SerialName("altitude_deg") val altitudeDeg: Double,
    @SerialName("roll_deg") val rollDeg: Double,
    @SerialName("sensor_accuracy") val sensorAccuracy: Int
)

@Serializable
data class OpticsTelemetry(
    @SerialName("focal_length_mm") val focalLengthMm: Double,
    @SerialName("sensor_width_mm") val sensorWidthMm: Double,
    @SerialName("sensor_height_mm") val sensorHeightMm: Double,
    @SerialName("fov_horizontal_deg") val fovHorizontalDeg: Double,
    @SerialName("fov_vertical_deg") val fovVerticalDeg: Double,
    @SerialName("aperture") val aperture: Double
)

@Serializable
data class StackInfoTelemetry(
    @SerialName("frame_count") val frameCount: Int,
    @SerialName("single_exposure_sec") val singleExposureSec: Double,
    @SerialName("total_integration_sec") val totalIntegrationSec: Double,
    @SerialName("iso") val iso: Int,
    @SerialName("sigma_kappa") val sigmaKappa: Double
)

@Serializable
data class AstroTelemetryPayload(
    @SerialName("capture_id") val captureId: String,
    @SerialName("timestamp_utc") val timestampUtc: String,
    @SerialName("device") val device: DeviceInfo,
    @SerialName("location") val location: LocationTelemetry,
    @SerialName("pointing") val pointing: PointingTelemetry,
    @SerialName("optics") val optics: OpticsTelemetry,
    @SerialName("stack_info") val stackInfo: StackInfoTelemetry
)
