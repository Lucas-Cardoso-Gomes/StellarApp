package com.astrostacker.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.ColorSpaceTransform
import android.os.Build
import android.util.Log
import android.util.Size
import com.astrostacker.data.model.CameraCapabilitiesInfo
import com.astrostacker.data.model.CameraStops
import com.astrostacker.sensors.CelestialTelemetryCollector
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class CameraCapabilityChecker(context: Context) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    /** Count of OEM auxiliary sensors hidden from third-party apps by OS firmware policy (if detected). */
    @Volatile
    var restrictedOemAuxCount: Int = 0
        private set

    /**
     * Identifies ALL accessible cameras on the phone (Back, Front, External USB, Monochrome/Aux,
     * Logical Multi-Cameras, physical sub-cameras behind logical multi-cameras, and direct numeric
     * Camera2 IDs allowed by CameraService) and orders them with the best Back RAW astro sensor #1.
     */
    fun inspectAllCameras(): List<CameraCapabilitiesInfo> {
        val officialList = runCatching { cameraManager.cameraIdList.toList() }.getOrDefault(emptyList())
        val officialSet = officialList.toSet()

        val probeIds = linkedSetOf<String>().apply {
            addAll(officialList)
            // Also probe numeric IDs 0..15 directly in case OEM omits openable aux/logical cameras from cameraIdList
            for (numId in 0..15) {
                add(numId.toString())
            }
        }

        val discovered = LinkedHashMap<String, Pair<CameraCapabilitiesInfo, Set<String>>>()
        var blockedCount = 0

        for (id in probeIds) {
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                val inspected = inspectCameraCharacteristics(
                    displayId = id,
                    openCameraId = id,
                    physicalCameraId = null,
                    chars = chars,
                    isDirectlyListed = id in officialSet
                )
                if (inspected != null) {
                    discovered[id] = inspected
                }
            } catch (e: Exception) {
                // Count IDs below reported physical camera count that the OEM HAL hides via aux packagelist
                val n = id.toIntOrNull()
                if (n != null && n in 0..4 && id !in officialSet) {
                    Log.i("CameraCapabilityChecker", "Camera ID $id hidden/restricted by OS CameraService: ${e.javaClass.simpleName}: ${e.message}")
                    blockedCount++
                }
            }
        }

        // For any openable LOGICAL_MULTI_CAMERA, also expose its underlying physical sub-cameras
        // via Android 9+ OutputConfiguration.setPhysicalCameraId() if not already directly discovered!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val logicalEntries = discovered.values.filter { it.first.isLogicalMultiCamera && it.second.isNotEmpty() }.toList()
            for ((logicalInfo, physIds) in logicalEntries) {
                for (physId in physIds) {
                    if (!discovered.containsKey(physId)) {
                        runCatching {
                            val physChars = cameraManager.getCameraCharacteristics(physId)
                            val sub = inspectCameraCharacteristics(
                                displayId = "$physId (L${logicalInfo.openCameraId})",
                                openCameraId = logicalInfo.openCameraId,
                                physicalCameraId = physId,
                                chars = physChars,
                                isDirectlyListed = logicalInfo.isDirectlyListed
                            )
                            if (sub != null) {
                                discovered[sub.first.cameraId] = sub
                            }
                        }
                    }
                }
            }
        }

        // Detect how many total physical cameras hardware reports vs how many CameraService exposed
        val reportedPhysNum = readReportedPhysicalCameraCount()
        val physicalDiscoveredIds = discovered.values
            .filter { !it.first.isLogicalMultiCamera }
            .map { it.first.physicalCameraId ?: it.first.openCameraId }
            .toSet()
        restrictedOemAuxCount = if (reportedPhysNum > physicalDiscoveredIds.size) {
            (reportedPhysNum - physicalDiscoveredIds.size).coerceAtLeast(0)
        } else {
            0
        }

        // Omit redundant LOGICAL_MULTI_CAMERA virtual wrappers (e.g. Motorola ID 4) whenever
        // their underlying physical sensors are already exposed directly.
        val results = discovered.values
            .filter { (info, physIds) ->
                !info.isLogicalMultiCamera || physIds.isEmpty() || physIds.none { it in physicalDiscoveredIds }
            }
            .map { it.first }
        val sorted = results.sortedWith(
            // Primary Back RGB RAW physical lenses first (ID 0 Main 23mm -> ID 3 Ultrawide 14mm)
            compareByDescending<CameraCapabilitiesInfo> {
                it.lensFacing == CameraCharacteristics.LENS_FACING_BACK &&
                    it.isRawSupported &&
                    !it.isMonochrome &&
                    !it.isLogicalMultiCamera
            }
                .thenByDescending { it.isRawSupported && !it.isMonochrome && !it.isLogicalMultiCamera }
                .thenByDescending { it.isRawSupported }
                .thenByDescending { !it.isLogicalMultiCamera }
                .thenByDescending { !it.isMonochrome }
                .thenByDescending { it.hasOisHardware }
                .thenByDescending { it.astroEtendueScore }
                .thenBy { it.aperture }
                .thenByDescending { it.rawSize.width.toLong() * it.rawSize.height.toLong() }
                .thenByDescending { it.effectiveMaxExposureNs }
        ).toMutableList()

        // Synthesize Multi-Camera Wide-FOV + High-Resolution-Center Fusion mode whenever 2+
        // distinct-focal-length Back RGB RAW physical sensors exist (e.g. 14mm Ultrawide + 23mm Main [+ Tele])
        val fusionEntry = buildMultiCameraFusionEntry(sorted)
        if (fusionEntry != null) {
            val insertIdx = if (sorted.isNotEmpty()) 1 else 0
            sorted.add(insertIdx, fusionEntry)
        }
        return sorted
    }

    private fun buildMultiCameraFusionEntry(cameras: List<CameraCapabilitiesInfo>): CameraCapabilitiesInfo? {
        val rawBackPhysical = cameras.filter {
            it.lensFacing == CameraCharacteristics.LENS_FACING_BACK &&
                it.isRawSupported &&
                !it.isMonochrome &&
                !it.isLogicalMultiCamera &&
                !it.isMultiCameraFusion
        }.sortedBy { it.focalLength35mm() }

        if (rawBackPhysical.size < 2) return null

        val distinctLenses = mutableListOf<CameraCapabilitiesInfo>()
        for (cam in rawBackPhysical) {
            val eq = cam.focalLength35mm()
            val prev = distinctLenses.lastOrNull()
            if (prev == null || eq >= prev.focalLength35mm() * 1.18) {
                distinctLenses.add(cam)
            } else if (cam.astroEtendueScore > prev.astroEtendueScore) {
                distinctLenses[distinctLenses.lastIndex] = cam
            }
        }
        if (distinctLenses.size < 2) return null

        val widest = distinctLenses.first()
        val narrowest = distinctLenses.last()

        val wideTanX = (widest.sensorWidthMm * 0.5f) / widest.focalLengthMm.coerceAtLeast(0.5f)
        val wideTanY = (widest.sensorHeightMm * 0.5f) / widest.focalLengthMm.coerceAtLeast(0.5f)
        val narTanX = (narrowest.sensorWidthMm * 0.5f) / narrowest.focalLengthMm.coerceAtLeast(0.5f)
        val narTanY = (narrowest.sensorHeightMm * 0.5f) / narrowest.focalLengthMm.coerceAtLeast(0.5f)
        val innerWRatio = (narTanX / wideTanX.coerceAtLeast(1e-4f)).coerceIn(0.12f, 0.92f)
        val innerHRatio = (narTanY / wideTanY.coerceAtLeast(1e-4f)).coerceIn(0.12f, 0.92f)

        val minExpNs = distinctLenses.maxOf { it.exposureRangeNs.first }
        val maxNativeExpNs = max(minExpNs, distinctLenses.minOf { it.exposureRangeNs.last })
        val allMotoPro = distinctLenses.all { it.supportsMotoProExposure }
        val minVendorMaxNs = if (allMotoPro) distinctLenses.minOf { it.vendorMaxExposureNs } else 0L
        val minIso = distinctLenses.maxOf { it.isoRange.first }
        val maxIso = max(minIso, distinctLenses.minOf { it.isoRange.last })
        val maxAnalog = distinctLenses.minOf { it.maxAnalogIso }.coerceIn(minIso, maxIso)
        val maxMinFocus = distinctLenses.maxOf { it.minFocusDistance }
        val bestHyperfocal = narrowest.hyperfocalDistance.takeIf { it > 0f } ?: widest.hyperfocalDistance

        val widestEq = widest.focalLength35mm().roundToInt()
        val narrowestEq = narrowest.focalLength35mm().roundToInt()
        val fovW = CelestialTelemetryCollector.computeFovDeg(
            widest.sensorWidthMm.toDouble(),
            widest.focalLengthMm.toDouble()
        ).roundToInt()
        val fovH = CelestialTelemetryCollector.computeFovDeg(
            widest.sensorHeightMm.toDouble(),
            widest.focalLengthMm.toDouble()
        ).roundToInt()

        val effectiveMaxSec = (
            if (allMotoPro && minVendorMaxNs > maxNativeExpNs) {
                minOf(minVendorMaxNs, 32_000_000_000L)
            } else {
                maxNativeExpNs
            }
            ) / 1_000_000_000.0f

        val chips = distinctLenses.mapNotNull { it.sensorModelName.takeIf(String::isNotBlank) }
            .joinToString("+")
        val focalChain = distinctLenses.joinToString(" + ") { "${it.focalLength35mm().roundToInt()}mm" }

        val customLabel = if (distinctLenses.size == 2) {
            "FUSÃO MULTI-LENTE • Amplo ${widestEq}mm + Centro HD ${narrowestEq}mm"
        } else {
            "FUSÃO MULTI-LENTE (${distinctLenses.size}×) • $focalChain"
        }
        val customSpecs = buildString {
            append(
                String.format(
                    Locale.US,
                    "FOV %d°×%d° + Centro HD %dmm f/%.1f",
                    fovW,
                    fovH,
                    narrowestEq,
                    narrowest.aperture
                )
            )
            if (chips.isNotBlank()) append(" ($chips)")
            append(" • RAW 16-bit • máx ${CameraStops.formatExposure(effectiveMaxSec)}")
        }
        val badgeLabel = String.format(
            Locale.US,
            "CENTRO HD (%dmm f/%.1f)",
            narrowestEq,
            narrowest.aperture
        )

        // Uses widest physical lens for live viewfinder framing while storing all member camera IDs
        return widest.copy(
            cameraId = CameraCapabilitiesInfo.MULTI_CAMERA_FUSION_ID,
            exposureRangeNs = minExpNs..maxNativeExpNs,
            isoRange = minIso..maxIso,
            maxAnalogIso = maxAnalog,
            minFocusDistance = maxMinFocus,
            hyperfocalDistance = bestHyperfocal,
            vendorMaxExposureNs = minVendorMaxNs,
            supportsMotoProExposure = allMotoPro,
            isMultiCameraFusion = true,
            fusionMemberIds = distinctLenses.map { it.cameraId },
            fusionInnerWidthRatio = innerWRatio,
            fusionInnerHeightRatio = innerHRatio,
            fusionCustomLabel = customLabel,
            fusionCustomSpecs = customSpecs,
            fusionCenterBadgeLabel = badgeLabel
        )
    }

    fun inspectAllBackRawCameras(): List<CameraCapabilitiesInfo> = inspectAllCameras()

    fun inspectBackRawCamera(): CameraCapabilitiesInfo? {
        val all = inspectAllCameras()
        return all.firstOrNull {
            !it.isMultiCameraFusion &&
                it.lensFacing == CameraCharacteristics.LENS_FACING_BACK &&
                it.isRawSupported &&
                !it.isMonochrome
        } ?: all.firstOrNull { !it.isMultiCameraFusion && it.isRawSupported }
            ?: all.firstOrNull()
    }

    private fun inspectCameraCharacteristics(
        displayId: String,
        openCameraId: String,
        physicalCameraId: String?,
        chars: CameraCharacteristics,
        isDirectlyListed: Boolean
    ): Pair<CameraCapabilitiesInfo, Set<String>>? {
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_BACK

            val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
                ?: CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB
            val isMono = cfa == CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO ||
                cfa == CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_NIR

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
            val manualSensorSupported = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)
            val preCorrectionRect = chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
                ?: chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)

            // Prefer RAW size matching the sensor's native pre-correction active array so CFA phase
            // and lens shading correction map align 1:1 with the RAW pixels.
            val rawSize = rawSizes?.firstOrNull { sz ->
                preCorrectionRect != null &&
                    sz.width == preCorrectionRect.width() &&
                    sz.height == preCorrectionRect.height()
            } ?: rawSizes?.maxByOrNull { it.width * it.height } ?: Size(0, 0)

            // Match viewfinder preview aspect ratio closely to RAW sensor aspect ratio
            val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)
            val rawAspect = if (rawSize.height > 0) rawSize.width.toFloat() / rawSize.height.toFloat() else 4f / 3f
            val previewSize = previewSizes
                ?.filter { it.width <= 1920 && it.height <= 1440 }
                ?.minWithOrNull(
                    compareBy<Size> { abs((it.width.toFloat() / max(1, it.height)) - rawAspect) > 0.08f }
                        .thenByDescending { it.width * it.height }
                )
                ?: previewSizes?.firstOrNull()
                ?: Size(1280, 960)

            val expRangeRaw = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val minExpNs = expRangeRaw?.lower ?: 100_000L
            val maxExpNs = min(expRangeRaw?.upper ?: 30_000_000_000L, 30_000_000_000L)
            val maxFrameDurationNs = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)
                ?: max(maxExpNs, 30_000_000_000L)

            val isoRangeRaw = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val minIso = max(isoRangeRaw?.lower ?: 50, 25)
            val maxIso = min(isoRangeRaw?.upper ?: 6400, 12800)
            val reportedMaxAnalog = chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)
                ?: min(maxIso, 1600)
            // Many Qualcomm/Motorola HALs set SENSOR_MAX_ANALOG_SENSITIVITY == maxSensitivity (e.g. 25500),
            // hiding the digital-gain threshold where dynamic range collapses. Clamp unrealistic values to 16x base ISO.
            val realisticAnalogCeiling = if (
                reportedMaxAnalog >= 6400 ||
                (isoRangeRaw != null && reportedMaxAnalog >= isoRangeRaw.upper)
            ) {
                min(1600, max(800, minIso * 16))
            } else {
                reportedMaxAnalog
            }
            val maxAnalogIso = realisticAnalogCeiling.coerceIn(minIso, max(minIso, maxIso))

            val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10.0f
            val hyperfocalDist = chars.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE) ?: 0.0f
            val focusCalMode = chars.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)
                ?: CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE
            val focusApproximate = focusCalMode != CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED
            val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
            val physicalSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

            val blPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            val blackLevel = FloatArray(4) { idx ->
                blPattern?.getOffsetForIndex(idx % 2, idx / 2)?.toFloat() ?: 0f
            }
            val whiteLevel = (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()

            val postRawRangeRaw = chars.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)
            val postRawRange = postRawRangeRaw?.let { it.lower..it.upper }

            val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
            val supportsOisOff = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
            val hasOisHardware = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)

            val hotPixelModes = chars.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES) ?: IntArray(0)
            val supportsHotPixelHq = hotPixelModes.contains(CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY)
            val supportsHotPixelFast = hotPixelModes.contains(CameraMetadata.HOT_PIXEL_MODE_FAST)

            val shadingMapModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
                ?: IntArray(0)
            val supportsLensShadingMap = shadingMapModes.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)

            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val lowestFps = fpsRanges
                ?.minWithOrNull(compareBy<android.util.Range<Int>> { it.lower }.thenBy { it.upper })
                ?.let { it.lower..it.upper }

            val colorCal = computeDaylightColorCalibration(chars)
            val pixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val tsSource = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
                ?: CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN
            val lensShadingApplied = chars.get(CameraCharacteristics.SENSOR_INFO_LENS_SHADING_APPLIED) == true

            val aeCompRangeRaw = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val aeCompRange = aeCompRangeRaw?.let { it.lower..it.upper } ?: (0..0)
            val aeCompStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f

            val vendorMaxExpNs = inspectVendorMaxExposureNs(chars)
            val supportsMotoProExp = vendorMaxExpNs > maxExpNs && isMotoProExposureSupported()
            val sensorModel = inspectVendorSensorName(chars)

            val isLogicalMulti = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
            val logicalPhysIds: Set<String> = if (isLogicalMulti && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { chars.physicalCameraIds.toSet() }.getOrDefault(emptySet())
            } else {
                emptySet()
            }

            val info = CameraCapabilitiesInfo(
                cameraId = displayId,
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
                whiteLevel = whiteLevel,
                manualSensorSupported = manualSensorSupported,
                maxAnalogIso = maxAnalogIso,
                maxFrameDurationNs = maxFrameDurationNs,
                sensorOrientation = sensorOrientation,
                postRawBoostRange = postRawRange,
                supportsOisOff = supportsOisOff,
                hasOisHardware = hasOisHardware,
                supportsHotPixelHighQuality = supportsHotPixelHq,
                supportsHotPixelFast = supportsHotPixelFast,
                supportsLensShadingMap = supportsLensShadingMap && !lensShadingApplied,
                lowestFpsRange = lowestFps,
                daylightWbGains = if (isMono) floatArrayOf(1f, 1f, 1f) else colorCal.wbGains,
                cameraToLinearSrgbMatrix = if (isMono) {
                    floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
                } else {
                    colorCal.wbCameraToLinearSrgb
                },
                hasColorCalibration = !isMono && colorCal.valid,
                pixelArrayWidth = pixelArray?.width ?: 0,
                pixelArrayHeight = pixelArray?.height ?: 0,
                timestampRealtime = tsSource == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
                lensShadingApplied = lensShadingApplied,
                hyperfocalDistance = hyperfocalDist,
                focusCalibrationApproximate = focusApproximate,
                reportedMaxAnalogIso = reportedMaxAnalog,
                vendorMaxExposureNs = vendorMaxExpNs,
                supportsMotoProExposure = supportsMotoProExp,
                aeCompensationRange = aeCompRange,
                aeCompensationStepEv = aeCompStep,
                openCameraId = openCameraId,
                physicalCameraId = physicalCameraId,
                lensFacing = facing,
                sensorModelName = sensorModel,
                isMonochrome = isMono,
                isLogicalMultiCamera = isLogicalMulti,
                isDirectlyListed = isDirectlyListed
            )
            Log.i(
                "CameraCapabilityChecker",
                "Camera $displayId (${info.lensLabel} | ${info.specsSummary}): listed=$isDirectlyListed, " +
                    "nativeMax=${info.nativeMaxExposureSeconds}s, vendorMaxNs=$vendorMaxExpNs, " +
                    "supportsMotoPro=$supportsMotoProExp, effectiveMax=${info.maxExposureSeconds}s"
            )
            return info to logicalPhysIds
    }

    /**
     * Reads OEM vendor long-exposure range keys from CameraCharacteristics
     * (e.g. Motorola `com.lenovo.moto.sensor.info.exposureTimeRange` = [96000, 32000000000]).
     * Note: Motorola does not list 0x80d00003 in `availableCharacteristicsKeys` (`chars.keys`),
     * so we must also query the direct `CameraCharacteristics.Key<LongArray>` constructor on API 29+.
     */
    private fun inspectVendorMaxExposureNs(chars: CameraCharacteristics): Long {
        var best = 0L
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val directVendorRangeNames = listOf(
                "com.lenovo.moto.sensor.info.exposureTimeRange",
                "org.codeaurora.qcamera3.iso_exp_priority.exposure_time_range"
            )
            for (tagName in directVendorRangeNames) {
                runCatching {
                    val key = CameraCharacteristics.Key(tagName, LongArray::class.java)
                    val arr = chars.get(key)
                    if (arr != null && arr.size >= 2) {
                        best = max(best, arr[1])
                    }
                }
            }
        }
        runCatching {
            for (key in chars.keys) {
                val name = key.name
                if (name != CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE.name &&
                    name.contains("exposureTimeRange", ignoreCase = true)
                ) {
                    @Suppress("UNCHECKED_CAST")
                    val v = runCatching { chars.get(key as CameraCharacteristics.Key<Any>) }.getOrNull()
                    when (v) {
                        is LongArray -> if (v.size >= 2) best = max(best, v[1])
                        is IntArray -> if (v.size >= 2) best = max(best, v[1].toLong())
                        is android.util.Range<*> -> {
                            val u = (v.upper as? Number)?.toLong() ?: 0L
                            best = max(best, u)
                        }
                    }
                }
            }
        }
        return best
    }

    /**
     * Checks whether Motorola/Qualcomm Pro-Mode AEC priority vendor tags (`com.lenovo.moto.control.exp_pri`
     * and `com.lenovo.moto.control.iso_pri`) are registered in the device's HAL vendor tag table.
     * On non-Motorola devices, `CaptureRequest.Key(name, type)` throws `IllegalArgumentException`.
     */
    private fun isMotoProExposureSupported(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            CaptureRequest.Key("com.lenovo.moto.control.exp_pri", Long::class.javaObjectType)
            CaptureRequest.Key("com.lenovo.moto.control.iso_pri", Long::class.javaObjectType)
            true
        }.getOrDefault(false)
    }

    /**
     * Reads OEM hardware sensor chip name when exposed (e.g. `com.lenovo.moto.sensor.info.name`
     * = "mot_ov50a" -> "OV50A", "mot_ov32b40" -> "OV32B40", "mot_s5kjn1" -> "S5KJN1").
     */
    private fun inspectVendorSensorName(chars: CameraCharacteristics): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val tagCandidates = listOf(
                "com.lenovo.moto.sensor.info.name",
                "org.codeaurora.qcamera3.sensor_meta_data.sensor_name"
            )
            for (tag in tagCandidates) {
                val bytes = runCatching {
                    chars.get(CameraCharacteristics.Key(tag, ByteArray::class.java))
                }.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) {
                    val zeroIdx = bytes.indexOf(0.toByte()).let { if (it >= 0) it else bytes.size }
                    val rawStr = String(bytes, 0, zeroIdx, Charsets.UTF_8).trim()
                    if (rawStr.isNotBlank()) {
                        return rawStr
                            .removePrefix("mot_")
                            .removePrefix("qcom_")
                            .uppercase()
                    }
                }
            }
        }
        return ""
    }

    private fun readReportedPhysicalCameraCount(): Int {
        return runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("getprop", "persist.vendor.camera.physical.num"))
            val txt = proc.inputStream.bufferedReader().use { it.readText().trim() }
            txt.toIntOrNull() ?: 0
        }.getOrDefault(0)
    }

    private data class ColorCalibration(
        val wbGains: FloatArray,
        val wbCameraToLinearSrgb: FloatArray,
        val valid: Boolean
    )

    /**
     * Computes factory-calibrated Daylight (D65) white balance gains (normalized so min gain = 1.0
     * to prevent magenta clipped star cores) and the 3x3 matrix mapping white-balanced camera RGB
     * to Linear sRGB, following the Adobe DNG 1.4 / AOSP DngCreator color pipeline.
     */
    private fun computeDaylightColorCalibration(chars: CameraCharacteristics): ColorCalibration {
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val unitWb = floatArrayOf(1f, 1f, 1f)

        val illum1 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: -1
        val illum2 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: -1

        val cm1 = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
        val cm2 = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)
        val cc1 = chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)
        val cc2 = chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)
        val fm1 = chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
        val fm2 = chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)

        val score1 = if (cm1 != null) daylightScore(illum1) else -1
        val score2 = if (cm2 != null) daylightScore(illum2) else -1
        val useSecond = score2 > score1

        val cmTransform = if (useSecond) cm2 else cm1
        val ccTransform = if (useSecond) cc2 else cc1
        val fmTransform = if (useSecond) fm2 else fm1

        if (cmTransform == null) {
            return ColorCalibration(unitWb, identity, valid = false)
        }

        val cm = toMatrix3x3(cmTransform)
        val cc = if (ccTransform != null) toMatrix3x3(ccTransform) else identity.copyOf()
        val fm = fmTransform?.let { toMatrix3x3(it) }

        val ccCm = matMul3x3(cc, cm)
        val xyzD50 = floatArrayOf(0.96422f, 1.00000f, 0.82521f)
        val camNeutral = matVec3(ccCm, xyzD50)

        if (camNeutral.any { !it.isFinite() || it <= 0.05f }) {
            return ColorCalibration(unitWb, identity, valid = false)
        }

        // Normalize WB gains so min gain = 1.0 (e.g. G=1.0, R~1.8, B~1.6).
        // When clipped in camera space after WB (min(wb*raw, 1.0)), saturated stars stay pure white.
        val rawWb = floatArrayOf(1f / camNeutral[0], 1f / camNeutral[1], 1f / camNeutral[2])
        val minWb = min(rawWb[0], min(rawWb[1], rawWb[2]))
        if (!minWb.isFinite() || minWb <= 1e-6f) {
            return ColorCalibration(unitWb, identity, valid = false)
        }
        val wbGains = floatArrayOf(
            (rawWb[0] / minWb).coerceIn(1.0f, 4.5f),
            (rawWb[1] / minWb).coerceIn(1.0f, 4.5f),
            (rawWb[2] / minWb).coerceIn(1.0f, 4.5f)
        )

        // Bradford-adapted CIE XYZ (D50) -> Linear sRGB (D65)
        val xyzD50ToLinearSrgb = floatArrayOf(
            3.1338561f, -1.6168667f, -0.4906146f,
            -0.9787684f, 1.9161415f, 0.0334540f,
            0.0719453f, -0.2289914f, 1.4052427f
        )

        val diagNeutral = floatArrayOf(
            camNeutral[0], 0f, 0f,
            0f, camNeutral[1], 0f,
            0f, 0f, camNeutral[2]
        )

        val wbCamToXyzD50: FloatArray = (if (fm != null) {
            val vRef = matVec3(cm, xyzD50)
            val invCc = invert3x3(cc)
            if (invCc != null && vRef.all { it.isFinite() && it > 0.05f }) {
                val diagInvRef = floatArrayOf(
                    1f / vRef[0], 0f, 0f,
                    0f, 1f / vRef[1], 0f,
                    0f, 0f, 1f / vRef[2]
                )
                // FM * D * inv(CC) * diag(camNeutral) maps [1,1,1] -> XYZ_D50
                matMul3x3(matMul3x3(fm, diagInvRef), matMul3x3(invCc, diagNeutral))
            } else {
                null
            }
        } else {
            null
        }) ?: run {
            val invCcCm = invert3x3(ccCm) ?: return ColorCalibration(wbGains, identity, valid = false)
            matMul3x3(invCcCm, diagNeutral)
        }

        val mat = matMul3x3(xyzD50ToLinearSrgb, wbCamToXyzD50)
        if (mat.any { !it.isFinite() }) {
            return ColorCalibration(wbGains, identity, valid = false)
        }

        // Normalize each row so neutral [1,1,1] maps to exact [1,1,1]
        for (row in 0 until 3) {
            val rowSum = mat[row * 3] + mat[row * 3 + 1] + mat[row * 3 + 2]
            if (!rowSum.isFinite() || rowSum <= 0.25f) {
                return ColorCalibration(wbGains, identity, valid = false)
            }
            mat[row * 3] /= rowSum
            mat[row * 3 + 1] /= rowSum
            mat[row * 3 + 2] /= rowSum
        }

        // Sanity check conditioning (diagonal must be positive and determinant well-behaved)
        val det = det3x3(mat)
        if (!det.isFinite() || det < 0.1f || det > 10.0f || mat[0] < 0.3f || mat[4] < 0.3f || mat[8] < 0.3f) {
            return ColorCalibration(wbGains, identity, valid = false)
        }

        return ColorCalibration(wbGains, mat, valid = true)
    }

    private fun daylightScore(illuminant: Int): Int = when (illuminant) {
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65 -> 100
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D55 -> 90
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT -> 85
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FINE_WEATHER -> 80
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D50 -> 75
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_CLOUDY_WEATHER -> 65
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D75 -> 60
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAY_WHITE_FLUORESCENT -> 40
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A -> 10
        else -> 20
    }

    private fun toMatrix3x3(t: ColorSpaceTransform): FloatArray {
        val out = FloatArray(9)
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                out[row * 3 + col] = t.getElement(col, row).toFloat()
            }
        }
        return out
    }

    private fun matMul3x3(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(9)
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                out[r * 3 + c] =
                    a[r * 3 + 0] * b[0 * 3 + c] +
                    a[r * 3 + 1] * b[1 * 3 + c] +
                    a[r * 3 + 2] * b[2 * 3 + c]
            }
        }
        return out
    }

    private fun matVec3(m: FloatArray, v: FloatArray): FloatArray = floatArrayOf(
        m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
        m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
        m[6] * v[0] + m[7] * v[1] + m[8] * v[2]
    )

    private fun det3x3(m: FloatArray): Float =
        m[0] * (m[4] * m[8] - m[5] * m[7]) -
            m[1] * (m[3] * m[8] - m[5] * m[6]) +
            m[2] * (m[3] * m[7] - m[4] * m[6])

    private fun invert3x3(m: FloatArray): FloatArray? {
        val det = det3x3(m)
        if (!det.isFinite() || abs(det) < 1e-7f) return null
        val invDet = 1f / det
        return floatArrayOf(
            (m[4] * m[8] - m[5] * m[7]) * invDet,
            (m[2] * m[7] - m[1] * m[8]) * invDet,
            (m[1] * m[5] - m[2] * m[4]) * invDet,
            (m[5] * m[6] - m[3] * m[8]) * invDet,
            (m[0] * m[8] - m[2] * m[6]) * invDet,
            (m[2] * m[3] - m[0] * m[5]) * invDet,
            (m[3] * m[7] - m[4] * m[6]) * invDet,
            (m[1] * m[6] - m[0] * m[7]) * invDet,
            (m[0] * m[4] - m[1] * m[3]) * invDet
        )
    }
}
