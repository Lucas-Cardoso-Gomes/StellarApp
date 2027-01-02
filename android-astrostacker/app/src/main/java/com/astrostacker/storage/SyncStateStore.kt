package com.astrostacker.storage

import android.content.Context
import android.os.StatFs
import com.astrostacker.data.model.ServerCaptureInfo
import com.astrostacker.data.model.SyncStatus
import com.astrostacker.data.model.TelemetryJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File

@Serializable
data class PersistedServerInfo(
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
) {
    fun toModel(): ServerCaptureInfo = ServerCaptureInfo(
        status = status,
        solvedRaDeg = solvedRaDeg,
        solvedDecDeg = solvedDecDeg,
        solvedRotationDeg = solvedRotationDeg,
        solvedFovHorizontalDeg = solvedFovHorizontalDeg,
        solvedFovVerticalDeg = solvedFovVerticalDeg,
        rmsErrorArcsec = rmsErrorArcsec,
        matchedStars = matchedStars,
        limitingMag = limitingMag,
        skyBrightnessMagArcsec2 = skyBrightnessMagArcsec2,
        photometricZeroPoint = photometricZeroPoint,
        fwhmArcsec = fwhmArcsec,
        elongation = elongation,
        qualityScore = qualityScore,
        detectedStars = detectedStars,
        errorMessage = errorMessage
    )

    companion object {
        fun fromModel(info: ServerCaptureInfo): PersistedServerInfo = PersistedServerInfo(
            status = info.status,
            solvedRaDeg = info.solvedRaDeg,
            solvedDecDeg = info.solvedDecDeg,
            solvedRotationDeg = info.solvedRotationDeg,
            solvedFovHorizontalDeg = info.solvedFovHorizontalDeg,
            solvedFovVerticalDeg = info.solvedFovVerticalDeg,
            rmsErrorArcsec = info.rmsErrorArcsec,
            matchedStars = info.matchedStars,
            limitingMag = info.limitingMag,
            skyBrightnessMagArcsec2 = info.skyBrightnessMagArcsec2,
            photometricZeroPoint = info.photometricZeroPoint,
            fwhmArcsec = info.fwhmArcsec,
            elongation = info.elongation,
            qualityScore = info.qualityScore,
            detectedStars = info.detectedStars,
            errorMessage = info.errorMessage
        )
    }
}

@Serializable
data class PersistedSyncState(
    val status: String = SyncStatus.LOCAL_ONLY.name,
    val captureId: String? = null,
    val server: String? = null,
    val lastError: String? = null,
    val updatedAtMs: Long = 0L,
    val serverInfo: PersistedServerInfo? = null,
    val calibrationApplied: Boolean = false
) {
    fun syncStatusEnum(): SyncStatus =
        runCatching { SyncStatus.valueOf(status) }.getOrDefault(SyncStatus.LOCAL_ONLY)
}

/**
 * Persists per-session sync state (`sync.json`) so restarts never re-upload already-accepted
 * sessions and preserve server plate-solve results / quality metrics.
 */
object SyncStateStore {
    private const val FILE_NAME = "sync.json"

    fun read(sessionDir: File): PersistedSyncState? {
        val file = File(sessionDir, FILE_NAME)
        if (!file.exists()) return null
        return runCatching {
            TelemetryJson.reader.decodeFromString<PersistedSyncState>(file.readText())
        }.getOrNull()
    }

    fun write(sessionDir: File, state: PersistedSyncState) {
        runCatching {
            if (!sessionDir.exists()) sessionDir.mkdirs()
            val file = File(sessionDir, FILE_NAME)
            val tmp = File(sessionDir, "$FILE_NAME.tmp")
            tmp.writeText(TelemetryJson.writer.encodeToString(state.copy(updatedAtMs = System.currentTimeMillis())))
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }
}

data class DiskSpaceEstimate(
    val availableBytes: Long,
    val rawBytes: Long,
    val tempBytes: Long,
    val outputBytes: Long,
    val minimumRequiredBytes: Long,
    val hasEnoughToStart: Boolean,
    val willUseZeroTempMode: Boolean,
    val warningMessage: String? = null
)

data class StorageUsageBreakdown(
    val availableBytes: Long,
    val sessionsBytes: Long,
    val solvedSessionsBytes: Long,
    val solvedSessionsCount: Int,
    val darksBytes: Long,
    val flatsBytes: Long,
    val incompleteRawBytes: Long
) {
    val totalAppBytes: Long get() = sessionsBytes + darksBytes + flatsBytes
}

object DiskSpaceChecker {
    private const val SAFETY_HEADROOM_BYTES = 150L * 1024L * 1024L
    private const val MAX_STRIP_TEMP_BYTES = 1200L * 1024L * 1024L
    private const val PER_FRAME_RESERVE_BYTES = 32L * 1024L * 1024L

    fun availableBytes(context: Context): Long = runCatching {
        StatFs(context.filesDir.absolutePath).availableBytes
    }.getOrDefault(Long.MAX_VALUE / 2)

    fun hasSpaceForNextFrame(
        context: Context,
        width: Int,
        height: Int,
        reserveBytes: Long = PER_FRAME_RESERVE_BYTES
    ): Pair<Boolean, Long> {
        val avail = availableBytes(context)
        val frameBytes = width.toLong().coerceAtLeast(1L) * height.toLong().coerceAtLeast(1L) * 2L
        return (avail >= frameBytes + reserveBytes) to avail
    }

    private fun dirSizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) total += f.length()
        }
        return total
    }

    fun computeUsageBreakdown(
        context: Context,
        solvedCaptureIds: Set<String>,
        incompleteCaptureIds: Set<String>
    ): StorageUsageBreakdown {
        val filesDir = context.filesDir
        val avail = availableBytes(context)
        val sessionsRoot = File(filesDir, "sessions")
        var sessionsBytes = 0L
        var solvedBytes = 0L
        var solvedCount = 0
        var incompleteBytes = 0L

        sessionsRoot.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            val size = dirSizeBytes(dir)
            sessionsBytes += size
            if (dir.name in solvedCaptureIds) {
                solvedBytes += size
                solvedCount++
            }
            if (dir.name in incompleteCaptureIds) {
                incompleteBytes += size
            }
        }

        val darksBytes = dirSizeBytes(File(filesDir, "darks"))
        val flatsBytes = dirSizeBytes(File(filesDir, "flats"))

        return StorageUsageBreakdown(
            availableBytes = avail,
            sessionsBytes = sessionsBytes,
            solvedSessionsBytes = solvedBytes,
            solvedSessionsCount = solvedCount,
            darksBytes = darksBytes,
            flatsBytes = flatsBytes,
            incompleteRawBytes = incompleteBytes
        )
    }

    fun estimateForSession(
        context: Context,
        frameCount: Int,
        width: Int,
        height: Int
    ): DiskSpaceEstimate {
        val avail = availableBytes(context)

        val px = width.toLong().coerceAtLeast(1L) * height.toLong().coerceAtLeast(1L)
        val rawBytes = frameCount.toLong() * px * 2L
        val outputBytes = px * 7L // 16-bit TIFF (6B/px) + JPEG preview + telemetry
        val stripTempBytes = if (frameCount > 1) frameCount.toLong() * px * 6L else 0L
        val zeroTemp = stripTempBytes > MAX_STRIP_TEMP_BYTES || stripTempBytes > avail / 2
        val effectiveTemp = if (zeroTemp) 0L else stripTempBytes
        val minReq = rawBytes + outputBytes + SAFETY_HEADROOM_BYTES
        val ok = avail >= minReq

        val warning = when {
            !ok -> "Espaço livre insuficiente: ${formatMb(avail)} disponíveis, necessários pelo menos ${formatMb(minReq)} para $frameCount frames RAW."
            zeroTemp && frameCount > 1 -> "Modo econômico de disco ativo (empilhamento 2-passos sem temporários; ${formatMb(avail)} livres)."
            avail < rawBytes + effectiveTemp + SAFETY_HEADROOM_BYTES * 2 ->
                "Espaço livre moderado (${formatMb(avail)}). Recomendado liberar espaço após empilhar."
            else -> null
        }

        return DiskSpaceEstimate(
            availableBytes = avail,
            rawBytes = rawBytes,
            tempBytes = effectiveTemp,
            outputBytes = outputBytes,
            minimumRequiredBytes = minReq,
            hasEnoughToStart = ok,
            willUseZeroTempMode = zeroTemp,
            warningMessage = warning
        )
    }

    fun formatMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(java.util.Locale.US, "%.1f GB", mb / 1024.0)
        } else {
            String.format(java.util.Locale.US, "%.0f MB", mb)
        }
    }
}
