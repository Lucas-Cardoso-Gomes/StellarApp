package com.astrostacker.data.model

import android.util.Size

data class CameraCapabilitiesInfo(
    val cameraId: String,
    val isRawSupported: Boolean,
    val hardwareLevelSupported: Boolean,
    val hardwareLevelLabel: String,
    val rawSize: Size,
    val previewSize: Size,
    val exposureRangeNs: LongRange,
    val isoRange: IntRange,
    val minFocusDistance: Float,
    val focalLengthMm: Float,
    val aperture: Float,
    val sensorWidthMm: Float,
    val sensorHeightMm: Float,
    val cfaPattern: Int,
    val blackLevel: FloatArray,
    val whiteLevel: Float
) {
    val isFullyCompatible: Boolean get() = isRawSupported && hardwareLevelSupported
}

data class CaptureSettings(
    val exposureSeconds: Float = 8.0f,
    val iso: Int = 1600,
    val focusDistance: Float = 0.0f, // 0.0f = infinity
    val frameCount: Int = 20,
    val countdownSeconds: Int = 3,
    val sigmaKappa: Float = 2.5f,
    val focusAssistZoom: Float = 1.0f
) {
    val totalEstimatedSeconds: Float
        get() = countdownSeconds + (exposureSeconds * frameCount)
}

enum class IntervalometerPhase {
    IDLE,
    COUNTDOWN,
    CAPTURING,
    STACKING,
    COMPLETED,
    ERROR
}

data class IntervalometerState(
    val phase: IntervalometerPhase = IntervalometerPhase.IDLE,
    val countdownRemainingSec: Int = 0,
    val currentFrame: Int = 0,
    val totalFrames: Int = 0,
    val stackingStage: String = "",
    val stackingProgress: Float = 0f,
    val statusDetail: String = "",
    val estimatedRemainingSec: Float = 0f
)

data class LivePointingState(
    val azimuthMagneticDeg: Double = 0.0,
    val azimuthTrueDeg: Double = 0.0,
    val altitudeDeg: Double = 0.0,
    val rollDeg: Double = 0.0,
    val sensorAccuracy: Int = 0,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val altitudeM: Double = 0.0,
    val hasGpsFix: Boolean = false
)

enum class SyncStatus {
    LOCAL_ONLY,
    UPLOADING,
    UPLOADED,
    FAILED
}

data class CaptureSessionRecord(
    val captureId: String,
    val sessionDirPath: String,
    val tiffPath: String,
    val previewJpgPath: String,
    val telemetryJsonPath: String,
    val telemetry: AstroTelemetryPayload,
    val alignedFrames: Int,
    val skippedFrames: Int,
    val syncStatus: SyncStatus = SyncStatus.LOCAL_ONLY,
    val syncMessage: String? = null,
    val exportedDocumentsPath: String? = null,
    val galleryUri: String? = null
)

data class SyncConfig(
    val serverHost: String = "192.168.1.100",
    val serverPort: Int = 5000
) {
    val baseUrl: String
        get() {
            val cleaned = serverHost.trim()
                .removePrefix("http://")
                .removePrefix("https://")
                .trimEnd('/')
            val formattedHost = if (cleaned.contains(':') && !cleaned.startsWith('[')) {
                "[$cleaned]"
            } else {
                cleaned
            }
            return "http://$formattedHost:$serverPort/"
        }
}

data class ConnectionTestResult(
    val isTesting: Boolean = false,
    val isReachable: Boolean? = null,
    val message: String = ""
)
