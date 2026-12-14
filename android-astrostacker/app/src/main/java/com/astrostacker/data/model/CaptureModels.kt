package com.astrostacker.data.model

import android.util.Size
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

enum class StretchMode(val nativeCode: Int, val label: String, val description: String) {
    AUTO(0, "Auto", "Detecta automaticamente: usa Natural para Lua/cenas claras e Astro para céu escuro."),
    ASTRO_SOFT(1, "Astro", "Fundo escuro limpo, cores reais das estrelas (Lupton) e ruído controlado."),
    ASTRO_DEEP(2, "Profundo", "Puxa mais nebulosas e Via Láctea com contraste maior (ruído levemente maior)."),
    NATURAL(3, "Natural", "Curva fotográfica fiel sem esticar o fundo — ideal para Lua, crepúsculo ou paisagem.");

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
    val hasColorCalibration: Boolean = false
) {
    val isFullyCompatible: Boolean get() = isRawSupported && (hardwareLevelSupported || manualSensorSupported)

    val minExposureSeconds: Float get() = (exposureRangeNs.first / 1_000_000_000.0).toFloat()
    val maxExposureSeconds: Float get() = (exposureRangeNs.last / 1_000_000_000.0).toFloat()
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
    val galleryUri: String? = null,
    val stretchMode: StretchMode = StretchMode.AUTO,
    val previewVersion: Long = 0L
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
