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
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import com.astrostacker.data.model.CameraCapabilitiesInfo
import com.astrostacker.data.model.CaptureSettings
import com.astrostacker.data.model.LiveCameraFeedback
import com.astrostacker.nativebridge.NativeStackerBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import android.os.SystemClock
import java.io.File
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt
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
    private var vendorMfnrDisableKey: CaptureRequest.Key<*>? = null
    private var motoExpPriKey: CaptureRequest.Key<Long>? = null
    private var motoIsoPriKey: CaptureRequest.Key<Long>? = null
    private var motoIsMotCameraKey: CaptureRequest.Key<Byte>? = null
    private var motoIsProModeKey: CaptureRequest.Key<Byte>? = null
    @Volatile
    private var boundSurfaceTexture: SurfaceTexture? = null
    @Volatile
    private var isSequenceActive: Boolean = false

    companion object {
        private const val TAG = "ManualCameraController"
        /** Motorola Qualcomm Pro-Mode streaming viewfinder shutter ceiling (1/8s = 125,000,000 ns). */
        private const val MOTO_QCOM_PREVIEW_MAX_EXP_NS = 125_000_000L
        /** Sliding-window PCR depth to eliminate 2-frame CMOS VTS bubbles on multi-second stacks. */
        private const val MAX_PIPELINE_DEPTH = 3
    }

    private class PendingRawFrame(
        val outputPath: String,
        val requestedExposureNs: Long,
        val requestedIso: Int,
        val usedMotoPro: Boolean,
        val deferred: CompletableDeferred<RawFrameCaptureResult> = CompletableDeferred()
    ) {
        var result: TotalCaptureResult? = null
        var imageSaved: Boolean = false
        var imageWidth: Int = 0
        var imageHeight: Int = 0
        var imageTimestamp: Long? = null
        var expectedSensorTs: Long? = null
        var requestWallMs: Long = 0L
        var requestElapsedNs: Long = 0L
        var captureStartedElapsedNs: Long = 0L
    }

    private val pendingLock = Any()
    private val pendingQueue = ArrayDeque<PendingRawFrame>()
    @Volatile
    private var lastStillCompletedElapsedNs: Long = 0L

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
            val hwShading = capabilities?.lensShadingApplied == true
            val hasShading = !hwShading && result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP) != null
            _liveFeedback.value = LiveCameraFeedback(
                actualExposureNs = exp,
                actualIso = iso,
                actualFocusDistance = focus,
                hasDynamicBlackLevel = hasDynBl,
                hasLensShadingMap = hasShading,
                lensShadingInHardware = hwShading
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
        val wasOpen = isOpen
        closeInternal("Câmera reaberta")
        if (wasOpen) {
            delay(60L)
        }
        if (!isStillValid()) return@withLock
        boundSurfaceTexture = surfaceTexture
        capabilities = caps
        currentSettings = initialSettings

        val thread = HandlerThread("AstroCamera2Thread").apply { start() }
        cameraThread = thread
        val handler = Handler(thread.looper)
        cameraHandler = handler

        val chars = cameraManager.getCameraCharacteristics(caps.characteristicsCameraId)
        activeArraySize = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        vendorMfnrDisableKey = null
        motoExpPriKey = null
        motoIsoPriKey = null
        motoIsMotCameraKey = null
        motoIsProModeKey = null
        runCatching {
            for (rk in chars.availableCaptureRequestKeys) {
                if (rk.name.endsWith("enableMFNR", ignoreCase = true)) {
                    vendorMfnrDisableKey = rk
                } else if (rk.name == "com.lenovo.moto.clientapp.is_motcamera2") {
                    @Suppress("UNCHECKED_CAST")
                    motoIsMotCameraKey = rk as? CaptureRequest.Key<Byte>
                }
            }
        }
        if (caps.supportsMotoProExposure && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            motoExpPriKey = runCatching {
                CaptureRequest.Key("com.lenovo.moto.control.exp_pri", Long::class.javaObjectType)
            }.getOrNull()
            motoIsoPriKey = runCatching {
                CaptureRequest.Key("com.lenovo.moto.control.iso_pri", Long::class.javaObjectType)
            }.getOrNull()
            if (motoIsMotCameraKey == null) {
                motoIsMotCameraKey = runCatching {
                    CaptureRequest.Key("com.lenovo.moto.clientapp.is_motcamera2", Byte::class.javaObjectType)
                }.getOrNull()
            }
            motoIsProModeKey = runCatching {
                CaptureRequest.Key("com.lenovo.moto.clientapp.is_pro_mode", Byte::class.javaObjectType)
            }.getOrNull()
            Log.i(
                TAG,
                "Motorola Pro long-exposure keys resolved for cam=${caps.cameraId}: " +
                    "expPri=${motoExpPriKey != null}, isoPri=${motoIsoPriKey != null}, " +
                    "isMotCam=${motoIsMotCameraKey != null}, isPro=${motoIsProModeKey != null}, " +
                    "maxExpSec=${caps.maxExposureSeconds}s"
            )
        }

        surfaceTexture.setDefaultBufferSize(caps.previewSize.width, caps.previewSize.height)
        val pSurface = Surface(surfaceTexture)
        previewSurface = pSurface

        val reader = if (caps.isRawSupported && caps.rawSize.width > 0 && caps.rawSize.height > 0) {
            ImageReader.newInstance(
                caps.rawSize.width,
                caps.rawSize.height,
                ImageFormat.RAW_SENSOR,
                4
            ).also { r ->
                r.setOnImageAvailableListener({ ir ->
                    val img = ir.acquireNextImage() ?: return@setOnImageAvailableListener
                    try {
                        val ts = img.timestamp
                        val plane = img.planes[0]
                        val pending = synchronized(pendingLock) {
                            pendingQueue.firstOrNull { !it.imageSaved && !it.deferred.isCompleted && it.expectedSensorTs == ts }
                                ?: pendingQueue.firstOrNull { !it.imageSaved && !it.deferred.isCompleted }
                        }
                        if (pending != null) {
                            val buf = plane.buffer.slice()
                            val saved = NativeStackerBridge.nativeSaveRawFrame(
                                buf,
                                img.width,
                                img.height,
                                plane.rowStride,
                                pending.outputPath
                            )
                            if (!saved) {
                                synchronized(pendingLock) { pendingQueue.remove(pending) }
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
            }
        } else {
            null
        }
        imageReader = reader

        val device = suspendCancellableCoroutine<CameraDevice> { cont ->
            cameraManager.openCamera(caps.openCameraId, object : CameraDevice.StateCallback() {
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
            val stateCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cont.isActive) cont.resume(session)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (cont.isActive) {
                        cont.resumeWithException(IllegalStateException("Falha ao configurar CaptureSession"))
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outConfigs = buildList {
                    add(OutputConfiguration(pSurface))
                    reader?.let { add(OutputConfiguration(it.surface)) }
                }
                caps.physicalCameraId?.let { physId ->
                    outConfigs.forEach { cfg ->
                        runCatching { cfg.setPhysicalCameraId(physId) }
                    }
                }
                val executor = Executor { cmd -> handler.post(cmd) }
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outConfigs,
                    executor,
                    stateCallback
                )
                if (motoIsMotCameraKey != null || motoIsProModeKey != null) {
                    runCatching {
                        val initBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            motoIsMotCameraKey?.let { k -> runCatching { set(k, 1.toByte()) } }
                            motoIsProModeKey?.let { k -> runCatching { set(k, 1.toByte()) } }
                        }
                        sessionConfig.sessionParameters = initBuilder.build()
                    }
                }
                device.createCaptureSession(sessionConfig)
            } else {
                val surfaces = buildList {
                    add(pSurface)
                    reader?.let { add(it.surface) }
                }
                @Suppress("DEPRECATION")
                device.createCaptureSession(
                    surfaces,
                    stateCallback,
                    handler
                )
            }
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
        lastStillCompletedElapsedNs = 0L
        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {
        }
    }

    fun resumePreviewAfterCapture(settings: CaptureSettings) {
        isSequenceActive = false
        lastStillCompletedElapsedNs = 0L
        updatePreview(settings)
    }

    private fun enqueueStillRawCaptureLocked(
        device: CameraDevice,
        session: CameraCaptureSession,
        reader: ImageReader,
        caps: CameraCapabilitiesInfo,
        handler: Handler,
        outputFile: File,
        settings: CaptureSettings
    ): PendingRawFrame {
        val requestedExpNs = (settings.exposureSeconds.toDouble() * 1_000_000_000.0).roundToLong()
        val requestedIso = settings.iso.coerceIn(caps.isoRange.first, caps.isoRange.last)
        val useMotoPro = caps.supportsMotoProExposure && motoExpPriKey != null && motoIsoPriKey != null

        val pending = PendingRawFrame(
            outputPath = outputFile.absolutePath,
            requestedExposureNs = requestedExpNs.coerceIn(caps.exposureRangeNs.first, caps.effectiveMaxExposureNs),
            requestedIso = requestedIso,
            usedMotoPro = useMotoPro
        )
        pending.requestWallMs = System.currentTimeMillis()
        pending.requestElapsedNs = SystemClock.elapsedRealtimeNanos()
        synchronized(pendingLock) {
            pendingQueue.addLast(pending)
        }

        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(reader.surface)
            // Do not attach the preview SurfaceTexture on Motorola Pro / >0.25s RAW captures so
            // StreamBasedFPSTable on the YUV preview stream cannot clamp multi-second integration!
            if (!useMotoPro && requestedExpNs <= caps.exposureRangeNs.last) {
                previewSurface?.let { addTarget(it) }
            }
            applyManualControls(this, caps, settings, isPreview = false)
        }

        try {
            session.capture(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureStarted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        timestamp: Long,
                        frameNumber: Long
                    ) {
                        pending.expectedSensorTs = timestamp
                        pending.captureStartedElapsedNs = SystemClock.elapsedRealtimeNanos()
                    }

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
                        Log.e(
                            TAG,
                            "RAW capture failed: reason=${failure.reason}, reqExp=${settings.exposureSeconds}s, " +
                                "iso=${settings.iso}, useMotoPro=$useMotoPro"
                        )
                        synchronized(pendingLock) { pendingQueue.remove(pending) }
                        pending.deferred.completeExceptionally(
                            IllegalStateException("Falha na captura RAW: reason=${failure.reason}")
                        )
                    }
                },
                handler
            )
        } catch (e: Exception) {
            synchronized(pendingLock) { pendingQueue.remove(pending) }
            if (!isOpen) throw CameraClosedException("Sessão da câmera encerrada: ${e.message}")
            throw IllegalStateException("Falha ao enfileirar captura RAW: ${e.message}", e)
        }
        return pending
    }

    suspend fun captureSingleRawFrame(outputFile: File, settings: CaptureSettings): RawFrameCaptureResult =
        captureMutex.withLock {
            currentSettings = settings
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

            val pending = enqueueStillRawCaptureLocked(device, session, reader, caps, handler, outputFile, settings)
            try {
                // Generous upper bound: accounts for up to 2 CMOS VTS latch frames + full integration + readout
                val expNs = (settings.exposureSeconds.toDouble() * 1_000_000_000.0).roundToLong()
                val timeoutMs = (expNs / 1_000_000L) * 4L + 20_000L
                val res = withTimeoutOrNull(timeoutMs) { pending.deferred.await() }
                res ?: run {
                    synchronized(pendingLock) { pendingQueue.remove(pending) }
                    pending.deferred.completeExceptionally(
                        FrameTimeoutException("Frame RAW não chegou em ${timeoutMs / 1000}s")
                    )
                    throw FrameTimeoutException("Tempo esgotado aguardando frame RAW (${timeoutMs / 1000}s)")
                }
            } finally {
                synchronized(pendingLock) { pendingQueue.remove(pending) }
            }
        }

    /**
     * Captures a multi-frame RAW sequence using a 3-request sliding pipeline window so Qualcomm CamX /
     * CMOS VTS double-buffering continuously exposes back-to-back long frames (1x T per frame instead
     * of 3x T per frame!).
     */
    suspend fun captureRawSequence(
        totalFrames: Int,
        settings: CaptureSettings,
        maxConsecutiveFailures: Int = 5,
        fileForIndex: (Int) -> File,
        onProgress: (currentFrameOneBased: Int, goodFrames: Int, failedFrames: Int, lastWarning: String?) -> Unit
    ): Pair<List<RawFrameCaptureResult>, Int> {
        if (totalFrames <= 1) {
            onProgress(1, 0, 0, null)
            val single = captureSingleRawFrame(fileForIndex(0), settings)
            return listOf(single) to 0
        }

        return captureMutex.withLock {
            currentSettings = settings
            val device = cameraDevice ?: throw CameraClosedException("Câmera não está aberta")
            val session = captureSession ?: throw CameraClosedException("CaptureSession inativa")
            val reader = imageReader ?: throw CameraClosedException("ImageReader inativo")
            val caps = capabilities ?: throw IllegalStateException("Capacidades da câmera ausentes")
            val handler = cameraHandler ?: throw CameraClosedException("Handler da câmera ausente")

            runCatching {
                while (true) {
                    val stale = reader.acquireNextImage() ?: break
                    stale.close()
                }
            }

            val captured = mutableListOf<RawFrameCaptureResult>()
            val inFlight = ArrayDeque<Pair<Int, PendingRawFrame>>()
            var nextToSubmit = 0
            var failedFrames = 0
            var consecutiveFailures = 0
            var lastWarning: String? = null

            val expNs = (settings.exposureSeconds.toDouble() * 1_000_000_000.0).roundToLong()
            val perFrameTimeoutMs = (expNs / 1_000_000L) * 4L + 20_000L

            try {
                // Pre-fill sliding window up to MAX_PIPELINE_DEPTH (3) so CamX latches every SOF seamlessly
                val initialDepth = minOf(MAX_PIPELINE_DEPTH, totalFrames)
                while (nextToSubmit < initialDepth) {
                    val idx = nextToSubmit++
                    val p = enqueueStillRawCaptureLocked(
                        device, session, reader, caps, handler, fileForIndex(idx), settings
                    )
                    inFlight.addLast(idx to p)
                }

                while (inFlight.isNotEmpty()) {
                    val (frameIdx, head) = inFlight.removeFirst()
                    onProgress(frameIdx + 1, captured.size, failedFrames, lastWarning)

                    try {
                        val res = withTimeoutOrNull(perFrameTimeoutMs) { head.deferred.await() }
                            ?: throw FrameTimeoutException("Tempo esgotado aguardando frame ${frameIdx + 1}")
                        captured.add(res)
                        consecutiveFailures = 0
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (closed: CameraClosedException) {
                        val f = fileForIndex(frameIdx)
                        runCatching { if (f.exists() && f.length() == 0L) f.delete() }
                        throw closed
                    } catch (frameErr: Exception) {
                        failedFrames++
                        consecutiveFailures++
                        synchronized(pendingLock) { pendingQueue.remove(head) }
                        runCatching { fileForIndex(frameIdx).delete() }
                        lastWarning = "Frame ${frameIdx + 1} falhou (${frameErr.message ?: "timeout"}) — continuando ($failedFrames falha(s))."
                        Log.w(TAG, "Frame ${frameIdx + 1} failed in pipelined sequence: ${frameErr.message}")
                        if (consecutiveFailures >= maxConsecutiveFailures) {
                            break
                        }
                    }

                    if (nextToSubmit < totalFrames) {
                        val idx = nextToSubmit++
                        val p = enqueueStillRawCaptureLocked(
                            device, session, reader, caps, handler, fileForIndex(idx), settings
                        )
                        inFlight.addLast(idx to p)
                    }
                }
            } finally {
                // Clean up any remaining uncompleted requests if cancelled or aborted early
                if (inFlight.isNotEmpty()) {
                    runCatching { session.abortCaptures() }
                    while (inFlight.isNotEmpty()) {
                        val (idx, p) = inFlight.removeFirst()
                        synchronized(pendingLock) { pendingQueue.remove(p) }
                        if (!p.deferred.isCompleted) {
                            p.deferred.cancel()
                        }
                        val f = fileForIndex(idx)
                        runCatching { if (f.exists() && !p.imageSaved) f.delete() }
                    }
                }
            }

            captured to failedFrames
        }
    }

    private fun failPending(error: Exception) {
        val toFail = synchronized(pendingLock) {
            val copy = pendingQueue.toList()
            pendingQueue.clear()
            copy
        }
        for (p in toFail) {
            if (!p.deferred.isCompleted) {
                p.deferred.completeExceptionally(error)
            }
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
            val reportedExpNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                ?: pending.requestedIso
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
                ?: pending.imageTimestamp
                ?: System.nanoTime()

            val nowElapsedNs = SystemClock.elapsedRealtimeNanos()
            val prevCompletedNs = lastStillCompletedElapsedNs
            lastStillCompletedElapsedNs = nowElapsedNs

            // In Qualcomm CamX long exposure, onCaptureStarted fires at MIPI CSI-2 readout start (~50ms
            // before EOF, AFTER photon integration). True integration duration is measured from request
            // submission on the first frame (or inter-frame EOF delta on pipelined frames).
            val integrationWindowNs = if (prevCompletedNs > pending.requestElapsedNs) {
                (nowElapsedNs - prevCompletedNs).coerceAtLeast(0L)
            } else {
                (nowElapsedNs - pending.requestElapsedNs).coerceAtLeast(0L)
            }
            val sofReadoutMs = if (pending.captureStartedElapsedNs > 0L) {
                (nowElapsedNs - pending.captureStartedElapsedNs).coerceAtLeast(0L) / 1_000_000L
            } else {
                0L
            }
            val totalWallMs = (nowElapsedNs - pending.requestElapsedNs).coerceAtLeast(0L) / 1_000_000L

            // On Motorola Qualcomm Pro-Mode long exposures (>0.545s), the OV50A/Ultrawide I2C driver
            // (`MOT_SENSOR: FillExposureSettings`) programs the full requested integration time (up to 32s),
            // while Qualcomm's generic CaptureResult marshaler clamps `android.sensor.exposureTime` to
            // `exp_time_range_of_30fps` (545,414,559 ns). When hardware wall integration confirms the full
            // multi-second exposure occurred, report the true verified integration time!
            val expNs = if (
                pending.usedMotoPro &&
                pending.requestedExposureNs > reportedExpNs * 115L / 100L &&
                integrationWindowNs >= pending.requestedExposureNs * 82L / 100L
            ) {
                pending.requestedExposureNs
            } else if (reportedExpNs > 0L) {
                reportedExpNs
            } else {
                pending.requestedExposureNs
            }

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

            // Hardware Lens Shading Correction Map: ONLY extract and pass to software demosaic
            // when SENSOR_INFO_LENS_SHADING_APPLIED is FALSE! On devices like Motorola Edge 30 where
            // lensShadingApplied == true, the ISP already flat-fielded the RAW_SENSOR buffer — applying
            // the shading map again multiplies outer pixels by up to 3.5x and blows out night skies.
            var shadingArr: FloatArray? = null
            var shadingCols = 0
            var shadingRows = 0
            val hwShading = caps?.lensShadingApplied == true
            if (!hwShading) {
                val shadingMapObj = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
                if (shadingMapObj != null && shadingMapObj.columnCount > 1 && shadingMapObj.rowCount > 1) {
                    val arr = FloatArray(shadingMapObj.gainFactorCount)
                    shadingMapObj.copyGainFactors(arr, 0)
                    if (arr.all { it.isFinite() && it > 0.1f && it < 16.0f }) {
                        shadingArr = arr
                        shadingCols = shadingMapObj.columnCount
                        shadingRows = shadingMapObj.rowCount
                    }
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

            val integrationWindowMs = integrationWindowNs / 1_000_000L
            Log.i(
                TAG,
                "RAW frame completed: reqExpNs=${pending.requestedExposureNs}, verifiedExpNs=$expNs " +
                    "(${String.format(java.util.Locale.US, "%.4f", expNs / 1e9)}s, halReportedNs=$reportedExpNs), " +
                    "actualIso=$iso, frameWindow=${integrationWindowMs}ms, csiReadout=${sofReadoutMs}ms, " +
                    "totalWall=${totalWallMs}ms, size=${finalWidth}x${finalHeight}"
            )

            synchronized(pendingLock) { pendingQueue.remove(pending) }

            _liveFeedback.value = LiveCameraFeedback(
                actualExposureNs = expNs,
                actualIso = iso,
                actualFocusDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: currentSettings.focusDistance,
                hasDynamicBlackLevel = dynBl != null,
                hasLensShadingMap = shadingArr != null,
                lensShadingInHardware = hwShading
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
            setVendorByteOrIntKey(builder, vendorMfnrDisableKey, 0)
        } else {
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
            builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST)
        }

        val focusDist = settings.focusDistance.coerceIn(0.0f, caps.minFocusDistance)
        builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDist)

        val useMotoPro = caps.supportsMotoProExposure && motoExpPriKey != null && motoIsoPriKey != null
        if (useMotoPro) {
            motoIsMotCameraKey?.let { k -> runCatching { builder.set(k, 1.toByte()) } }
            motoIsProModeKey?.let { k -> runCatching { builder.set(k, 1.toByte()) } }
        }

        // Optional Auto-Framing mode applies ONLY to the live viewfinder (never to RAW capture).
        // Bias AE by -2.0 EV at night so auto-framing does not boost the black night sky to 18%-gray snow!
        if (isPreview && settings.previewAutoExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            if (useMotoPro) {
                // 0L = Auto shutter / Auto ISO in Motorola CamX Pro-Mode AEC
                motoExpPriKey?.let { k -> runCatching { builder.set(k, 0L) } }
                motoIsoPriKey?.let { k -> runCatching { builder.set(k, 0L) } }
            }
            if (caps.aeCompensationStepEv > 0.01f && caps.aeCompensationRange.first < 0) {
                val targetCompIdx = (-2.0f / caps.aeCompensationStepEv)
                    .roundToInt()
                    .coerceIn(caps.aeCompensationRange.first, caps.aeCompensationRange.last)
                runCatching {
                    builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, targetCompIdx)
                }
            }
        } else if (useMotoPro) {
            // Motorola Qualcomm Pro-Mode long-exposure protocol (up to 32s in RAW_SENSOR):
            // CamX AEC MUST stay in CONTROL_AE_MODE_ON while `com.lenovo.moto.control.exp_pri` (ns)
            // and `com.lenovo.moto.control.iso_pri` program the sensor directly without tripping
            // AOSP AE_MODE_OFF validation against android.sensor.info.exposureTimeRange (1/4s).
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            runCatching {
                builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
            }
            runCatching {
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 0)
            }

            val requestedExpNs = (settings.exposureSeconds.toDouble() * 1_000_000_000.0).roundToLong()
            val maxAllowedExpNs = caps.effectiveMaxExposureNs
            val expNs = if (isPreview) {
                // Match MotCamera4 ProPhotoMode streaming ceiling (125ms = 8 FPS) for responsive focusing
                requestedExpNs.coerceIn(
                    caps.exposureRangeNs.first,
                    minOf(MOTO_QCOM_PREVIEW_MAX_EXP_NS, maxAllowedExpNs)
                )
            } else {
                requestedExpNs.coerceIn(caps.exposureRangeNs.first, maxAllowedExpNs)
            }
            val iso = settings.iso.coerceIn(caps.isoRange.first, caps.isoRange.last)

            motoExpPriKey?.let { k -> runCatching { builder.set(k, expNs) } }
            motoIsoPriKey?.let { k -> runCatching { builder.set(k, iso.toLong()) } }
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            runCatching {
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 0)
            }

            // Use lowest-minimum FPS range so HAL never caps manual shutter to 1/30s
            caps.lowestFpsRange?.let { fps ->
                runCatching {
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps.first, fps.last))
                }
            }

            val requestedExpNs = (settings.exposureSeconds.toDouble() * 1_000_000_000.0).roundToLong()
            val vendorLimit = if (caps.vendorMaxExposureNs > caps.exposureRangeNs.last) {
                minOf(caps.vendorMaxExposureNs, 32_000_000_000L)
            } else {
                10_000_000_000L
            }
            val maxAllowedExpNs = if (settings.allowExtendedExposure) {
                maxOf(caps.exposureRangeNs.last, vendorLimit)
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

    @Suppress("UNCHECKED_CAST")
    private fun setVendorByteOrIntKey(builder: CaptureRequest.Builder, key: CaptureRequest.Key<*>?, value: Int) {
        if (key == null) return
        val succeededByte = runCatching {
            builder.set(key as CaptureRequest.Key<Byte>, value.toByte())
            true
        }.getOrDefault(false)
        if (!succeededByte) {
            runCatching {
                builder.set(key as CaptureRequest.Key<Int>, value)
            }
        }
    }

    /**
     * Switches the active Camera2 session onto another physical lens during an automated
     * multi-camera capture or calibration sequence while keeping the live SurfaceTexture bound.
     */
    suspend fun switchCameraForSequence(
        targetCaps: CameraCapabilitiesInfo,
        settings: CaptureSettings
    ) {
        val st = boundSurfaceTexture
            ?: throw CameraClosedException("Superfície do visor indisponível para alternar lente")
        openCamera(
            caps = targetCaps,
            surfaceTexture = st,
            initialSettings = settings,
            isStillValid = { boundSurfaceTexture === st }
        )
        // Let sensor PLL/AEC state and VCM focus coil settle before RAW acquisition
        delay(360L)
    }

    /** Closes the camera. Any in-flight frame await is completed exceptionally (never hangs). */
    fun close(reason: String = "Câmera fechada", clearSurfaceTexture: Boolean = false) {
        if (clearSurfaceTexture) {
            boundSurfaceTexture = null
        }
        closeInternal(reason)
    }

    private fun closeInternal(reason: String) {
        isSequenceActive = false
        isOpen = false
        failPending(CameraClosedException(reason))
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
