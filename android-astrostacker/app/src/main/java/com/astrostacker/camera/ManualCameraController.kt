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
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface
import com.astrostacker.data.model.CameraCapabilitiesInfo
import com.astrostacker.data.model.CaptureSettings
import com.astrostacker.data.model.LiveCameraFeedback
import com.astrostacker.nativebridge.NativeStackerBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import android.os.SystemClock
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToLong

/** Thrown when the camera/session is closed (surface destroyed, tab switch, disconnect) mid-capture. */
class CameraClosedException(message: String) : IllegalStateException(message)

/** Thrown when a single RAW frame does not arrive within exposure + safety margin. */
class FrameTimeoutException(message: String) : IllegalStateException(message)

data class RawFrameCaptureResult(
    val rawFilePath: String,
    val width: Int,
    val height: Int,
    val focalLengthMm: Float,
    val aperture: Float,
    val exposureNs: Long,
    val iso: Int,
    val sensorTimestampNs: Long,
    val blackLevel: FloatArray,
    val whiteLevel: Float,
    val lensShadingMap: FloatArray?,
    val lensShadingCols: Int,
    val lensShadingRows: Int,
    /** Wall-clock (epoch ms) start of exposure, derived from SENSOR_TIMESTAMP when possible. */
    val exposureStartWallMs: Long = 0L
)

class ManualCameraController(context: Context) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val captureMutex = Mutex()
    /** Serializes openCamera()/close() so selectCamera() and onSurfaceAvailable() cannot race. */
    private val openMutex = Mutex()

    @Volatile
    var isOpen: Boolean = false
        private set

    private val _liveFeedback = MutableStateFlow(LiveCameraFeedback())
    val liveFeedback: StateFlow<LiveCameraFeedback> = _liveFeedback.asStateFlow()

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var activeArraySize: Rect? = null
    private var capabilities: CameraCapabilitiesInfo? = null
    private var currentSettings: CaptureSettings = CaptureSettings()
    @Volatile
    private var isSequenceActive: Boolean = false

    private class PendingRawFrame(
        val outputPath: String,
        val deferred: CompletableDeferred<RawFrameCaptureResult> = CompletableDeferred()
    ) {
        var result: TotalCaptureResult? = null
        var imageSaved: Boolean = false
        var imageWidth: Int = 0
        var imageHeight: Int = 0
        var imageTimestamp: Long? = null
        var requestWallMs: Long = 0L
        var requestElapsedNs: Long = 0L
    }

    @Volatile
    private var activeCapture: PendingRawFrame? = null

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            if (isSequenceActive) return
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            val focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
            val hasDynBl = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL) != null
            val hasShading = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP) != null
            _liveFeedback.value = LiveCameraFeedback(
                actualExposureNs = exp,
                actualIso = iso,
                actualFocusDistance = focus,
                hasDynamicBlackLevel = hasDynBl,
                hasLensShadingMap = hasShading
            )
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun openCamera(
        caps: CameraCapabilitiesInfo,
        surfaceTexture: SurfaceTexture,
        initialSettings: CaptureSettings,
        isStillValid: () -> Boolean = { true }
    ) = openMutex.withLock {
        closeInternal("Câmera reaberta")
        if (!isStillValid()) return@withLock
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
                val pending = activeCapture
                if (pending != null && !pending.imageSaved && !pending.deferred.isCompleted) {
                    val buf = plane.buffer.slice()
                    val saved = NativeStackerBridge.nativeSaveRawFrame(
                        buf,
                        img.width,
                        img.height,
                        plane.rowStride,
                        pending.outputPath
                    )
                    if (!saved) {
                        pending.deferred.completeExceptionally(
                            IllegalStateException("Falha ao gravar buffer RAW em ${pending.outputPath}")
                        )
                    } else {
                        pending.imageTimestamp = ts
                        pending.imageWidth = img.width
                        pending.imageHeight = img.height
                        pending.imageSaved = true
                        tryCompletePending(pending)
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
                        cont.resumeWithException(IllegalStateException("Câmera desconectada"))
                    } else {
                        failPending(CameraClosedException("Câmera desconectada pelo sistema durante a captura"))
                        isOpen = false
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cont.isActive) {
                        cont.resumeWithException(IllegalStateException("Erro ao abrir câmera: $error"))
                    } else {
                        failPending(CameraClosedException("Erro de hardware da câmera ($error) durante a captura"))
                        isOpen = false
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
                            cont.resumeWithException(IllegalStateException("Falha ao configurar CaptureSession"))
                        }
                    }
                },
                handler
            )
        }
        captureSession = session
        isOpen = true
        updatePreview(initialSettings)
    }

    fun updatePreview(settings: CaptureSettings) {
        currentSettings = settings
        if (isSequenceActive) return
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = previewSurface ?: return
        val caps = capabilities ?: return

        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                applyManualControls(this, caps, settings, isPreview = true)
            }
            session.setRepeatingRequest(builder.build(), previewCallback, cameraHandler)
        } catch (_: Exception) {
        }
    }

    /**
     * Pauses the repeating viewfinder stream before a multi-frame RAW capture sequence so
     * preview exposure/gain requests cannot contend with or override manual RAW frames.
     */
    fun pausePreviewForCapture() {
        isSequenceActive = true
        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {
        }
    }

    fun resumePreviewAfterCapture(settings: CaptureSettings) {
        isSequenceActive = false
        updatePreview(settings)
    }

    suspend fun captureSingleRawFrame(outputFile: File, settings: CaptureSettings): RawFrameCaptureResult =
        captureMutex.withLock {
            val device = cameraDevice ?: throw CameraClosedException("Câmera não está aberta")
            val session = captureSession ?: throw CameraClosedException("CaptureSession inativa")
            val reader = imageReader ?: throw CameraClosedException("ImageReader inativo")
            val caps = capabilities ?: throw IllegalStateException("Capacidades da câmera ausentes")
            val handler = cameraHandler ?: throw CameraClosedException("Handler da câmera ausente")

            // Drain any stale RAW image before queuing the next capture
            runCatching {
                while (true) {
                    val stale = reader.acquireNextImage() ?: break
                    stale.close()
                }
            }

            val pending = PendingRawFrame(outputFile.absolutePath)
            pending.requestWallMs = System.currentTimeMillis()
            pending.requestElapsedNs = SystemClock.elapsedRealtimeNanos()
            activeCapture = pending

            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                // Keep preview surface updated with each captured frame only if session stays happy
                previewSurface?.let { addTarget(it) }
                applyManualControls(this, caps, settings, isPreview = false)
            }

            try {
            session.capture(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        pending.result = result
                        tryCompletePending(pending)
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        activeCapture = null
                        pending.deferred.completeExceptionally(
                            IllegalStateException("Falha na captura RAW: reason=${failure.reason}")
                        )
                    }
                },
                handler
            )
            } catch (e: Exception) {
                activeCapture = null
                if (!isOpen) throw CameraClosedException("Sessão da câmera encerrada: ${e.message}")
                throw IllegalStateException("Falha ao enfileirar captura RAW: ${e.message}", e)
            }

            try {
                // Hard upper bound: exposure (+ frame duration) + generous margin for RAW readout/HAL
                val expNs = (settings.exposureSeconds.toDouble() * 1_000_000_000.0).roundToLong()
                val timeoutMs = (expNs / 1_000_000L) * 2L + 15_000L
                val res = withTimeoutOrNull(timeoutMs) { pending.deferred.await() }
                res ?: run {
                    pending.deferred.completeExceptionally(
                        FrameTimeoutException("Frame RAW não chegou em ${timeoutMs / 1000}s")
                    )
                    throw FrameTimeoutException("Tempo esgotado aguardando frame RAW (${timeoutMs / 1000}s)")
                }
            } finally {
                if (activeCapture === pending) activeCapture = null
            }
        }

    private fun failPending(error: Exception) {
        val pending = activeCapture ?: return
        activeCapture = null
        if (!pending.deferred.isCompleted) {
            pending.deferred.completeExceptionally(error)
        }
    }

    private fun tryCompletePending(pending: PendingRawFrame) {
        val result = pending.result
        if (pending.imageSaved && result != null && !pending.deferred.isCompleted) {
            val caps = capabilities
            val focal = result.get(CaptureResult.LENS_FOCAL_LENGTH)
                ?: caps?.focalLengthMm
                ?: 5.0f
            val aperture = result.get(CaptureResult.LENS_APERTURE)
                ?: caps?.aperture
                ?: 1.8f
            val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                ?: (currentSettings.exposureSeconds * 1_000_000_000.0).roundToLong()
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                ?: currentSettings.iso
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
                ?: pending.imageTimestamp
                ?: System.nanoTime()

            // Prefer dynamic per-frame black/white level when the HAL supplies them
            val dynBl = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
            val blackLevel = if (dynBl != null && dynBl.size >= 4 && dynBl.all { it.isFinite() && it >= 0f }) {
                floatArrayOf(dynBl[0], dynBl[1], dynBl[2], dynBl[3])
            } else {
                caps?.blackLevel?.copyOf() ?: floatArrayOf(0f, 0f, 0f, 0f)
            }

            val dynWl = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            val whiteLevel = if (dynWl != null && dynWl > 0) {
                dynWl.toFloat()
            } else {
                caps?.whiteLevel ?: 1023f
            }

            // Hardware Lens Shading Correction Map (flat-field for vignetting + color shading)
            val shadingMapObj = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
            var shadingArr: FloatArray? = null
            var shadingCols = 0
            var shadingRows = 0
            if (shadingMapObj != null && shadingMapObj.columnCount > 1 && shadingMapObj.rowCount > 1) {
                val arr = FloatArray(shadingMapObj.gainFactorCount)
                shadingMapObj.copyGainFactors(arr, 0)
                if (arr.all { it.isFinite() && it > 0.1f && it < 16.0f }) {
                    shadingArr = arr
                    shadingCols = shadingMapObj.columnCount
                    shadingRows = shadingMapObj.rowCount
                }
            }

            val finalWidth = if (pending.imageWidth > 0) pending.imageWidth else (caps?.rawSize?.width ?: 0)
            val finalHeight = if (pending.imageHeight > 0) pending.imageHeight else (caps?.rawSize?.height ?: 0)

            // Exposure start in wall-clock time: SENSOR_TIMESTAMP is the start of exposure. When the HAL
            // reports REALTIME time base it shares SystemClock.elapsedRealtimeNanos(); otherwise fall
            // back to the wall time at which the request was queued.
            val startWallMs = if (caps?.timestampRealtime == true && ts > 0L) {
                val ageNs = SystemClock.elapsedRealtimeNanos() - ts
                if (ageNs in 0..(3_600L * 1_000_000_000L)) {
                    System.currentTimeMillis() - ageNs / 1_000_000L
                } else {
                    pending.requestWallMs
                }
            } else {
                pending.requestWallMs
            }

            _liveFeedback.value = LiveCameraFeedback(
                actualExposureNs = expNs,
                actualIso = iso,
                actualFocusDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: currentSettings.focusDistance,
                hasDynamicBlackLevel = dynBl != null,
                hasLensShadingMap = shadingArr != null
            )

            pending.deferred.complete(
                RawFrameCaptureResult(
                    rawFilePath = pending.outputPath,
                    width = finalWidth,
                    height = finalHeight,
                    focalLengthMm = focal,
                    aperture = aperture,
                    exposureNs = expNs,
                    iso = iso,
                    sensorTimestampNs = ts,
                    blackLevel = blackLevel,
                    whiteLevel = whiteLevel,
                    lensShadingMap = shadingArr,
                    lensShadingCols = shadingCols,
                    lensShadingRows = shadingRows,
                    exposureStartWallMs = startWallMs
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
        // Keep CONTROL_MODE_AUTO so ISP metadata (lens shading map, neutral point, viewfinder color)
        // stays valid while AE_MODE_OFF & AF_MODE_OFF enforce strict manual exposure, ISO, and focus.
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_DISABLED)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)

        // Never allow ZSL to substitute cached/auto-gain preview frames for manual RAW captures!
        if (!isPreview) {
            runCatching {
                builder.set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
            }
        }

        // Disable digital post-RAW sensitivity boost (100 = 1.0x gain) so preview matches real ISO
        caps.postRawBoostRange?.let { boostRange ->
            val neutralBoost = 100.coerceIn(boostRange.first, boostRange.last)
            runCatching {
                builder.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, neutralBoost)
            }
        }

        // Request hardware lens shading correction map for flat-fielding RAW frames
        if (caps.supportsLensShadingMap) {
            builder.set(
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON
            )
        }

        // Disable OIS and video stabilization so tripod exposures do not drift/smear stars
        if (caps.supportsOisOff) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }
        builder.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        )

        // Keep AWB automatic for the YUV viewfinder; RAW pixels are calibrated deterministically
        // in C++ using the sensor's factory Daylight D65 DNG color matrix.
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)

        // Let hardware mask defective hot pixels when supported; RAW pipeline also applies Bayer cosmetic filter
        when {
            caps.supportsHotPixelHighQuality ->
                builder.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY)
            caps.supportsHotPixelFast ->
                builder.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_FAST)
        }

        if (!isPreview) {
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
            builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        } else {
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
            builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST)
        }

        val focusDist = settings.focusDistance.coerceIn(0.0f, caps.minFocusDistance)
        builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDist)

        // Optional Auto-Framing mode applies ONLY to the live viewfinder (never to RAW capture)
        if (isPreview && settings.previewAutoExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)

            // Use lowest-minimum FPS range so HAL never caps manual shutter to 1/30s
            caps.lowestFpsRange?.let { fps ->
                runCatching {
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps.first, fps.last))
                }
            }

            val requestedExpNs = (settings.exposureSeconds.toDouble() * 1_000_000_000.0).roundToLong()
            val maxAllowedExpNs = if (settings.allowExtendedExposure) {
                maxOf(caps.exposureRangeNs.last, 10_000_000_000L)
            } else {
                caps.exposureRangeNs.last
            }
            val expNs = if (isPreview) {
                // Cap live preview shutter to 0.5s so viewfinder stays >= 2 FPS for smooth focusing
                requestedExpNs.coerceIn(
                    caps.exposureRangeNs.first,
                    minOf(500_000_000L, maxAllowedExpNs)
                )
            } else {
                requestedExpNs.coerceIn(caps.exposureRangeNs.first, maxAllowedExpNs)
            }

            val iso = settings.iso.coerceIn(caps.isoRange.first, caps.isoRange.last)
            val maxFrameDur = if (settings.allowExtendedExposure) {
                maxOf(caps.maxFrameDurationNs, expNs)
            } else {
                caps.maxFrameDurationNs
            }
            val frameDurationNs = maxOf(expNs, 33_333_333L).coerceAtMost(maxFrameDur)

            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDurationNs)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        }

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

    /** Closes the camera. Any in-flight frame await is completed exceptionally (never hangs). */
    fun close(reason: String = "Câmera fechada") {
        closeInternal(reason)
    }

    private fun closeInternal(reason: String) {
        isSequenceActive = false
        isOpen = false
        failPending(CameraClosedException(reason))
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
}
