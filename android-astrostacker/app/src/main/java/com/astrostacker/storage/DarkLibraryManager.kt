package com.astrostacker.storage

import android.content.Context
import com.astrostacker.data.model.TelemetryJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.abs

@Serializable
data class MasterDarkMeta(
    val key: String,
    val cameraId: String,
    val exposureNs: Long,
    val iso: Int,
    val width: Int,
    val height: Int,
    val blackLevel: List<Float>,
    val frameCount: Int,
    val createdUtc: String,
    val rawFileName: String
)

data class MasterDarkRecord(
    val meta: MasterDarkMeta,
    val rawFilePath: String
) {
    val blackLevelArray: FloatArray
        get() = FloatArray(4) { i -> meta.blackLevel.getOrElse(i) { 0f } }
}

/**
 * Manages a local library of median Master Dark frames (packed RAW16) keyed by
 * (cameraId, exposureNs, iso) under filesDir/darks/.
 */
class DarkLibraryManager(context: Context) {

    private val darksDir = File(context.filesDir, "darks").apply { mkdirs() }

    fun buildKey(cameraId: String, exposureNs: Long, iso: Int): String {
        val expMs = (exposureNs / 1_000_000L).coerceAtLeast(1L)
        val safeCam = cameraId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return "cam${safeCam}_exp${expMs}ms_iso${iso}"
    }

    fun targetRawFile(key: String): File = File(darksDir, "master_dark_$key.raw16")
    private fun targetMetaFile(key: String): File = File(darksDir, "master_dark_$key.json")

    fun saveMasterDark(
        cameraId: String,
        exposureNs: Long,
        iso: Int,
        width: Int,
        height: Int,
        blackLevel: FloatArray,
        frameCount: Int,
        rawFile: File
    ): MasterDarkRecord {
        val key = buildKey(cameraId, exposureNs, iso)
        val destRaw = targetRawFile(key)
        if (rawFile.absolutePath != destRaw.absolutePath) {
            rawFile.copyTo(destRaw, overwrite = true)
            rawFile.delete()
        }
        val meta = MasterDarkMeta(
            key = key,
            cameraId = cameraId,
            exposureNs = exposureNs,
            iso = iso,
            width = width,
            height = height,
            blackLevel = List(4) { i -> blackLevel.getOrElse(i) { 0f } },
            frameCount = frameCount,
            createdUtc = DateTimeFormatter.ISO_INSTANT.format(Instant.now().atOffset(ZoneOffset.UTC)),
            rawFileName = destRaw.name
        )
        val metaFile = targetMetaFile(key)
        val tmp = File(darksDir, "${metaFile.name}.tmp")
        tmp.writeText(TelemetryJson.writer.encodeToString(meta))
        tmp.renameTo(metaFile)
        return MasterDarkRecord(meta, destRaw.absolutePath)
    }

    fun listMasterDarks(): List<MasterDarkRecord> {
        val files = darksDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return emptyList()
        return files.mapNotNull { jf ->
            runCatching {
                val meta = TelemetryJson.reader.decodeFromString<MasterDarkMeta>(jf.readText())
                val raw = File(darksDir, meta.rawFileName)
                if (raw.exists() && raw.length() == meta.width.toLong() * meta.height.toLong() * 2L) {
                    MasterDarkRecord(meta, raw.absolutePath)
                } else {
                    null
                }
            }.getOrNull()
        }.sortedByDescending { it.meta.createdUtc }
    }

    /**
     * Finds a matching master dark for the given camera/exposure/ISO/geometry.
     * Allows small HAL rounding tolerance (±10% exposure, ±5% ISO).
     */
    fun findMatchingMasterDark(
        cameraId: String,
        exposureNs: Long,
        iso: Int,
        width: Int,
        height: Int
    ): MasterDarkRecord? {
        if (exposureNs <= 0L || iso <= 0 || width <= 0 || height <= 0) return null
        return listMasterDarks().firstOrNull { rec ->
            val m = rec.meta
            if (m.cameraId != cameraId || m.width != width || m.height != height) return@firstOrNull false
            val expRatio = abs(m.exposureNs - exposureNs).toDouble() / exposureNs.toDouble()
            val isoRatio = abs(m.iso - iso).toDouble() / iso.toDouble()
            expRatio <= 0.10 && isoRatio <= 0.05
        }
    }

    fun deleteMasterDark(key: String) {
        runCatching { targetRawFile(key).delete() }
        runCatching { targetMetaFile(key).delete() }
    }
}
