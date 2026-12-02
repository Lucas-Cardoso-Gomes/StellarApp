package com.astrostacker.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Size
import com.astrostacker.data.model.CameraCapabilitiesInfo
import kotlin.math.max
import kotlin.math.min

class CameraCapabilityChecker(context: Context) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    fun inspectBackRawCamera(): CameraCapabilitiesInfo? {
        var fallbackCandidate: CameraCapabilitiesInfo? = null

        for (cameraId in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

            val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: -1
            val hwSupported = hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL ||
                hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3

            val hwLabel = when (hwLevel) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                else -> "UNKNOWN($hwLevel)"
            }

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val rawSupported = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)
            val rawSize = rawSizes?.maxByOrNull { it.width * it.height } ?: Size(0, 0)

            val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)
            val previewSize = previewSizes
                ?.filter { it.width <= 1920 && it.height <= 1080 }
                ?.maxByOrNull { it.width * it.height }
                ?: previewSizes?.firstOrNull()
                ?: Size(1280, 720)

            val expRangeRaw = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val minExpNs = expRangeRaw?.lower ?: 100_000L
            val maxExpNs = min(expRangeRaw?.upper ?: 30_000_000_000L, 30_000_000_000L)

            val isoRangeRaw = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val minIso = max(isoRangeRaw?.lower ?: 100, 50)
            val maxIso = min(isoRangeRaw?.upper ?: 6400, 12800)

            val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10.0f
            val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
            val physicalSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)

            val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
                ?: CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB

            val blPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            val blackLevel = FloatArray(4) { idx ->
                blPattern?.getOffsetForIndex(idx % 2, idx / 2)?.toFloat() ?: 0f
            }
            val whiteLevel = (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()

            val info = CameraCapabilitiesInfo(
                cameraId = cameraId,
                isRawSupported = rawSupported && rawSize.width > 0 && rawSize.height > 0,
                hardwareLevelSupported = hwSupported,
                hardwareLevelLabel = hwLabel,
                rawSize = rawSize,
                previewSize = previewSize,
                exposureRangeNs = minExpNs..max(minExpNs, maxExpNs),
                isoRange = minIso..max(minIso, maxIso),
                minFocusDistance = minFocusDist,
                focalLengthMm = focalLengths?.firstOrNull() ?: 5.0f,
                aperture = apertures?.firstOrNull() ?: 1.8f,
                sensorWidthMm = physicalSize?.width ?: 6.4f,
                sensorHeightMm = physicalSize?.height ?: 4.8f,
                cfaPattern = cfa,
                blackLevel = blackLevel,
                whiteLevel = whiteLevel
            )

            if (info.isFullyCompatible) {
                return info
            }
            if (fallbackCandidate == null) {
                fallbackCandidate = info
            }
        }
        return fallbackCandidate
    }
}
