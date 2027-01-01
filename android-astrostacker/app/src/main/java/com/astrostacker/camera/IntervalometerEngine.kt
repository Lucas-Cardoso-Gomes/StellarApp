package com.astrostacker.camera

import android.content.Context
import android.os.Build
import android.util.Log
import com.astrostacker.BuildConfig
import com.astrostacker.data.model.AstroTelemetryPayload
import com.astrostacker.data.model.CalibratedCameraProfile
import com.astrostacker.data.model.CameraCapabilitiesInfo
import com.astrostacker.data.model.CameraStops
import com.astrostacker.data.model.CaptureSessionRecord
import com.astrostacker.data.model.CaptureSettings
import com.astrostacker.data.model.DeviceInfo
import com.astrostacker.data.model.ImageTelemetry
import com.astrostacker.data.model.IntervalometerPhase
import com.astrostacker.data.model.IntervalometerState
import com.astrostacker.data.model.LocationTelemetry
import com.astrostacker.data.model.OpticsTelemetry
import com.astrostacker.data.model.PointingTelemetry
import com.astrostacker.data.model.StackInfoTelemetry
import com.astrostacker.data.model.TelemetryJson
import com.astrostacker.nativebridge.NativeStackerBridge
import com.astrostacker.nativebridge.StackProgressCallback
import com.astrostacker.sensors.CelestialTelemetryCollector
import com.astrostacker.storage.DarkLibraryManager
import com.astrostacker.storage.DiskSpaceChecker
import com.astrostacker.storage.MasterDarkRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class IntervalometerEngine(
    private val context: Context,
    private val cameraController: ManualCameraController,
    private val telemetryCollector: CelestialTelemetryCollector,
    private val darkLibraryManager: DarkLibraryManager
) {
    private val _state = MutableStateFlow(IntervalometerState())
    val state: StateFlow<IntervalometerState> = _state.asStateFlow()

    companion object {
        private const val TAG = "IntervalometerEngine"
        private const val MAX_CONSECUTIVE_FRAME_FAILURES = 5
    }

    fun requestNativeCancel() {
        NativeStackerBridge.nativeRequestCancel()
    }

    suspend fun runSession(
        caps: CameraCapabilitiesInfo,
        settings: CaptureSettings
    ): CaptureSessionRecord {
        // 0. Pre-flight disk space check (block if insufficient space for RAW + output)
        val diskEst = DiskSpaceChecker.estimateForSession(
            context = context,
            frameCount = settings.frameCount,
            width = caps.rawSize.width,
            height = caps.rawSize.height
        )
        if (!diskEst.hasEnoughToStart) {
            val msg = diskEst.warningMessage ?: "Espaço insuficiente em disco para iniciar a captura."
            _state.value = IntervalometerState(
                phase = IntervalometerPhase.ERROR,
                statusDetail = msg,
                warning = msg
            )
            throw IllegalStateException(msg)
        }

        val captureId = UUID.randomUUID().toString()
        val sessionsRoot = File(context.filesDir, "sessions").apply { mkdirs() }
        val sessionDir = File(sessionsRoot, captureId).apply { mkdirs() }
        val rawDir = File(sessionDir, "raw").apply { mkdirs() }
        val workDir = File(sessionDir, "work").apply { mkdirs() }

        var capturedAnyFrames = false

        try {
            // 1. Tripod stabilization countdown
            for (sec in settings.countdownSeconds downTo 1) {
                _state.value = IntervalometerState(
                    phase = IntervalometerPhase.COUNTDOWN,
                    countdownRemainingSec = sec,
                    totalFrames = settings.frameCount,
                    estimatedRemainingSec = sec + settings.frameCount * settings.exposureSeconds,
                    statusDetail = "Estabilizando tripé... ${sec}s",
                    warning = diskEst.warningMessage
                )
                delay(1000L)
            }

            // 2. Refresh GPS fix right before acquisition (show "Aguardando GPS..." if needed)
            if (!telemetryCollector.liveState.value.hasGpsFix) {
                _state.value = IntervalometerState(
                    phase = IntervalometerPhase.WAITING_GPS,
                    totalFrames = settings.frameCount,
                    estimatedRemainingSec = settings.frameCount * settings.exposureSeconds,
                    statusDetail = "Aguardando GPS...",
                    warning = diskEst.warningMessage
                )
                telemetryCollector.refreshLocation(timeoutMs = 3500L)
            } else {
                telemetryCollector.refreshLocation(timeoutMs = 1500L)
            }

            // Pause repeating viewfinder requests so preview exposure/gain cannot contend with RAW captures
            cameraController.pausePreviewForCapture()
            delay(120L)

            val capturedFrames = mutableListOf<RawFrameCaptureResult>()
            var failedFrames = 0
            var consecutiveFailures = 0
            var cameraClosedMidCapture = false
            var lastFrameWarning: String? = diskEst.warningMessage

            val middleTargetIdx = settings.frameCount / 2
            val sampleWindowStart = (middleTargetIdx - 1).coerceAtLeast(0)
            val sampleWindowEnd = (middleTargetIdx + 1).coerceAtMost(settings.frameCount - 1)
            val expLabel = CameraStops.formatExposure(settings.exposureSeconds)

            // Begin telemetry averaging at frame 0 so partial sessions still have pointing samples;
            // restart at sampleWindowStart for full sessions to center around the reference frame.
            telemetryCollector.beginCaptureAveraging()
            var averagingFinished = false

            // 3. Capture sequential calibrated RAW frames (pipelined sliding window so multi-second
            // exposures run back-to-back at 1x T without 2-frame CMOS VTS blanking bubbles!)
            var effectiveSettings = settings
            try {
                if (settings.frameCount <= 1 || settings.allowExtendedExposure) {
                    for (idx in 0 until settings.frameCount) {
                        val remainingFrames = settings.frameCount - idx
                        val curExpLabel = CameraStops.formatExposure(effectiveSettings.exposureSeconds)
                        _state.value = IntervalometerState(
                            phase = IntervalometerPhase.CAPTURING,
                            currentFrame = idx + 1,
                            totalFrames = settings.frameCount,
                            goodFrames = capturedFrames.size,
                            failedFrames = failedFrames,
                            estimatedRemainingSec = remainingFrames * effectiveSettings.exposureSeconds,
                            statusDetail = "Capturando RAW ${idx + 1}/${settings.frameCount} ($curExpLabel @ ISO ${effectiveSettings.iso})",
                            warning = lastFrameWarning
                        )

                        if (idx == sampleWindowStart && idx > 0) {
                            telemetryCollector.beginCaptureAveraging()
                        }

                        val frameFile = File(rawDir, "frame_${idx.toString().padStart(4, '0')}.raw16")
                        try {
                            val captureRes = try {
                                cameraController.captureSingleRawFrame(frameFile, effectiveSettings)
                            } catch (extErr: IllegalStateException) {
                                if (effectiveSettings.allowExtendedExposure &&
                                    effectiveSettings.exposureSeconds > caps.maxExposureSeconds * 1.02f
                                ) {
                                    effectiveSettings = effectiveSettings.copy(
                                        allowExtendedExposure = false,
                                        exposureSeconds = caps.maxExposureSeconds
                                    )
                                    lastFrameWarning = "HAL rejeitou exposição estendida — ajustado automaticamente para ${CameraStops.formatExposure(caps.maxExposureSeconds)}."
                                    delay(120L)
                                    cameraController.captureSingleRawFrame(frameFile, effectiveSettings)
                                } else {
                                    throw extErr
                                }
                            }
                            capturedFrames.add(captureRes)
                            capturedAnyFrames = true
                            consecutiveFailures = 0
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (closed: CameraClosedException) {
                            Log.w(TAG, "Camera closed mid-capture at frame ${idx + 1}: ${closed.message}")
                            runCatching { if (frameFile.exists() && frameFile.length() == 0L) frameFile.delete() }
                            cameraClosedMidCapture = true
                            break
                        } catch (frameErr: Exception) {
                            failedFrames++
                            consecutiveFailures++
                            Log.w(TAG, "Frame ${idx + 1} failed (${frameErr.message}), skipping and continuing", frameErr)
                            runCatching { if (frameFile.exists()) frameFile.delete() }
                            lastFrameWarning = "Frame ${idx + 1} falhou (${frameErr.message ?: "timeout"}) — continuando ($failedFrames falha(s))."
                            if (consecutiveFailures >= MAX_CONSECUTIVE_FRAME_FAILURES) {
                                Log.e(TAG, "Aborting capture loop after $consecutiveFailures consecutive failures")
                                break
                            }
                            continue
                        }

                        if (idx == sampleWindowEnd) {
                            averagingFinished = true
                        }
                    }
                } else {
                    val curExpLabel = CameraStops.formatExposure(effectiveSettings.exposureSeconds)
                    try {
                        val (seqCaptured, seqFailed) = cameraController.captureRawSequence(
                            totalFrames = settings.frameCount,
                            settings = effectiveSettings,
                            maxConsecutiveFailures = MAX_CONSECUTIVE_FRAME_FAILURES,
                            fileForIndex = { idx ->
                                File(rawDir, "frame_${idx.toString().padStart(4, '0')}.raw16")
                            },
                            onProgress = { curOneBased, goodSoFar, failedSoFar, warn ->
                                if (curOneBased - 1 == sampleWindowStart && sampleWindowStart > 0) {
                                    telemetryCollector.beginCaptureAveraging()
                                }
                                if (goodSoFar > 0) capturedAnyFrames = true
                                if (warn != null) lastFrameWarning = warn
                                val remaining = (settings.frameCount - (curOneBased - 1)).coerceAtLeast(1)
                                _state.value = IntervalometerState(
                                    phase = IntervalometerPhase.CAPTURING,
                                    currentFrame = curOneBased,
                                    totalFrames = settings.frameCount,
                                    goodFrames = goodSoFar,
                                    failedFrames = failedSoFar,
                                    estimatedRemainingSec = remaining * effectiveSettings.exposureSeconds,
                                    statusDetail = "Capturando RAW $curOneBased/${settings.frameCount} ($curExpLabel @ ISO ${effectiveSettings.iso})",
                                    warning = lastFrameWarning
                                )
                            }
                        )
                        capturedFrames.addAll(seqCaptured)
                        failedFrames = seqFailed
                        if (seqCaptured.isNotEmpty()) capturedAnyFrames = true
                        averagingFinished = true
                    } catch (closed: CameraClosedException) {
                        Log.w(TAG, "Camera closed mid-pipelined-capture: ${closed.message}")
                        cameraClosedMidCapture = true
                        capturedAnyFrames = (rawDir.listFiles()?.isNotEmpty() == true)
                    }
                }
            } finally {
                cameraController.resumePreviewAfterCapture(settings)
            }

            val pointingSnapshot = telemetryCollector.finishCaptureAveraging()

            // If camera/surface closed mid-capture, abort cleanly while preserving already-captured RAWs
            if (cameraClosedMidCapture) {
                writeIncompleteMarker(
                    sessionDir,
                    capturedFrames.size,
                    "Superfície/câmera interrompida durante a captura (${capturedFrames.size} RAWs preservados)."
                )
                val msg = "Captura interrompida (superfície fechada). ${capturedFrames.size} frames RAW preservados."
                _state.value = IntervalometerState(
                    phase = IntervalometerPhase.ERROR,
                    goodFrames = capturedFrames.size,
                    failedFrames = failedFrames,
                    totalFrames = settings.frameCount,
                    statusDetail = msg,
                    warning = msg
                )
                throw CameraClosedException(msg)
            }

            // Require minimum good frames to stack (never delete RAWs on partial failure)
            val minRequired = when {
                settings.frameCount <= 1 -> 1
                settings.frameCount <= 3 -> minOf(settings.frameCount, 2)
                else -> minOf(settings.frameCount, maxOf(3, settings.frameCount / 2))
            }

            if (capturedFrames.size < minRequired) {
                val msg = if (capturedFrames.isEmpty()) {
                    "Nenhum frame RAW capturado ($failedFrames falhas)."
                } else {
                    "Apenas ${capturedFrames.size}/${settings.frameCount} frames válidos (mínimo $minRequired). Frames RAW preservados."
                }
                if (capturedFrames.isNotEmpty()) {
                    writeIncompleteMarker(sessionDir, capturedFrames.size, msg)
                }
                throw IllegalStateException(msg)
            }

            // Assemble per-frame metadata from the good frames
            val rawPaths = capturedFrames.map { it.rawFilePath }
            val perFrameBlack = FloatArray(capturedFrames.size * 4)
            val perFrameWhite = FloatArray(capturedFrames.size)
            val refIdx = capturedFrames.size / 2
            val refFrame = capturedFrames[refIdx]
            var refShadingMap: FloatArray? = refFrame.lensShadingMap
            var refShadingCols = refFrame.lensShadingCols
            var refShadingRows = refFrame.lensShadingRows

            for (i in capturedFrames.indices) {
                val f = capturedFrames[i]
                for (c in 0 until 4) {
                    perFrameBlack[i * 4 + c] = if (c < f.blackLevel.size) f.blackLevel[c] else 0f
                }
                perFrameWhite[i] = f.whiteLevel
                if (refShadingMap == null && f.lensShadingMap != null) {
                    refShadingMap = f.lensShadingMap
                    refShadingCols = f.lensShadingCols
                    refShadingRows = f.lensShadingRows
                }
            }

            val actualWidth = if (refFrame.width > 0) refFrame.width else caps.rawSize.width
            val actualHeight = if (refFrame.height > 0) refFrame.height else caps.rawSize.height
            val centralFocalMm = refFrame.focalLengthMm.toDouble()
            val centralAperture = refFrame.aperture.toDouble()
            val centralExpNs = if (refFrame.exposureNs > 0L) {
                refFrame.exposureNs
            } else {
                (settings.exposureSeconds.toDouble() * 1_000_000_000.0).roundToLong()
            }
            val centralExposureSec = centralExpNs / 1_000_000_000.0
            val centralIso = if (refFrame.iso > 0) refFrame.iso else settings.iso

            // Exact mid-exposure timestamp of reference frame + session exposure window
            val firstStartMs = capturedFrames.first().exposureStartWallMs.takeIf { it > 0L }
                ?: System.currentTimeMillis()
            val lastFrame = capturedFrames.last()
            val lastEndMs = (lastFrame.exposureStartWallMs.takeIf { it > 0L } ?: System.currentTimeMillis()) +
                (lastFrame.exposureNs / 1_000_000L).coerceAtLeast(0L)
            val refMidMs = (refFrame.exposureStartWallMs.takeIf { it > 0L } ?: firstStartMs) +
                (centralExpNs / 2_000_000L).coerceAtLeast(0L)

            val centralTimestampIso = formatIsoUtc(refMidMs)
            val exposureStartIso = formatIsoUtc(firstStartMs)
            val exposureEndIso = formatIsoUtc(lastEndMs)

            // Look up matching Master Dark for (cameraId, exposureNs, iso, width, height)
            val matchingDark = darkLibraryManager.findMatchingMasterDark(
                cameraId = caps.cameraId,
                exposureNs = centralExpNs,
                iso = centralIso,
                width = actualWidth,
                height = actualHeight
            )

            // 4. Offline C++ NDK RAW calibration, dark subtraction, star alignment, Sigma Clipping & render
            val outputTiff = File(sessionDir, "stacked_linear.tiff")
            val outputPreview = File(sessionDir, "preview_stretched.jpg")

            _state.value = IntervalometerState(
                phase = IntervalometerPhase.STACKING,
                currentFrame = capturedFrames.size,
                totalFrames = settings.frameCount,
                goodFrames = capturedFrames.size,
                failedFrames = failedFrames,
                stackingStage = "ALIGNING",
                stackingProgress = 0.02f,
                statusDetail = buildString {
                    if (capturedFrames.size == 1) {
                        append("Revelando RAW 16-bit com calibração D65...")
                    } else {
                        append(String.format(Locale.US, "Empilhando %d frames (κ=%.1f)", capturedFrames.size, settings.sigmaKappa))
                    }
                    if (matchingDark != null) append(" + Master Dark")
                },
                warning = lastFrameWarning
            )

            val outMetrics = FloatArray(6)
            NativeStackerBridge.nativeResetCancel()

            val alignedCount = withContext(Dispatchers.Default) {
                val cb = StackProgressCallback { stage, progress, detail ->
                    _state.value = _state.value.copy(
                        phase = IntervalometerPhase.STACKING,
                        stackingStage = stage,
                        stackingProgress = progress,
                        statusDetail = detail
                    )
                }
                NativeStackerBridge.nativeStackSession(
                    rawFramePaths = rawPaths.toTypedArray(),
                    workDir = workDir.absolutePath,
                    outputTiffPath = outputTiff.absolutePath,
                    outputPreviewJpgPath = outputPreview.absolutePath,
                    width = actualWidth,
                    height = actualHeight,
                    cfaPattern = caps.cfaPattern,
                    blackLevel = caps.blackLevel,
                    whiteLevel = caps.whiteLevel,
                    perFrameBlackLevels = perFrameBlack,
                    perFrameWhiteLevels = perFrameWhite,
                    lensShadingMap = refShadingMap,
                    lensShadingCols = refShadingCols,
                    lensShadingRows = refShadingRows,
                    wbGainsRgb = caps.daylightWbGains,
                    colorMatrixRgb = caps.cameraToLinearSrgbMatrix,
                    masterDarkPath = matchingDark?.rawFilePath,
                    masterDarkBlackLevel = matchingDark?.blackLevelArray,
                    stretchMode = settings.stretchMode.nativeCode,
                    sigmaKappa = settings.sigmaKappa,
                    sigmaIterations = 2,
                    outMetrics = outMetrics,
                    progressCallback = cb
                )
            }

            if (alignedCount == -3 || outMetrics[5] > 0.5f) {
                workDir.deleteRecursively()
                writeIncompleteMarker(sessionDir, capturedFrames.size, "Empilhamento cancelado pelo usuário (RAWs preservados).")
                throw CancellationException("Empilhamento cancelado pelo usuário")
            }

            if (alignedCount <= 0 || !outputTiff.exists() || outputTiff.length() == 0L || !outputPreview.exists()) {
                workDir.deleteRecursively()
                writeIncompleteMarker(sessionDir, capturedFrames.size, "Falha no empilhamento nativo (código $alignedCount). RAWs preservados.")
                throw IllegalStateException("Falha no empilhamento nativo (código $alignedCount). RAWs preservados.")
            }

            // Only delete raw frames AFTER stacked TIFF & preview are verified written
            rawDir.deleteRecursively()
            workDir.deleteRecursively()

            val nativeSkipped = outMetrics[1].toInt().coerceAtLeast(0)
            val starCount = outMetrics[2].toInt().coerceAtLeast(0)
            val fwhmPx = outMetrics[3].toDouble().takeIf { it.isFinite() && it > 0.0 }
            val darkSubtracted = outMetrics[4] > 0.5f

            // Pre-upload quality check (Item 11)
            val qualityWarning = when {
                starCount < 5 -> "Qualidade baixa: apenas $starCount estrelas detectadas (possíveis nuvens, obstrução ou subexposição)."
                fwhmPx != null && fwhmPx > 6.5 -> String.format(
                    Locale.US,
                    "Atenção ao foco: FWHM mediano de %.1f px (estrelas desfocadas ou arrastadas).",
                    fwhmPx
                )
                else -> null
            }

            // 5. Build exact telemetry.json contract (§6) using actual hardware metadata
            val fovH = CelestialTelemetryCollector.computeFovDeg(caps.sensorWidthMm.toDouble(), centralFocalMm)
            val fovV = CelestialTelemetryCollector.computeFovDeg(caps.sensorHeightMm.toDouble(), centralFocalMm)
            val focal35 = caps.focalLength35mm(centralFocalMm)
            val totalExp = centralExposureSec * alignedCount
            val totalSkipped = (capturedFrames.size - alignedCount).coerceAtLeast(nativeSkipped)

            val telemetry = AstroTelemetryPayload(
                captureId = captureId,
                timestampUtc = centralTimestampIso,
                device = DeviceInfo(
                    manufacturer = Build.MANUFACTURER,
                    model = Build.MODEL,
                    sensorOrientationDeg = caps.sensorOrientation,
                    cameraId = caps.cameraId
                ),
                location = LocationTelemetry(
                    latitude = pointingSnapshot.latitude,
                    longitude = pointingSnapshot.longitude,
                    altitudeM = pointingSnapshot.altitudeM,
                    accuracyM = pointingSnapshot.gpsAccuracyM,
                    gpsFix = pointingSnapshot.hasGpsFix,
                    fixAgeSec = pointingSnapshot.fixAgeSec
                ),
                pointing = PointingTelemetry(
                    azimuthTrueDeg = pointingSnapshot.azimuthTrueDeg,
                    altitudeDeg = pointingSnapshot.altitudeDeg,
                    rollDeg = pointingSnapshot.rollDeg,
                    sensorAccuracy = pointingSnapshot.sensorAccuracyWorst,
                    azimuthStdDeg = pointingSnapshot.azimuthStdDeg,
                    altitudeStdDeg = pointingSnapshot.altitudeStdDeg,
                    sensorAccuracyWorst = pointingSnapshot.sensorAccuracyWorst,
                    magnetometerAccuracyWorst = pointingSnapshot.magnetometerAccuracyWorst,
                    headingAccuracyDeg = pointingSnapshot.headingAccuracyDeg,
                    compassOffsetAppliedDeg = pointingSnapshot.compassOffsetAppliedDeg,
                    altitudeOffsetAppliedDeg = pointingSnapshot.altitudeOffsetAppliedDeg,
                    rollOffsetAppliedDeg = pointingSnapshot.rollOffsetAppliedDeg,
                    magneticDeclinationDeg = pointingSnapshot.magneticDeclinationDeg,
                    sampleCount = pointingSnapshot.sampleCount
                ),
                optics = OpticsTelemetry(
                    focalLengthMm = centralFocalMm,
                    sensorWidthMm = caps.sensorWidthMm.toDouble(),
                    sensorHeightMm = caps.sensorHeightMm.toDouble(),
                    fovHorizontalDeg = fovH,
                    fovVerticalDeg = fovV,
                    aperture = centralAperture,
                    focalLength35mmEquiv = focal35,
                    pixelPitchUm = caps.pixelPitchUm
                ),
                stackInfo = StackInfoTelemetry(
                    frameCount = alignedCount,
                    singleExposureSec = centralExposureSec,
                    totalIntegrationSec = totalExp,
                    iso = centralIso,
                    sigmaKappa = settings.sigmaKappa.toDouble(),
                    framesRequested = settings.frameCount,
                    framesAligned = alignedCount,
                    framesSkipped = totalSkipped,
                    framesFailedCapture = failedFrames,
                    starCount = starCount,
                    fwhmPx = fwhmPx,
                    exposureStartUtc = exposureStartIso,
                    exposureEndUtc = exposureEndIso,
                    darkSubtracted = darkSubtracted,
                    stackMode = if (diskEst.willUseZeroTempMode) "two_pass_streaming" else "strip_mad_sigma"
                ),
                image = ImageTelemetry(width = actualWidth, height = actualHeight),
                appVersion = BuildConfig.VERSION_NAME
            )

            val telemetryFile = File(sessionDir, "telemetry.json")
            telemetryFile.writeText(TelemetryJson.writer.encodeToString(telemetry))

            _state.value = IntervalometerState(
                phase = IntervalometerPhase.COMPLETED,
                currentFrame = alignedCount,
                totalFrames = settings.frameCount,
                goodFrames = capturedFrames.size,
                failedFrames = failedFrames,
                stackingProgress = 1f,
                statusDetail = buildString {
                    append("Concluído: $alignedCount/${settings.frameCount} frames")
                    if (totalSkipped > 0) append(" ($totalSkipped descartados)")
                    if (darkSubtracted) append(" • Dark aplicado")
                    append(" • $starCount estrelas")
                    fwhmPx?.let { append(String.format(Locale.US, " (FWHM %.1fpx)", it)) }
                },
                warning = qualityWarning
            )

            return CaptureSessionRecord(
                captureId = captureId,
                sessionDirPath = sessionDir.absolutePath,
                tiffPath = outputTiff.absolutePath,
                previewJpgPath = outputPreview.absolutePath,
                telemetryJsonPath = telemetryFile.absolutePath,
                telemetry = telemetry,
                alignedFrames = alignedCount,
                skippedFrames = totalSkipped,
                stretchMode = settings.stretchMode,
                previewVersion = System.currentTimeMillis(),
                qualityWarning = qualityWarning
            )
        } catch (ce: CancellationException) {
            NativeStackerBridge.nativeRequestCancel()
            cameraController.resumePreviewAfterCapture(settings)
            workDir.deleteRecursively()
            if (!capturedAnyFrames) {
                sessionDir.deleteRecursively()
            } else {
                writeIncompleteMarker(sessionDir, rawDir.listFiles()?.size ?: 0, "Cancelado pelo usuário (RAWs preservados).")
            }
            _state.value = IntervalometerState(
                phase = IntervalometerPhase.IDLE,
                statusDetail = if (capturedAnyFrames) {
                    "Cancelado — frames RAW já capturados foram preservados."
                } else {
                    "Captura cancelada pelo usuário."
                }
            )
            throw ce
        } catch (e: Exception) {
            cameraController.resumePreviewAfterCapture(settings)
            workDir.deleteRecursively()
            // NEVER delete rawDir on partial failure! Only remove empty dir if nothing was captured.
            if (!capturedAnyFrames) {
                sessionDir.deleteRecursively()
            }
            _state.value = IntervalometerState(
                phase = IntervalometerPhase.ERROR,
                statusDetail = e.message ?: "Erro desconhecido na captura",
                warning = e.message
            )
            throw e
        }
    }

    /**
     * Automated Multi-Camera Wide-FOV + High-Resolution-Center Fusion Session:
     *   1. Sequentially activates each physical Back RGB RAW sensor (ordered widest FOV -> narrowest FOV,
     *      e.g. 14mm Ultrawide -> 23mm Main [+ Telephoto]).
     *   2. Applies each sensor's NPU-calibrated profile (or aperture-matched exposure/ISO so faster
     *      lenses like f/1.8 never clip highlights that f/2.2 preserved) and captures `frameCount` RAW16s.
     *   3. Calibrates, aligns, and stacks each lens independently with its own CFA, black/white levels,
     *      D65 color matrix, and Master Dark into a 16-bit linear TIFF layer.
     *   4. Runs native C++ multi-scale registration (Star Triangle RANSAC -> AKAZE -> sub-pixel ECC),
     *      linear radiometric matching, and raised-cosine feather fusion into a single super-resolved
     *      16-bit linear `stacked_linear.tiff` + `preview_stretched.jpg`.
     *   5. Restores the wide framing viewfinder camera automatically.
     */
    suspend fun runMultiCameraFusionSession(
        fusionCaps: CameraCapabilitiesInfo,
        memberCameras: List<CameraCapabilitiesInfo>,
        settings: CaptureSettings,
        fusionProfile: CalibratedCameraProfile? = null,
        profileForCamera: (String) -> CalibratedCameraProfile? = { null }
    ): CaptureSessionRecord {
        require(memberCameras.size >= 2) { "Modo Fusão Multi-Lente requer pelo menos 2 câmeras RAW." }
        val orderedMembers = memberCameras.sortedBy { it.focalLength35mm() }
        val widest = orderedMembers.first()
        val maxW = orderedMembers.maxOf { it.rawSize.width }
        val maxH = orderedMembers.maxOf { it.rawSize.height }

        val diskEst = DiskSpaceChecker.estimateForSession(
            context = context,
            frameCount = settings.frameCount + orderedMembers.size * 4,
            width = maxW,
            height = maxH
        )
        if (!diskEst.hasEnoughToStart) {
            val msg = diskEst.warningMessage ?: "Espaço insuficiente em disco para iniciar a fusão multi-câmera."
            _state.value = IntervalometerState(
                phase = IntervalometerPhase.ERROR,
                statusDetail = msg,
                warning = msg
            )
            throw IllegalStateException(msg)
        }

        val captureId = UUID.randomUUID().toString()
        val sessionsRoot = File(context.filesDir, "sessions").apply { mkdirs() }
        val sessionDir = File(sessionsRoot, captureId).apply { mkdirs() }
        val rawDir = File(sessionDir, "raw").apply { mkdirs() }
        val workDir = File(sessionDir, "work").apply { mkdirs() }

        val totalPlannedFrames = settings.frameCount * orderedMembers.size
        var capturedAnyFrames = false

        data class PreparedLayer(
            val tiffPath: String,
            val focalMm: Float,
            val sensorWidthMm: Float,
            val sensorHeightMm: Float,
            val sensorOrientation: Int,
            val alignedCount: Int,
            val skippedCount: Int,
            val starCount: Int,
            val fwhmPx: Double?,
            val darkSubtracted: Boolean,
            val integrationSec: Double,
            val centralExpSec: Double,
            val centralIso: Int
        )

        try {
            // 1. Tripod stabilization countdown
            for (sec in settings.countdownSeconds downTo 1) {
                _state.value = IntervalometerState(
                    phase = IntervalometerPhase.COUNTDOWN,
                    countdownRemainingSec = sec,
                    totalFrames = totalPlannedFrames,
                    estimatedRemainingSec = sec + (settings.totalEstimatedSecondsFor(fusionCaps) - settings.countdownSeconds),
                    statusDetail = "Estabilizando para fusão ${orderedMembers.size} lentes... ${sec}s",
                    warning = diskEst.warningMessage
                )
                delay(1000L)
            }

            // 2. Refresh GPS fix & start pointing averaging
            if (!telemetryCollector.liveState.value.hasGpsFix) {
                _state.value = IntervalometerState(
                    phase = IntervalometerPhase.WAITING_GPS,
                    totalFrames = totalPlannedFrames,
                    estimatedRemainingSec = settings.totalEstimatedSecondsFor(fusionCaps) - settings.countdownSeconds,
                    statusDetail = "Aguardando GPS...",
                    warning = diskEst.warningMessage
                )
                telemetryCollector.refreshLocation(timeoutMs = 3000L)
            } else {
                telemetryCollector.refreshLocation(timeoutMs = 1200L)
            }
            telemetryCollector.beginCaptureAveraging()

            val useSavedPerLensProfiles = fusionProfile != null &&
                abs(settings.exposureSeconds - fusionProfile.exposureSeconds) <= maxOf(0.02f, fusionProfile.exposureSeconds * 0.08f) &&
                abs(settings.iso - fusionProfile.iso) <= maxOf(15, (fusionProfile.iso * 0.08f).roundToInt())

            val preparedLayers = mutableListOf<PreparedLayer>()
            var totalGoodFrames = 0
            var totalFailedFrames = 0
            var firstExposureStartMs = 0L
            var lastExposureEndMs = 0L
            var lastWarning: String? = diskEst.warningMessage

            for ((stageIdx, memberCam) in orderedMembers.withIndex()) {
                val eqMm = memberCam.focalLength35mm().roundToInt()
                val savedMemberProf = profileForCamera(memberCam.cameraId)

                val memberSettings: CaptureSettings = if (useSavedPerLensProfiles && savedMemberProf != null) {
                    val userOverrodeFocus = abs(settings.focusDistance - fusionProfile!!.focusDistance) > 0.05f
                    val focus = if (memberCam.minFocusDistance <= 0.01f) {
                        0f
                    } else if (userOverrodeFocus) {
                        settings.focusDistance.coerceIn(0f, memberCam.minFocusDistance)
                    } else {
                        savedMemberProf.focusDistance.coerceIn(0f, memberCam.minFocusDistance)
                    }
                    settings.copy(
                        exposureSeconds = savedMemberProf.exposureSeconds.coerceIn(
                            memberCam.minExposureSeconds,
                            memberCam.maxExposureSeconds
                        ),
                        iso = savedMemberProf.iso.coerceIn(memberCam.isoRange.first, memberCam.isoRange.last),
                        focusDistance = focus,
                        allowExtendedExposure = savedMemberProf.allowExtendedExposure
                    )
                } else {
                    // Match focal-plane ADC saturation across different f-numbers (E ~ 1 / N^2)
                    // so a faster center lens (e.g. f/1.8 vs f/2.2) keeps identical highlight headroom!
                    val apertureRatioSq = (
                        (memberCam.aperture / widest.aperture.coerceAtLeast(0.7f)).let { it * it }
                        ).coerceIn(0.25f, 4.0f)
                    val desiredExpIso = settings.exposureSeconds * settings.iso * apertureRatioSq
                    val clampedBaseExp = settings.exposureSeconds.coerceIn(
                        memberCam.minExposureSeconds,
                        memberCam.maxExposureSeconds
                    )
                    val idealIso = (desiredExpIso / clampedBaseExp.coerceAtLeast(1e-5f)).roundToInt()
                    val (matchedExp, matchedIso) = if (idealIso >= memberCam.isoRange.first) {
                        clampedBaseExp to idealIso.coerceIn(memberCam.isoRange.first, memberCam.isoRange.last)
                    } else {
                        val floorIso = memberCam.isoRange.first
                        val trimmedExp = (desiredExpIso / floorIso.toFloat()).coerceIn(
                            memberCam.minExposureSeconds,
                            memberCam.maxExposureSeconds
                        )
                        trimmedExp to floorIso
                    }
                    val focus = if (memberCam.minFocusDistance <= 0.01f) {
                        0f
                    } else {
                        settings.focusDistance.coerceIn(0f, memberCam.minFocusDistance)
                    }
                    settings.copy(
                        exposureSeconds = matchedExp,
                        iso = matchedIso,
                        focusDistance = focus
                    )
                }

                // Switch physical sensor on the active viewfinder SurfaceTexture
                _state.value = IntervalometerState(
                    phase = IntervalometerPhase.CAPTURING,
                    currentFrame = stageIdx * settings.frameCount,
                    totalFrames = totalPlannedFrames,
                    goodFrames = totalGoodFrames,
                    failedFrames = totalFailedFrames,
                    estimatedRemainingSec = (orderedMembers.size - stageIdx) *
                        (settings.frameCount * memberSettings.exposureSeconds + 1.0f),
                    statusDetail = String.format(
                        Locale.US,
                        "Ativando lente %d/%d (%dmm f/%.1f)...",
                        stageIdx + 1,
                        orderedMembers.size,
                        eqMm,
                        memberCam.aperture
                    ),
                    warning = lastWarning
                )
                cameraController.switchCameraForSequence(memberCam, memberSettings)
                cameraController.pausePreviewForCapture()
                delay(120L)

                val camRawDir = File(rawDir, "cam_$stageIdx").apply { mkdirs() }
                val stageCaptured = mutableListOf<RawFrameCaptureResult>()
                var stageFailed = 0
                val expLabel = CameraStops.formatExposure(memberSettings.exposureSeconds)

                try {
                    if (settings.frameCount <= 1) {
                        _state.value = IntervalometerState(
                            phase = IntervalometerPhase.CAPTURING,
                            currentFrame = stageIdx * settings.frameCount + 1,
                            totalFrames = totalPlannedFrames,
                            goodFrames = totalGoodFrames,
                            failedFrames = totalFailedFrames,
                            estimatedRemainingSec = (orderedMembers.size - stageIdx) * memberSettings.exposureSeconds,
                            statusDetail = "Lente ${stageIdx + 1}/${orderedMembers.size} (${eqMm}mm): RAW 1/1 ($expLabel @ ISO ${memberSettings.iso})",
                            warning = lastWarning
                        )
                        val singleFile = File(camRawDir, "frame_0000.raw16")
                        val res = cameraController.captureSingleRawFrame(singleFile, memberSettings)
                        stageCaptured.add(res)
                        capturedAnyFrames = true
                    } else {
                        val (seqCaptured, seqFailed) = cameraController.captureRawSequence(
                            totalFrames = settings.frameCount,
                            settings = memberSettings,
                            maxConsecutiveFailures = MAX_CONSECUTIVE_FRAME_FAILURES,
                            fileForIndex = { idx ->
                                File(camRawDir, "frame_${idx.toString().padStart(4, '0')}.raw16")
                            },
                            onProgress = { curOneBased, goodInStage, failedInStage, warn ->
                                if (goodInStage > 0) capturedAnyFrames = true
                                if (warn != null) lastWarning = warn
                                val globalCur = stageIdx * settings.frameCount + curOneBased
                                val remInThis = (settings.frameCount - (curOneBased - 1)).coerceAtLeast(1)
                                val remOtherLenses = (orderedMembers.size - 1 - stageIdx).coerceAtLeast(0) * settings.frameCount
                                _state.value = IntervalometerState(
                                    phase = IntervalometerPhase.CAPTURING,
                                    currentFrame = globalCur,
                                    totalFrames = totalPlannedFrames,
                                    goodFrames = totalGoodFrames + goodInStage,
                                    failedFrames = totalFailedFrames + failedInStage,
                                    estimatedRemainingSec = (remInThis + remOtherLenses) * memberSettings.exposureSeconds,
                                    statusDetail = "Lente ${stageIdx + 1}/${orderedMembers.size} (${eqMm}mm): RAW $curOneBased/${settings.frameCount} ($expLabel @ ISO ${memberSettings.iso})",
                                    warning = lastWarning
                                )
                            }
                        )
                        stageCaptured.addAll(seqCaptured)
                        stageFailed = seqFailed
                        if (seqCaptured.isNotEmpty()) capturedAnyFrames = true
                    }
                } finally {
                    cameraController.resumePreviewAfterCapture(memberSettings)
                }

                totalGoodFrames += stageCaptured.size
                totalFailedFrames += stageFailed

                if (stageCaptured.isEmpty()) {
                    throw IllegalStateException("Nenhum frame RAW capturado na lente ${eqMm}mm (ID ${memberCam.cameraId}).")
                }

                val stageFirstMs = stageCaptured.first().exposureStartWallMs.takeIf { it > 0L }
                    ?: System.currentTimeMillis()
                val stageLast = stageCaptured.last()
                val stageEndMs = (stageLast.exposureStartWallMs.takeIf { it > 0L } ?: System.currentTimeMillis()) +
                    (stageLast.exposureNs / 1_000_000L).coerceAtLeast(0L)
                if (firstExposureStartMs == 0L || stageFirstMs < firstExposureStartMs) {
                    firstExposureStartMs = stageFirstMs
                }
                if (stageEndMs > lastExposureEndMs) {
                    lastExposureEndMs = stageEndMs
                }

                // Calibrate & stack this lens's RAW frames into its linear 16-bit TIFF layer
                val rawPaths = stageCaptured.map { it.rawFilePath }
                val perFrameBlack = FloatArray(stageCaptured.size * 4)
                val perFrameWhite = FloatArray(stageCaptured.size)
                val refFrame = stageCaptured[stageCaptured.size / 2]
                var refShadingMap: FloatArray? = refFrame.lensShadingMap
                var refShadingCols = refFrame.lensShadingCols
                var refShadingRows = refFrame.lensShadingRows

                for (i in stageCaptured.indices) {
                    val f = stageCaptured[i]
                    for (c in 0 until 4) {
                        perFrameBlack[i * 4 + c] = if (c < f.blackLevel.size) f.blackLevel[c] else 0f
                    }
                    perFrameWhite[i] = f.whiteLevel
                    if (refShadingMap == null && f.lensShadingMap != null) {
                        refShadingMap = f.lensShadingMap
                        refShadingCols = f.lensShadingCols
                        refShadingRows = f.lensShadingRows
                    }
                }

                val actualW = if (refFrame.width > 0) refFrame.width else memberCam.rawSize.width
                val actualH = if (refFrame.height > 0) refFrame.height else memberCam.rawSize.height
                val centralExpNs = if (refFrame.exposureNs > 0L) {
                    refFrame.exposureNs
                } else {
                    (memberSettings.exposureSeconds.toDouble() * 1_000_000_000.0).roundToLong()
                }
                val centralIso = if (refFrame.iso > 0) refFrame.iso else memberSettings.iso

                val matchingDark = darkLibraryManager.findMatchingMasterDark(
                    cameraId = memberCam.cameraId,
                    exposureNs = centralExpNs,
                    iso = centralIso,
                    width = actualW,
                    height = actualH
                )

                val layerWorkDir = File(workDir, "stack_$stageIdx").apply { mkdirs() }
                val layerTiff = File(workDir, "layer_${stageIdx}_linear.tiff")
                val layerPreview = File(workDir, "layer_${stageIdx}_preview.jpg")
                val layerMetrics = FloatArray(6)
                val progressBase = (stageIdx.toFloat() / orderedMembers.size) * 0.68f
                val progressSpan = 0.68f / orderedMembers.size

                NativeStackerBridge.nativeResetCancel()
                val alignedInStage = withContext(Dispatchers.Default) {
                    val cb = StackProgressCallback { stage, p, detail ->
                        _state.value = _state.value.copy(
                            phase = IntervalometerPhase.STACKING,
                            stackingStage = stage,
                            stackingProgress = (progressBase + p.coerceIn(0f, 1f) * progressSpan).coerceIn(0.02f, 0.70f),
                            statusDetail = "[${eqMm}mm] $detail"
                        )
                    }
                    NativeStackerBridge.nativeStackSession(
                        rawFramePaths = rawPaths.toTypedArray(),
                        workDir = layerWorkDir.absolutePath,
                        outputTiffPath = layerTiff.absolutePath,
                        outputPreviewJpgPath = layerPreview.absolutePath,
                        width = actualW,
                        height = actualH,
                        cfaPattern = memberCam.cfaPattern,
                        blackLevel = memberCam.blackLevel,
                        whiteLevel = memberCam.whiteLevel,
                        perFrameBlackLevels = perFrameBlack,
                        perFrameWhiteLevels = perFrameWhite,
                        lensShadingMap = refShadingMap,
                        lensShadingCols = refShadingCols,
                        lensShadingRows = refShadingRows,
                        wbGainsRgb = memberCam.daylightWbGains,
                        colorMatrixRgb = memberCam.cameraToLinearSrgbMatrix,
                        masterDarkPath = matchingDark?.rawFilePath,
                        masterDarkBlackLevel = matchingDark?.blackLevelArray,
                        stretchMode = settings.stretchMode.nativeCode,
                        sigmaKappa = settings.sigmaKappa,
                        sigmaIterations = 2,
                        outMetrics = layerMetrics,
                        progressCallback = cb
                    )
                }

                layerWorkDir.deleteRecursively()
                runCatching { layerPreview.delete() }

                if (alignedInStage == -3 || layerMetrics[5] > 0.5f) {
                    throw CancellationException("Empilhamento multi-câmera cancelado pelo usuário")
                }
                if (alignedInStage <= 0 || !layerTiff.exists() || layerTiff.length() == 0L) {
                    throw IllegalStateException("Falha ao empilhar camada RAW da lente ${eqMm}mm (código $alignedInStage).")
                }

                // Reclaim raw storage for this lens immediately once its 16-bit linear TIFF is verified
                camRawDir.deleteRecursively()

                val layerExpSec = centralExpNs / 1_000_000_000.0
                val layerSkipped = (stageCaptured.size - alignedInStage).coerceAtLeast(layerMetrics[1].toInt().coerceAtLeast(0))
                preparedLayers.add(
                    PreparedLayer(
                        tiffPath = layerTiff.absolutePath,
                        focalMm = refFrame.focalLengthMm.takeIf { it > 0.5f } ?: memberCam.focalLengthMm,
                        sensorWidthMm = memberCam.sensorWidthMm,
                        sensorHeightMm = memberCam.sensorHeightMm,
                        sensorOrientation = memberCam.sensorOrientation,
                        alignedCount = alignedInStage,
                        skippedCount = layerSkipped,
                        starCount = layerMetrics[2].toInt().coerceAtLeast(0),
                        fwhmPx = layerMetrics[3].toDouble().takeIf { it.isFinite() && it > 0.0 },
                        darkSubtracted = layerMetrics[4] > 0.5f,
                        integrationSec = layerExpSec * alignedInStage,
                        centralExpSec = layerExpSec,
                        centralIso = centralIso
                    )
                )
            }

            val pointingSnapshot = telemetryCollector.finishCaptureAveraging()

            // 4. Native C++ Multi-Camera Wide-FOV + High-Resolution-Center Fusion
            val outputTiff = File(sessionDir, "stacked_linear.tiff")
            val outputPreview = File(sessionDir, "preview_stretched.jpg")
            val fusionMetrics = FloatArray(6)

            _state.value = IntervalometerState(
                phase = IntervalometerPhase.STACKING,
                currentFrame = totalGoodFrames,
                totalFrames = totalPlannedFrames,
                goodFrames = totalGoodFrames,
                failedFrames = totalFailedFrames,
                stackingStage = "MULTI_CAM_FUSION",
                stackingProgress = 0.70f,
                statusDetail = "Alinhando e fundindo campo amplo + centro HD (${preparedLayers.size} lentes)...",
                warning = lastWarning
            )

            NativeStackerBridge.nativeResetCancel()
            val fusedOk = withContext(Dispatchers.Default) {
                val cb = StackProgressCallback { stage, p, detail ->
                    _state.value = _state.value.copy(
                        phase = IntervalometerPhase.STACKING,
                        stackingStage = stage,
                        stackingProgress = (0.70f + p.coerceIn(0f, 1f) * 0.30f).coerceIn(0.70f, 0.99f),
                        statusDetail = detail
                    )
                }
                NativeStackerBridge.nativeFuseMultiCameraTiffs(
                    layerTiffPaths = preparedLayers.map { it.tiffPath }.toTypedArray(),
                    focalLengthsMm = preparedLayers.map { it.focalMm }.toFloatArray(),
                    sensorWidthsMm = preparedLayers.map { it.sensorWidthMm }.toFloatArray(),
                    sensorHeightsMm = preparedLayers.map { it.sensorHeightMm }.toFloatArray(),
                    sensorOrientations = preparedLayers.map { it.sensorOrientation }.toIntArray(),
                    outputTiffPath = outputTiff.absolutePath,
                    outputPreviewJpgPath = outputPreview.absolutePath,
                    stretchMode = settings.stretchMode.nativeCode,
                    outMetrics = fusionMetrics,
                    progressCallback = cb
                )
            }

            if (!fusedOk || !outputTiff.exists() || outputTiff.length() == 0L || !outputPreview.exists()) {
                throw IllegalStateException("Falha na fusão multi-câmera nativa C++.")
            }

            rawDir.deleteRecursively()
            workDir.deleteRecursively()

            val outW = fusionMetrics[0].toInt().takeIf { it > 0 } ?: widest.rawSize.width
            val outH = fusionMetrics[1].toInt().takeIf { it > 0 } ?: widest.rawSize.height
            val fusedLayerCount = fusionMetrics[2].toInt().coerceAtLeast(1)
            val alignInliers = fusionMetrics[3].toInt().coerceAtLeast(0)
            val fusedStars = maxOf(
                fusionMetrics[4].toInt().coerceAtLeast(0),
                preparedLayers.maxOf { it.starCount }
            )
            val fusedFwhm = fusionMetrics[5].toDouble().takeIf { it.isFinite() && it > 0.0 }
                ?: preparedLayers.last().fwhmPx

            val totalAligned = preparedLayers.sumOf { it.alignedCount }
            val totalSkipped = preparedLayers.sumOf { it.skippedCount }
            val totalIntegrationSec = preparedLayers.sumOf { it.integrationSec }
            val anyDark = preparedLayers.any { it.darkSubtracted }

            val wideLayer = preparedLayers.first()
            val fovH = CelestialTelemetryCollector.computeFovDeg(
                widest.sensorWidthMm.toDouble(),
                wideLayer.focalMm.toDouble()
            )
            val fovV = CelestialTelemetryCollector.computeFovDeg(
                widest.sensorHeightMm.toDouble(),
                wideLayer.focalMm.toDouble()
            )

            val midMs = if (firstExposureStartMs > 0L && lastExposureEndMs >= firstExposureStartMs) {
                (firstExposureStartMs + lastExposureEndMs) / 2L
            } else {
                System.currentTimeMillis()
            }
            val startIso = formatIsoUtc(firstExposureStartMs.takeIf { it > 0L } ?: midMs)
            val endIso = formatIsoUtc(lastExposureEndMs.takeIf { it > 0L } ?: midMs)
            val midIso = formatIsoUtc(midMs)

            val isLikelyNightExposure = wideLayer.centralExpSec >= 0.35 || wideLayer.centralIso >= 400
            val qualityWarning = when {
                fusedLayerCount < preparedLayers.size ->
                    "Apenas $fusedLayerCount/${preparedLayers.size} lentes puderam ser fundidas geometricamente."
                isLikelyNightExposure && fusedFwhm != null && fusedFwhm > 7.5 ->
                    String.format(Locale.US, "Atenção ao foco: FWHM mediano de %.1f px.", fusedFwhm)
                else -> null
            }

            val combinedCameraId = orderedMembers.joinToString("+") { it.cameraId }
            val effectivePitchUm = if (outW > 0 && widest.sensorWidthMm > 0f) {
                widest.sensorWidthMm * 1000.0 / outW
            } else {
                widest.pixelPitchUm
            }

            val telemetry = AstroTelemetryPayload(
                captureId = captureId,
                timestampUtc = midIso,
                device = DeviceInfo(
                    manufacturer = Build.MANUFACTURER,
                    model = Build.MODEL,
                    sensorOrientationDeg = widest.sensorOrientation,
                    cameraId = combinedCameraId
                ),
                location = LocationTelemetry(
                    latitude = pointingSnapshot.latitude,
                    longitude = pointingSnapshot.longitude,
                    altitudeM = pointingSnapshot.altitudeM,
                    accuracyM = pointingSnapshot.gpsAccuracyM,
                    gpsFix = pointingSnapshot.hasGpsFix,
                    fixAgeSec = pointingSnapshot.fixAgeSec
                ),
                pointing = PointingTelemetry(
                    azimuthTrueDeg = pointingSnapshot.azimuthTrueDeg,
                    altitudeDeg = pointingSnapshot.altitudeDeg,
                    rollDeg = pointingSnapshot.rollDeg,
                    sensorAccuracy = pointingSnapshot.sensorAccuracyWorst,
                    azimuthStdDeg = pointingSnapshot.azimuthStdDeg,
                    altitudeStdDeg = pointingSnapshot.altitudeStdDeg,
                    sensorAccuracyWorst = pointingSnapshot.sensorAccuracyWorst,
                    magnetometerAccuracyWorst = pointingSnapshot.magnetometerAccuracyWorst,
                    headingAccuracyDeg = pointingSnapshot.headingAccuracyDeg,
                    compassOffsetAppliedDeg = pointingSnapshot.compassOffsetAppliedDeg,
                    altitudeOffsetAppliedDeg = pointingSnapshot.altitudeOffsetAppliedDeg,
                    rollOffsetAppliedDeg = pointingSnapshot.rollOffsetAppliedDeg,
                    magneticDeclinationDeg = pointingSnapshot.magneticDeclinationDeg,
                    sampleCount = pointingSnapshot.sampleCount
                ),
                optics = OpticsTelemetry(
                    focalLengthMm = wideLayer.focalMm.toDouble(),
                    sensorWidthMm = widest.sensorWidthMm.toDouble(),
                    sensorHeightMm = widest.sensorHeightMm.toDouble(),
                    fovHorizontalDeg = fovH,
                    fovVerticalDeg = fovV,
                    aperture = orderedMembers.minOf { it.aperture }.toDouble(),
                    focalLength35mmEquiv = widest.focalLength35mm(wideLayer.focalMm.toDouble()),
                    pixelPitchUm = effectivePitchUm
                ),
                stackInfo = StackInfoTelemetry(
                    frameCount = totalAligned,
                    singleExposureSec = wideLayer.centralExpSec,
                    totalIntegrationSec = totalIntegrationSec,
                    iso = wideLayer.centralIso,
                    sigmaKappa = settings.sigmaKappa.toDouble(),
                    framesRequested = totalPlannedFrames,
                    framesAligned = totalAligned,
                    framesSkipped = totalSkipped,
                    framesFailedCapture = totalFailedFrames,
                    starCount = fusedStars,
                    fwhmPx = fusedFwhm,
                    exposureStartUtc = startIso,
                    exposureEndUtc = endIso,
                    darkSubtracted = anyDark,
                    stackMode = "multi_cam_fov_fusion"
                ),
                image = ImageTelemetry(width = outW, height = outH),
                appVersion = BuildConfig.VERSION_NAME
            )

            val telemetryFile = File(sessionDir, "telemetry.json")
            telemetryFile.writeText(TelemetryJson.writer.encodeToString(telemetry))

            _state.value = IntervalometerState(
                phase = IntervalometerPhase.COMPLETED,
                currentFrame = totalAligned,
                totalFrames = totalPlannedFrames,
                goodFrames = totalGoodFrames,
                failedFrames = totalFailedFrames,
                stackingProgress = 1f,
                statusDetail = buildString {
                    append("Fusão ${outW}×${outH}: $totalAligned/$totalPlannedFrames RAWs ($fusedLayerCount lentes")
                    if (alignInliers > 0) append(" • $alignInliers vínculos")
                    append(")")
                    if (anyDark) append(" • Dark")
                    if (fusedStars > 0) append(" • $fusedStars estrelas")
                },
                warning = qualityWarning
            )

            return CaptureSessionRecord(
                captureId = captureId,
                sessionDirPath = sessionDir.absolutePath,
                tiffPath = outputTiff.absolutePath,
                previewJpgPath = outputPreview.absolutePath,
                telemetryJsonPath = telemetryFile.absolutePath,
                telemetry = telemetry,
                alignedFrames = totalAligned,
                skippedFrames = totalSkipped,
                stretchMode = settings.stretchMode,
                previewVersion = System.currentTimeMillis(),
                qualityWarning = qualityWarning,
                calibrationApplied = useSavedPerLensProfiles
            )
        } catch (ce: CancellationException) {
            NativeStackerBridge.nativeRequestCancel()
            cameraController.resumePreviewAfterCapture(settings)
            workDir.deleteRecursively()
            if (!capturedAnyFrames) {
                sessionDir.deleteRecursively()
            } else {
                writeIncompleteMarker(sessionDir, totalPlannedFrames, "Fusão multi-câmera cancelada pelo usuário.")
            }
            _state.value = IntervalometerState(
                phase = IntervalometerPhase.IDLE,
                statusDetail = "Fusão multi-câmera cancelada."
            )
            throw ce
        } catch (e: Exception) {
            cameraController.resumePreviewAfterCapture(settings)
            workDir.deleteRecursively()
            if (!capturedAnyFrames) {
                sessionDir.deleteRecursively()
            }
            _state.value = IntervalometerState(
                phase = IntervalometerPhase.ERROR,
                statusDetail = e.message ?: "Erro na fusão multi-câmera",
                warning = e.message
            )
            throw e
        } finally {
            // Restore wide-FOV framing viewfinder camera
            runCatching {
                cameraController.switchCameraForSequence(fusionCaps, settings)
            }
        }
    }

    /**
     * Captures N dark frames (lens covered, identical exposure & ISO) and builds a median
     * Master Dark RAW16 saved in DarkLibraryManager keyed by (cameraId, exposureNs, iso).
     */
    suspend fun runDarkSession(
        caps: CameraCapabilitiesInfo,
        settings: CaptureSettings,
        darkFrameCount: Int = 9
    ): MasterDarkRecord {
        val count = darkFrameCount.coerceIn(3, 25)
        val diskEst = DiskSpaceChecker.estimateForSession(
            context = context,
            frameCount = count + 1,
            width = caps.rawSize.width,
            height = caps.rawSize.height
        )
        if (!diskEst.hasEnoughToStart) {
            throw IllegalStateException(diskEst.warningMessage ?: "Espaço insuficiente para capturar darks.")
        }

        val tempDir = File(context.filesDir, "darks_tmp_${System.currentTimeMillis()}").apply { mkdirs() }
        val expLabel = CameraStops.formatExposure(settings.exposureSeconds)

        try {
            val countdown = maxOf(5, settings.countdownSeconds)
            for (sec in countdown downTo 1) {
                _state.value = IntervalometerState(
                    phase = IntervalometerPhase.COUNTDOWN,
                    isDarkSession = true,
                    countdownRemainingSec = sec,
                    totalFrames = count,
                    estimatedRemainingSec = sec + count * settings.exposureSeconds,
                    statusDetail = "Tampe a lente! Capturando darks em ${sec}s..."
                )
                delay(1000L)
            }

            cameraController.pausePreviewForCapture()
            delay(120L)

            val captured = mutableListOf<RawFrameCaptureResult>()
            var failed = 0
            try {
                val (seqCaptured, seqFailed) = cameraController.captureRawSequence(
                    totalFrames = count,
                    settings = settings,
                    maxConsecutiveFailures = MAX_CONSECUTIVE_FRAME_FAILURES,
                    fileForIndex = { i ->
                        File(tempDir, "dark_${i.toString().padStart(3, '0')}.raw16")
                    },
                    onProgress = { curOneBased, goodSoFar, failedSoFar, _ ->
                        _state.value = IntervalometerState(
                            phase = IntervalometerPhase.CAPTURING,
                            isDarkSession = true,
                            currentFrame = curOneBased,
                            totalFrames = count,
                            goodFrames = goodSoFar,
                            failedFrames = failedSoFar,
                            estimatedRemainingSec = (count - (curOneBased - 1)).coerceAtLeast(1) * settings.exposureSeconds,
                            statusDetail = "Capturando Dark $curOneBased/$count ($expLabel @ ISO ${settings.iso})"
                        )
                    }
                )
                captured.addAll(seqCaptured)
                failed = seqFailed
            } finally {
                cameraController.resumePreviewAfterCapture(settings)
            }

            if (captured.size < 3) {
                throw IllegalStateException("Darks insuficientes: apenas ${captured.size}/$count capturados (mínimo 3).")
            }

            val first = captured.first()
            val w = if (first.width > 0) first.width else caps.rawSize.width
            val h = if (first.height > 0) first.height else caps.rawSize.height
            val expNs = if (first.exposureNs > 0L) {
                first.exposureNs
            } else {
                (settings.exposureSeconds.toDouble() * 1_000_000_000.0).roundToLong()
            }
            val iso = if (first.iso > 0) first.iso else settings.iso

            // Mean black level across captured dark frames
            val meanBl = FloatArray(4) { c ->
                captured.map { it.blackLevel.getOrElse(c) { 0f }.toDouble() }.average().toFloat()
            }

            _state.value = IntervalometerState(
                phase = IntervalometerPhase.STACKING,
                isDarkSession = true,
                currentFrame = captured.size,
                totalFrames = count,
                stackingStage = "MASTER_DARK",
                stackingProgress = 0.5f,
                statusDetail = "Calculando mediana de ${captured.size} darks..."
            )

            val outTmp = File(tempDir, "master_dark.raw16")
            NativeStackerBridge.nativeResetCancel()
            val ok = withContext(Dispatchers.Default) {
                NativeStackerBridge.nativeBuildMasterDark(
                    darkFramePaths = captured.map { it.rawFilePath }.toTypedArray(),
                    width = w,
                    height = h,
                    outputPath = outTmp.absolutePath
                )
            }
            if (!ok || !outTmp.exists()) {
                throw IllegalStateException("Falha ao construir Master Dark.")
            }

            val saved = darkLibraryManager.saveMasterDark(
                cameraId = caps.cameraId,
                exposureNs = expNs,
                iso = iso,
                width = w,
                height = h,
                blackLevel = meanBl,
                frameCount = captured.size,
                rawFile = outTmp
            )

            _state.value = IntervalometerState(
                phase = IntervalometerPhase.COMPLETED,
                isDarkSession = true,
                currentFrame = captured.size,
                totalFrames = count,
                stackingProgress = 1f,
                statusDetail = "Master Dark salvo (${captured.size} frames • $expLabel @ ISO $iso)."
            )
            return saved
        } catch (ce: CancellationException) {
            NativeStackerBridge.nativeRequestCancel()
            cameraController.resumePreviewAfterCapture(settings)
            _state.value = IntervalometerState(
                phase = IntervalometerPhase.IDLE,
                statusDetail = "Captura de darks cancelada."
            )
            throw ce
        } catch (e: Exception) {
            cameraController.resumePreviewAfterCapture(settings)
            _state.value = IntervalometerState(
                phase = IntervalometerPhase.ERROR,
                isDarkSession = true,
                statusDetail = e.message ?: "Erro ao capturar darks"
            )
            throw e
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun writeIncompleteMarker(sessionDir: File, frameCount: Int, reason: String) {
        runCatching {
            File(sessionDir, "incomplete.txt").writeText("$frameCount|$reason")
        }
    }

    private fun formatIsoUtc(epochMs: Long): String =
        DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(epochMs).atOffset(ZoneOffset.UTC))

    fun resetState() {
        _state.value = IntervalometerState()
    }
}
