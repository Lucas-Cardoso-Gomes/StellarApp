package com.astrostacker.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.astrostacker.data.model.CameraCapabilitiesInfo
import com.astrostacker.data.model.CaptureSettings
import com.astrostacker.nativebridge.NativeStackerBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToLong

data class RawFrameCaptureResult(
    val rawFilePath: String,
    val focalLengthMm: Float,
    val aperture: Float,
    val exposureNs: Long,
    val iso: Int,
    val sensorTimestampNs: Long
)

class ManualCameraController(context: Context) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val captureMutex = Mutex()

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var activeArraySize: Rect? = null
    private var capabilities: CameraCapabilitiesInfo? = null
    private var currentSettings: CaptureSettings = CaptureSettings()

    private class PendingRawFrame(
        val outputPath: String,
        val deferred: CompletableDeferred<RawFrameCaptureResult> = CompletableDeferred()
    ) {
        var result: TotalCaptureResult? = null
        var imageSaved: Boolean = false
        var imageTimestamp: Long? = null
    }

    private val pendingByTimestamp = ConcurrentHashMap<Long, PendingRawFrame>()
    @Volatile
    private var activeCapture: PendingRawFrame? = null

    @SuppressLint("MissingPermission")
    suspend fun openCamera(
        caps: CameraCapabilitiesInfo,
        surfaceTexture: SurfaceTexture,
        initialSettings: CaptureSettings
    ) {
        close()
        capabilities = caps
        currentSettings = initialSettings

        val thread = HandlerThread("AstroCamera2Thread").apply { start() }
        cameraThread = thread
        val handler = Handler(thread.looper)
        cameraHandler = handler

        val chars = cameraManager.getCameraCharacteristics(caps.cameraId)
        activeArraySize = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)

        surfaceTexture.setDefaultBufferSize(caps.previewSize.width, caps.previewSize.height)
        val pSurface = Surface(surfaceTexture)
        previewSurface = pSurface

        val reader = ImageReader.newInstance(
            caps.rawSize.width,
            caps.rawSize.height,
            ImageFormat.RAW_SENSOR,
            2
        )
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            try {
                val ts = img.timestamp
                val plane = img.planes[0]
                val pending = pendingByTimestamp[ts] ?: activeCapture
                if (pending != null) {
                    val saved = NativeStackerBridge.nativeSaveRawFrame(
                        plane.buffer,
                        img.width,
                        img.height,
                        plane.rowStride,
                        pending.outputPath
                    )
                    if (!saved) {
                        pending.deferred.completeExceptionally(
                            IllegalStateException("Failed saving RAW buffer to ${pending.outputPath}")
                        )
                    } else {
                        pending.imageTimestamp = ts
                        pending.imageSaved = true
                        pendingByTimestamp[ts] = pending
                        tryCompletePending(ts, pending)
                    }
                }
            } finally {
                img.close()
            }
        }, handler)
        imageReader = reader

        val device = suspendCancellableCoroutine<CameraDevice> { cont ->
            cameraManager.openCamera(caps.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (cont.isActive) cont.resume(camera) else camera.close()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cont.isActive) {
                        cont.resumeWithException(IllegalStateException("Camera disconnected"))
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cont.isActive) {
                        cont.resumeWithException(IllegalStateException("Camera open error: $error"))
                    }
                }
            }, handler)
        }
        cameraDevice = device

        val session = suspendCancellableCoroutine<CameraCaptureSession> { cont ->
            @Suppress("DEPRECATION")
            device.createCaptureSession(
                listOf(pSurface, reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cont.isActive) cont.resume(session)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (cont.isActive) {
                            cont.resumeWithException(IllegalStateException("CaptureSession configure failed"))
                        }
                    }
                },
                handler
            )
        }
        captureSession = session
        updatePreview(initialSettings)
    }

    fun updatePreview(settings: CaptureSettings) {
        currentSettings = settings
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = previewSurface ?: return
        val caps = capabilities ?: return

        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                applyManualControls(this, caps, settings, isPreview = true)
            }
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (_: Exception) {
        }
    }

    suspend fun captureSingleRawFrame(outputFile: File, settings: CaptureSettings): RawFrameCaptureResult =
        captureMutex.withLock {
            val device = cameraDevice ?: throw IllegalStateException("Camera not opened")
            val session = captureSession ?: throw IllegalStateException("CaptureSession not active")
            val reader = imageReader ?: throw IllegalStateException("ImageReader not active")
            val caps = capabilities ?: throw IllegalStateException("Capabilities missing")
            val handler = cameraHandler ?: throw IllegalStateException("Camera handler missing")

            val pending = PendingRawFrame(outputFile.absolutePath)
            activeCapture = pending

            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                previewSurface?.let { addTarget(it) }
                applyManualControls(this, caps, settings, isPreview = false)
            }

            session.capture(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        val ts = result.get(CaptureResultKeyCompat.SENSOR_TIMESTAMP)
                            ?: pending.imageTimestamp
                            ?: System.nanoTime()
                        pending.result = result
                        pendingByTimestamp[ts] = pending
                        tryCompletePending(ts, pending)
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        activeCapture = null
                        pending.deferred.completeExceptionally(
                            IllegalStateException("RAW capture failed: reason=${failure.reason}")
                        )
                    }
                },
                handler
            )

            try {
                pending.deferred.await()
            } finally {
                if (activeCapture === pending) activeCapture = null
            }
        }

    private fun tryCompletePending(ts: Long, pending: PendingRawFrame) {
        val result = pending.result
        if (pending.imageSaved && result != null && !pending.deferred.isCompleted) {
            pendingByTimestamp.remove(ts)
            val caps = capabilities
            val focal = result.get(android.hardware.camera2.CaptureResult.LENS_FOCAL_LENGTH)
                ?: caps?.focalLengthMm
                ?: 5.0f
            val aperture = result.get(android.hardware.camera2.CaptureResult.LENS_APERTURE)
                ?: caps?.aperture
                ?: 1.8f
            val expNs = result.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME)
                ?: (currentSettings.exposureSeconds * 1_000_000_000.0).roundToLong()
            val iso = result.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY)
                ?: currentSettings.iso

            pending.deferred.complete(
                RawFrameCaptureResult(
                    rawFilePath = pending.outputPath,
                    focalLengthMm = focal,
                    aperture = aperture,
                    exposureNs = expNs,
                    iso = iso,
                    sensorTimestampNs = ts
                )
            )
        }
    }

    private fun applyManualControls(
        builder: CaptureRequest.Builder,
        caps: CameraCapabilitiesInfo,
        settings: CaptureSettings,
        isPreview: Boolean
    ) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)

        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
        builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        builder.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_OFF)

        // Cap live viewfinder preview frame exposure to <= 1.0s so focus assist stays responsive
        val requestedExpNs = (settings.exposureSeconds * 1_000_000_000.0).roundToLong()
        val expNs = if (isPreview) {
            requestedExpNs.coerceIn(caps.exposureRangeNs.first, minOf(1_000_000_000L, caps.exposureRangeNs.last))
        } else {
            requestedExpNs.coerceIn(caps.exposureRangeNs.first, caps.exposureRangeNs.last)
        }
        val iso = settings.iso.coerceIn(caps.isoRange.first, caps.isoRange.last)
        val focusDist = settings.focusDistance.coerceIn(0.0f, caps.minFocusDistance)

        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDist)

        // Digital zoom crop region ONLY on preview for star focus magnification
        if (isPreview) {
            activeArraySize?.let { active ->
                val zoom = settings.focusAssistZoom.coerceIn(1.0f, 10.0f)
                if (zoom > 1.01f) {
                    val cropW = (active.width() / zoom).toInt().coerceAtLeast(64)
                    val cropH = (active.height() / zoom).toInt().coerceAtLeast(64)
                    val cx = active.centerX()
                    val cy = active.centerY()
                    builder.set(
                        CaptureRequest.SCALER_CROP_REGION,
                        Rect(cx - cropW / 2, cy - cropH / 2, cx + cropW / 2, cy + cropH / 2)
                    )
                } else {
                    builder.set(CaptureRequest.SCALER_CROP_REGION, active)
                }
            }
        }
    }

    fun close() {
        pendingByTimestamp.clear()
        activeCapture = null
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
        try {
            previewSurface?.release()
        } catch (_: Exception) {
        }
        previewSurface = null
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
    }

    private object CaptureResultKeyCompat {
        val SENSOR_TIMESTAMP = android.hardware.camera2.CaptureResult.SENSOR_TIMESTAMP
    }
}
