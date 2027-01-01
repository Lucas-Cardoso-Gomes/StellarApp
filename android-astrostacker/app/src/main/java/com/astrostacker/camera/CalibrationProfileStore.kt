package com.astrostacker.camera

import android.content.Context
import com.astrostacker.data.model.CalibratedCameraProfile
import com.astrostacker.data.model.TelemetryJson
import kotlinx.serialization.encodeToString
import java.io.File

/**
 * Persists hardware-calibrated per-lens camera profiles under filesDir/calibration_profiles/.
 */
class CalibrationProfileStore(context: Context) {

    private val dir = File(context.filesDir, "calibration_profiles").apply { mkdirs() }

    private fun fileForCamera(cameraId: String): File {
        val safe = cameraId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return File(dir, "cal_cam_$safe.json")
    }

    fun loadProfile(cameraId: String): CalibratedCameraProfile? {
        val f = fileForCamera(cameraId)
        if (!f.exists()) return null
        return runCatching {
            TelemetryJson.reader.decodeFromString<CalibratedCameraProfile>(f.readText())
        }.getOrNull()
    }

    fun saveProfile(profile: CalibratedCameraProfile) {
        val target = fileForCamera(profile.cameraId)
        val tmp = File(dir, "${target.name}.tmp")
        tmp.writeText(TelemetryJson.writer.encodeToString(profile))
        tmp.renameTo(target)
    }

    fun deleteProfile(cameraId: String) {
        runCatching { fileForCamera(cameraId).delete() }
    }
}
