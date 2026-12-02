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
     * Aligns and stacks RAW frames using C++ OpenCV star registration + strip-streamed Sigma Clipping.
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
        sigmaKappa: Float,
        sigmaIterations: Int,
        progressCallback: StackProgressCallback?
    ): Int
}
