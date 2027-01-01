package com.astrostacker.storage

import android.content.Context
import com.astrostacker.data.model.TelemetryJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

@Serializable
data class MasterFlatMeta(
    val key: String,
    val cameraId: String,
    val width: Int,
    val height: Int,
    val frameCount: Int,
    val exposureNs: Long,
    val iso: Int,
    val focusDistance: Float = 0f,
    val centerMedianNorm: Float = 0.5f,
    val cornerToCenterRatio: Float = 1.0f,
    val maxGain: Float = 1.0f,
    val createdUtc: String,
    val flatFileName: String
)

data class MasterFlatRecord(
    val meta: MasterFlatMeta,
    val flatFilePath: String
)

/**
 * Manages a local library of pre-normalized Master Flat gain maps (CV_16UC1, gain = val / 8192)
 * keyed by optical train (cameraId, width, height) under filesDir/flats/.
 * Unlike Darks, a single Master Flat per lens works across all exposure times and ISOs.
 */
class FlatLibraryManager(context: Context) {

    private val flatsDir = File(context.filesDir, "flats").apply { mkdirs() }

    fun buildKey(cameraId: String, width: Int, height: Int): String {
        val safeCam = cameraId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return "cam${safeCam}_${width}x${height}"
    }

    fun targetFlatFile(key: String): File = File(flatsDir, "master_flat_$key.flat16")
    private fun targetMetaFile(key: String): File = File(flatsDir, "master_flat_$key.json")

    fun saveMasterFlat(
        cameraId: String,
        width: Int,
        height: Int,
        frameCount: Int,
        exposureNs: Long,
        iso: Int,
        focusDistance: Float,
        centerMedianNorm: Float,
        cornerToCenterRatio: Float,
        maxGain: Float,
        flatFile: File
    ): MasterFlatRecord {
        val key = buildKey(cameraId, width, height)
        val destFlat = targetFlatFile(key)
        if (flatFile.absolutePath != destFlat.absolutePath) {
            flatFile.copyTo(destFlat, overwrite = true)
            flatFile.delete()
        }
        val meta = MasterFlatMeta(
            key = key,
            cameraId = cameraId,
            width = width,
            height = height,
            frameCount = frameCount,
            exposureNs = exposureNs,
            iso = iso,
            focusDistance = focusDistance,
            centerMedianNorm = centerMedianNorm,
            cornerToCenterRatio = cornerToCenterRatio,
            maxGain = maxGain,
            createdUtc = DateTimeFormatter.ISO_INSTANT.format(Instant.now().atOffset(ZoneOffset.UTC)),
            flatFileName = destFlat.name
        )
        val metaFile = targetMetaFile(key)
        val tmp = File(flatsDir, "${metaFile.name}.tmp")
        tmp.writeText(TelemetryJson.writer.encodeToString(meta))
        if (!tmp.renameTo(metaFile)) {
            tmp.copyTo(metaFile, overwrite = true)
            tmp.delete()
        }
        return MasterFlatRecord(meta, destFlat.absolutePath)
    }

    fun listMasterFlats(): List<MasterFlatRecord> {
        val files = flatsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return emptyList()
        return files.mapNotNull { jf ->
            runCatching {
                val meta = TelemetryJson.reader.decodeFromString<MasterFlatMeta>(jf.readText())
                val raw = File(flatsDir, meta.flatFileName)
                if (raw.exists() && raw.length() == meta.width.toLong() * meta.height.toLong() * 2L) {
                    MasterFlatRecord(meta, raw.absolutePath)
                } else {
                    null
                }
            }.getOrNull()
        }.sortedByDescending { it.meta.createdUtc }
    }

    /**
     * Finds a matching Master Flat for the given camera and sensor geometry.
     */
    fun findMatchingMasterFlat(
        cameraId: String,
        width: Int,
        height: Int
    ): MasterFlatRecord? {
        if (width <= 0 || height <= 0) return null
        return listMasterFlats().firstOrNull { rec ->
            val m = rec.meta
            m.cameraId == cameraId && m.width == width && m.height == height
        }
    }

    fun deleteMasterFlat(key: String) {
        runCatching { targetFlatFile(key).delete() }
        runCatching { targetMetaFile(key).delete() }
    }
}
