package com.astrostacker.data.model

import android.util.Size
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

enum class StretchMode(val nativeCode: Int, val label: String, val description: String) {
    AUTO(0, "Auto", "Detecta automaticamente: usa Natural para cenas claras (crepúsculo/paisagem) e Astro para céu escuro."),
    ASTRO_SOFT(1, "Astro", "Fundo escuro limpo, cores reais das estrelas (Lupton) e ruído controlado."),
    ASTRO_DEEP(2, "Profundo", "Puxa mais nebulosas e Via Láctea com contraste maior (ruído levemente maior)."),
    NATURAL(3, "Natural", "Curva fotográfica fiel sem esticar o fundo — ideal para crepúsculo ou paisagem noturna.");

    companion object {
        fun fromCode(code: Int): StretchMode =
            entries.firstOrNull { it.nativeCode == code } ?: AUTO
    }
}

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
    val whiteLevel: Float,
    val manualSensorSupported: Boolean = false,
    val maxAnalogIso: Int = 1600,
    val maxFrameDurationNs: Long = 30_000_000_000L,
    val sensorOrientation: Int = 90,
    val postRawBoostRange: IntRange? = null,
    val supportsOisOff: Boolean = false,
    val supportsHotPixelHighQuality: Boolean = false,
    val supportsHotPixelFast: Boolean = false,
    val supportsLensShadingMap: Boolean = false,
    val lowestFpsRange: IntRange? = null,
    val daylightWbGains: FloatArray = floatArrayOf(1f, 1f, 1f),
    val cameraToLinearSrgbMatrix: FloatArray = floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f
    ),
    val hasColorCalibration: Boolean = false,
    val pixelArrayWidth: Int = 0,
    val pixelArrayHeight: Int = 0,
    /** True when SENSOR_TIMESTAMP shares the SystemClock.elapsedRealtimeNanos() time base. */
    val timestampRealtime: Boolean = false
) {
    val isFullyCompatible: Boolean get() = isRawSupported && (hardwareLevelSupported || manualSensorSupported)

    val minExposureSeconds: Float get() = (exposureRangeNs.first / 1_000_000_000.0).toFloat()
    val maxExposureSeconds: Float get() = (exposureRangeNs.last / 1_000_000_000.0).toFloat()

    /** Physical pixel pitch in micrometres (sensor width / pixel array width). */
    val pixelPitchUm: Double
        get() {
            val px = if (pixelArrayWidth > 0) pixelArrayWidth else rawSize.width
            return if (px > 0 && sensorWidthMm > 0f) sensorWidthMm * 1000.0 / px else 1.0
        }

    /** 35 mm-equivalent focal length (diagonal crop factor). */
    fun focalLength35mm(focalMm: Double = focalLengthMm.toDouble()): Double {
        val diag = kotlin.math.hypot(sensorWidthMm.toDouble(), sensorHeightMm.toDouble())
        return if (diag > 0.1) focalMm * 43.2666 / diag else focalMm
    }
}

data class CaptureSettings(
    val exposureSeconds: Float = 1.0f,
    val iso: Int = 400,
    val focusDistance: Float = 0.0f, // 0.0f = infinity
    val frameCount: Int = 10,
    val countdownSeconds: Int = 3,
    val sigmaKappa: Float = 2.5f,
    val focusAssistZoom: Float = 1.0f,
    val previewAutoExposure: Boolean = false,
    val stretchMode: StretchMode = StretchMode.AUTO,
    val allowExtendedExposure: Boolean = false
) {
    val totalEstimatedSeconds: Float
        get() = countdownSeconds + (exposureSeconds * frameCount)
}

data class LiveCameraFeedback(
    val actualExposureNs: Long = 0L,
    val actualIso: Int = 0,
    val actualFocusDistance: Float = 0f,
    val hasDynamicBlackLevel: Boolean = false,
    val hasLensShadingMap: Boolean = false
)

enum class IntervalometerPhase {
    IDLE,
    COUNTDOWN,
    WAITING_GPS,
    CAPTURING,
    STACKING,
    COMPLETED,
    ERROR;

    /** Phases during which the camera/session must stay alive (tab switching blocked). */
    val isBusy: Boolean
        get() = this == COUNTDOWN || this == WAITING_GPS || this == CAPTURING || this == STACKING
}

data class IntervalometerState(
    val phase: IntervalometerPhase = IntervalometerPhase.IDLE,
    val countdownRemainingSec: Int = 0,
    val currentFrame: Int = 0,
    val totalFrames: Int = 0,
    val stackingStage: String = "",
    val stackingProgress: Float = 0f,
    val statusDetail: String = "",
    val estimatedRemainingSec: Float = 0f,
    val isDarkSession: Boolean = false,
    val goodFrames: Int = 0,
    val failedFrames: Int = 0,
    val warning: String? = null
)

data class LivePointingState(
    val azimuthMagneticDeg: Double = 0.0,
    val azimuthTrueDeg: Double = 0.0,
    val altitudeDeg: Double = 0.0,
    val rollDeg: Double = 0.0,
    val sensorAccuracy: Int = 0,
    val magnetometerAccuracy: Int = -1,
    val headingAccuracyDeg: Double? = null,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val altitudeM: Double = 0.0,
    val hasGpsFix: Boolean = false,
    val gpsAccuracyM: Double? = null,
    /** Wall-clock time (ms) at which the current fix was produced. */
    val gpsFixTimeMs: Long = 0L,
    val gpsFixElapsedNanos: Long = 0L,
    val waitingForGps: Boolean = false,
    /** Device axes in world ENU coordinates (row-major rotation matrix, device -> world). */
    val rotationMatrix: FloatArray? = null,
    /** RMS angular rate (rad/s) of the gyroscope over the last ~2 s. */
    val gyroRmsRadPerSec: Double = 0.0,
    val compassOffsetAzDeg: Double = 0.0,
    val compassOffsetAltDeg: Double = 0.0,
    val compassOffsetRollDeg: Double = 0.0,
    val magneticDeclinationDeg: Double = 0.0
) {
    val isSteady: Boolean get() = gyroRmsRadPerSec < 0.02
    val needsCompassCalibration: Boolean
        get() = magnetometerAccuracy in 0..1 || (headingAccuracyDeg ?: 0.0) > 20.0
}

enum class SyncStatus {
    LOCAL_ONLY,
    QUEUED,
    UPLOADING,
    /** Accepted by the server (HTTP 202); plate-solve still running. */
    UPLOADED,
    /** Server reported COMPLETED. */
    SOLVED,
    /** Server reported FAILED (solve failed). */
    SOLVE_FAILED,
    /** Upload failed (will retry automatically if queued). */
    FAILED,
    /** Needs user action (certificate changed / HTTP consent). */
    BLOCKED
}

/** Subset of the server capture DTO used for status polling (contract §3 + §7). */
data class ServerCaptureInfo(
    val status: String? = null,
    val solvedRaDeg: Double? = null,
    val solvedDecDeg: Double? = null,
    val solvedRotationDeg: Double? = null,
    val solvedFovHorizontalDeg: Double? = null,
    val solvedFovVerticalDeg: Double? = null,
    val rmsErrorArcsec: Double? = null,
    val matchedStars: Int? = null,
    val limitingMag: Double? = null,
    val skyBrightnessMagArcsec2: Double? = null,
    val photometricZeroPoint: Double? = null,
    val fwhmArcsec: Double? = null,
    val elongation: Double? = null,
    val qualityScore: Double? = null,
    val detectedStars: Int? = null,
    val errorMessage: String? = null
)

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
    val galleryUri: String? = null,
    val stretchMode: StretchMode = StretchMode.AUTO,
    val previewVersion: Long = 0L,
    val serverCaptureId: String? = null,
    val serverInfo: ServerCaptureInfo? = null,
    val qualityWarning: String? = null,
    val calibrationApplied: Boolean = false
)

/** A session whose RAW frames are on disk but which has not been (successfully) stacked. */
data class IncompleteSessionInfo(
    val captureId: String,
    val sessionDirPath: String,
    val frameCount: Int,
    val reason: String
)

data class SyncConfig(
    val serverHost: String = "192.168.1.100",
    val serverPort: Int = 5000
) {
    private val rawTrimmed: String
        get() = serverHost.trim()

    val explicitScheme: String?
        get() = when {
            rawTrimmed.startsWith("https://", ignoreCase = true) -> "https"
            rawTrimmed.startsWith("http://", ignoreCase = true) -> "http"
            else -> null
        }

    private val formattedHostPort: String
        get() {
            val withoutScheme = when {
                rawTrimmed.startsWith("https://", ignoreCase = true) -> rawTrimmed.substring(8)
                rawTrimmed.startsWith("http://", ignoreCase = true) -> rawTrimmed.substring(7)
                else -> rawTrimmed
            }.trimEnd('/')
            val formattedHost = if (withoutScheme.contains(':') && !withoutScheme.startsWith('[')) {
                "[$withoutScheme]"
            } else {
                withoutScheme
            }
            return "$formattedHost:$serverPort"
        }

    val baseUrl: String
        get() {
            val scheme = explicitScheme ?: "https"
            return "$scheme://$formattedHostPort/"
        }

    val fallbackHttpBaseUrl: String?
        get() = if (explicitScheme == null) "http://$formattedHostPort/" else null

    /** Key used for TOFU pins and per-host HTTP consent ("host:port"). */
    val hostKey: String
        get() = formattedHostPort.lowercase()

    val httpBaseUrl: String
        get() = "http://$formattedHostPort/"
}

data class ConnectionTestResult(
    val isTesting: Boolean = false,
    val isReachable: Boolean? = null,
    val message: String = ""
)

object CameraStops {
    private val STANDARD_EXPOSURES_SEC = listOf(
        1f / 2000f, 1f / 1000f, 1f / 500f, 1f / 250f, 1f / 125f, 1f / 60f,
        1f / 30f, 1f / 15f, 1f / 8f, 1f / 4f, 0.5f,
        1f, 2f, 3f, 4f, 6f, 8f, 10f, 12f, 15f, 20f, 25f, 30f
    )

    private val STANDARD_ISOS = listOf(
        25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400,
        500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200,
        4000, 5000, 6400, 8000, 10000, 12800
    )

    fun buildExposureStops(rangeNs: LongRange, allowExtended: Boolean = false): List<Float> {
        val minSec = (rangeNs.first / 1_000_000_000.0).toFloat().coerceAtLeast(1f / 4000f)
        val rawMaxSec = (rangeNs.last / 1_000_000_000.0).toFloat().coerceAtMost(30f).coerceAtLeast(minSec)
        val maxSec = if (allowExtended) maxOf(rawMaxSec, 10f) else rawMaxSec
        val filtered = STANDARD_EXPOSURES_SEC.filter { it >= minSec * 0.99f && it <= maxSec * 1.01f }.toMutableList()
        if (filtered.isEmpty() || abs(filtered.first() - minSec) / minSec > 0.15f) {
            filtered.add(0, minSec)
        }
        if (abs(filtered.last() - maxSec) / maxSec > 0.15f) {
            filtered.add(maxSec)
        }
        return filtered.distinctBy { (it * 10000f).roundToInt() }.sorted()
    }

    fun buildIsoStops(isoRange: IntRange): List<Int> {
        val minIso = isoRange.first
        val maxIso = isoRange.last.coerceAtLeast(minIso)
        val filtered = STANDARD_ISOS.filter { it in minIso..maxIso }.toMutableList()
        if (filtered.isEmpty() || filtered.first() > minIso) {
            filtered.add(0, minIso)
        }
        if (filtered.last() < maxIso) {
            filtered.add(maxIso)
        }
        return filtered.distinct().sorted()
    }

    fun nearestIndex(stops: List<Float>, value: Float): Int {
        if (stops.isEmpty()) return 0
        var bestIdx = 0
        var bestDiff = Float.MAX_VALUE
        val targetLog = kotlin.math.ln(value.coerceAtLeast(1e-5f))
        for (i in stops.indices) {
            val d = abs(kotlin.math.ln(stops[i].coerceAtLeast(1e-5f)) - targetLog)
            if (d < bestDiff) {
                bestDiff = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    fun nearestIsoIndex(stops: List<Int>, value: Int): Int {
        if (stops.isEmpty()) return 0
        var bestIdx = 0
        var bestDiff = Int.MAX_VALUE
        for (i in stops.indices) {
            val d = abs(stops[i] - value)
            if (d < bestDiff) {
                bestDiff = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    fun formatExposure(seconds: Float): String {
        if (seconds <= 0f) return "—"
        return when {
            seconds < 0.45f -> {
                val denom = (1f / seconds).roundToInt().coerceAtLeast(2)
                "1/${denom}s"
            }
            seconds < 1.0f -> String.format(Locale.US, "%.1fs", seconds)
            abs(seconds - seconds.roundToInt()) < 0.05f -> "${seconds.roundToInt()}s"
            else -> String.format(Locale.US, "%.1fs", seconds)
        }
    }
}
