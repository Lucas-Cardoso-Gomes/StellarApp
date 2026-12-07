package com.astrostacker.nativebridge

import java.nio.ByteBuffer

fun interface StackProgressCallback {
    fun onProgress(stage: String, progress: Float, detail: String)
}

object NativeStackerBridge {
    init {
        System.loadLibrary("astrostacker_native")
    }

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
     * Calibrates, aligns, and stacks RAW frames using C++ OpenCV star registration + strip-streamed
     * MAD/Sigma Clipping, DNG Daylight color calibration, and adaptive Lupton/Filmic tone-mapping.
     * Returns aligned frame count (>= 1) on success, or negative error code on failure.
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
        stretchMode: Int,
        sigmaKappa: Float,
        sigmaIterations: Int,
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
}
