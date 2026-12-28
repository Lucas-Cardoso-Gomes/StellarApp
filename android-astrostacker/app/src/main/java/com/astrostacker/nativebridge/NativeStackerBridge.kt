package com.astrostacker.nativebridge

import com.astrostacker.data.model.RawCalibrationMetrics
import java.nio.ByteBuffer

fun interface StackProgressCallback {
    fun onProgress(stage: String, progress: Float, detail: String)
}

data class NativeStackMetrics(
    val alignedFrames: Int = 0,
    val skippedFrames: Int = 0,
    val starCount: Int = 0,
    val medianFwhmPx: Float = 0f,
    val darkSubtracted: Boolean = false,
    val cancelled: Boolean = false
)

object NativeStackerBridge {
    init {
        System.loadLibrary("astrostacker_native")
    }

    /** Signals cooperative cancellation to any running native stacking/dark-building loop. */
    external fun nativeRequestCancel()

    /** Resets the native cancellation flag prior to starting a new native job. */
    external fun nativeResetCancel()

    /**
     * Streams a direct Camera2 RAW_SENSOR ByteBuffer straight to disk as tightly packed 16-bit Bayer.
     */
    external fun nativeSaveRawFrame(
        rawByteBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStrideBytes: Int,
        outputPath: String
    ): Boolean

    /**
     * Computes a per-pixel median master dark (packed RAW16) from N dark frames.
     */
    external fun nativeBuildMasterDark(
        darkFramePaths: Array<String>,
        width: Int,
        height: Int,
        outputPath: String
    ): Boolean

    /**
     * Calibrates, aligns, and stacks RAW frames using C++ OpenCV star registration + strip-streamed
     * or two-pass MAD/Sigma Clipping, optional master-dark subtraction, DNG Daylight color calibration,
     * and adaptive Lupton/Filmic tone-mapping.
     *
     * outMetrics (length >= 6): [alignedFrames, skippedFrames, starCount, medianFwhmPx, darkSubtracted, cancelled].
     * Returns aligned frame count (>= 1) on success, -3 on cancel, or negative error code on failure.
     */
    external fun nativeStackSession(
        rawFramePaths: Array<String>,
        workDir: String,
        outputTiffPath: String,
        outputPreviewJpgPath: String,
        width: Int,
        height: Int,
        cfaPattern: Int,
        blackLevel: FloatArray,
        whiteLevel: Float,
        perFrameBlackLevels: FloatArray?,
        perFrameWhiteLevels: FloatArray?,
        lensShadingMap: FloatArray?,
        lensShadingCols: Int,
        lensShadingRows: Int,
        wbGainsRgb: FloatArray,
        colorMatrixRgb: FloatArray,
        masterDarkPath: String?,
        masterDarkBlackLevel: FloatArray?,
        stretchMode: Int,
        sigmaKappa: Float,
        sigmaIterations: Int,
        outMetrics: FloatArray?,
        progressCallback: StackProgressCallback?
    ): Int

    /**
     * Re-renders preview_stretched.jpg from the lossless 16-bit stacked_linear.tiff using a
     * different StretchMode (0=AUTO, 1=ASTRO_SOFT, 2=ASTRO_DEEP, 3=NATURAL).
     */
    external fun nativeRestretchTiff(
        inputTiffPath: String,
        outputPreviewJpgPath: String,
        stretchMode: Int
    ): Boolean

    /**
     * Fuses 2+ calibrated linear 16-bit TIFF layers ordered from widest FOV (index 0) to
     * narrowest / highest-resolution core (index N-1) into a single super-resolved linear TIFF
     * and stretched preview JPEG.
     * outMetrics[6]: [outWidth, outHeight, fusedLayers, alignInliers, starCount, medianFwhmPx].
     */
    external fun nativeFuseMultiCameraTiffs(
        layerTiffPaths: Array<String>,
        focalLengthsMm: FloatArray,
        sensorWidthsMm: FloatArray,
        sensorHeightsMm: FloatArray,
        sensorOrientations: IntArray,
        outputTiffPath: String,
        outputPreviewJpgPath: String,
        stretchMode: Int,
        outMetrics: FloatArray?,
        progressCallback: StackProgressCallback?
    ): Boolean

    /** Returns detected hardware accelerators (Hexagon cDSP / Adreno OpenCL / NNAPI / NEON SIMD). */
    external fun nativeGetHardwareAcceleratorInfo(): String

    /**
     * Hardware-accelerated (OpenCL GPU + NNAPI Spatial ConvNet + SIMD) RAW calibration probe.
     * Populates outMetrics[20] and returns the active accelerator label (empty string on failure).
     */
    external fun nativeAnalyzeRawCalibrationFile(
        rawPath: String,
        width: Int,
        height: Int,
        cfaPattern: Int,
        blackLevel: FloatArray,
        whiteLevel: Float,
        outMetrics: FloatArray
    ): String

    fun analyzeRawCalibrationFrame(
        rawPath: String,
        width: Int,
        height: Int,
        cfaPattern: Int,
        blackLevel: FloatArray,
        whiteLevel: Float
    ): RawCalibrationMetrics? {
        val m = FloatArray(20)
        val accel = nativeAnalyzeRawCalibrationFile(
            rawPath = rawPath,
            width = width,
            height = height,
            cfaPattern = cfaPattern,
            blackLevel = blackLevel,
            whiteLevel = whiteLevel,
            outMetrics = m
        )
        if (accel.isBlank()) return null
        return RawCalibrationMetrics(
            blackFloorAdu = m[0],
            whiteCeilingAdu = m[1],
            effectiveWhiteLevel = m[2],
            skyMedianLinear = m[3],
            skyP90Linear = m[4],
            frameP999Linear = m[5],
            skyNoiseSigmaLinear = m[6],
            totalSaturatedPct = m[7],
            skySaturatedPct = m[8],
            headroomStops = m[9],
            starCount = m[10].toInt().coerceAtLeast(0),
            medianFwhmPx = m[11],
            sharpnessEnergy = m[12],
            npuSkyScore = m[13],
            npuHighlightScore = m[14],
            npuSharpnessScore = m[15],
            npuHorizonGlare = m[16],
            npuRecommendedEvShift = m[17],
            npuOverallScore = m[18],
            inferenceTimeMs = m[19],
            acceleratorUsed = accel
        )
    }
}
