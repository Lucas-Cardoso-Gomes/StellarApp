package com.astrostacker.camera

import android.content.Context
import android.os.Build
import android.util.Log
import com.astrostacker.BuildConfig
import com.astrostacker.data.model.AstroTelemetryPayload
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
import com.astrostacker.storage.FlatLibraryManager
import com.astrostacker.storage.MasterDarkRecord
import com.astrostacker.storage.MasterFlatRecord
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
    private val darkLibraryManager: DarkLibraryManager,
    private val flatLibraryManager: FlatLibraryManager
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
        settings: CaptureSettings,
        ignoreStorageWarning: Boolean = false
    ): CaptureSessionRecord {
        // 0. Pre-flight disk space check (block if insufficient space for RAW + output, unless ignored)
        val diskEst = DiskSpaceChecker.estimateForSession(
            context = context,
            frameCount = settings.frameCount,
            width = caps.rawSize.width,
            height = caps.rawSize.height
        )
        if (!diskEst.hasEnoughToStart && !ignoreStorageWarning) {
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

                        val (hasSpace, availNow) = DiskSpaceChecker.hasSpaceForNextFrame(
                            context = context,
                            width = caps.rawSize.width,
                            height = caps.rawSize.height
                        )
                        if (!hasSpace) {
                            lastFrameWarning = "Armazenamento quase cheio (${DiskSpaceChecker.formatMb(availNow)} livres) — encerrando com ${capturedFrames.size} frame(s)."
                            Log.w(TAG, lastFrameWarning!!)
                            break
                        }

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
                            shouldStopBeforeNext = {
                                val (hasSpace, availNow) = DiskSpaceChecker.hasSpaceForNextFrame(
                                    context = context,
                                    width = caps.rawSize.width,
                                    height = caps.rawSize.height
                                )
                                if (!hasSpace) {
                                    "Armazenamento quase cheio (${DiskSpaceChecker.formatMb(availNow)} livres) — salvando frames já capturados."
                                } else {
                                    null
                                }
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

            // Look up matching Master Dark & Master Flat for this camera
            val matchingDark = darkLibraryManager.findMatchingMasterDark(
                cameraId = caps.cameraId,
                exposureNs = centralExpNs,
                iso = centralIso,
                width = actualWidth,
                height = actualHeight
            )
            val matchingFlat = flatLibraryManager.findMatchingMasterFlat(
                cameraId = caps.cameraId,
                width = actualWidth,
                height = actualHeight
            )

            // 4. Offline C++ NDK RAW calibration, dark subtraction, flat-fielding, star alignment, Sigma Clipping & render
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
                    if (matchingDark != null) append(" + Dark")
                    if (matchingFlat != null) append(" + Flat")
                },
                warning = lastFrameWarning
            )

            val outMetrics = FloatArray(7)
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
                    masterFlatPath = matchingFlat?.flatFilePath,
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
            val flatApplied = outMetrics[6] > 0.5f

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
                    flatApplied = flatApplied,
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
                    if (darkSubtracted) append(" • Dark")
                    if (flatApplied) append(" • Flat")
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
     * Captures N dark frames (lens covered, identical exposure & ISO) and builds a median
     * Master Dark RAW16 saved in DarkLibraryManager keyed by (cameraId, exposureNs, iso).
     */
    suspend fun runDarkSession(
        caps: CameraCapabilitiesInfo,
        settings: CaptureSettings,
        darkFrameCount: Int = 9,
        ignoreStorageWarning: Boolean = false
    ): MasterDarkRecord {
        val count = darkFrameCount.coerceIn(3, 25)
        val diskEst = DiskSpaceChecker.estimateForSession(
            context = context,
            frameCount = count + 1,
            width = caps.rawSize.width,
            height = caps.rawSize.height
        )
        if (!diskEst.hasEnoughToStart && !ignoreStorageWarning) {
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

    /**
     * Captures N flat-field frames at base ISO with automatic exposure targeting (~50% linear ADU
     * in the center, zero clipping) and builds a per-Bayer-channel center-normalized Master Flat
     * gain map saved in FlatLibraryManager keyed by (cameraId, width, height).
     * Eliminates circular lens vignetting and dust donuts without shifting white balance.
     */
    suspend fun runFlatSession(
        caps: CameraCapabilitiesInfo,
        settings: CaptureSettings,
        flatFrameCount: Int = 15,
        ignoreStorageWarning: Boolean = false
    ): MasterFlatRecord {
        val count = flatFrameCount.coerceIn(5, 30)
        val diskEst = DiskSpaceChecker.estimateForSession(
            context = context,
            frameCount = count + 2,
            width = caps.rawSize.width,
            height = caps.rawSize.height
        )
        if (!diskEst.hasEnoughToStart && !ignoreStorageWarning) {
            throw IllegalStateException(diskEst.warningMessage ?: "Espaço insuficiente para capturar flats.")
        }

        val tempDir = File(context.filesDir, "flats_tmp_${System.currentTimeMillis()}").apply { mkdirs() }
        val baseIso = caps.isoRange.first.coerceAtLeast(25)
        val minExp = caps.minExposureSeconds.coerceAtLeast(1f / 8000f)
        val maxFlatExp = minOf(2.0f, caps.maxExposureSeconds).coerceAtLeast(minExp)

        try {
            val countdown = maxOf(3, settings.countdownSeconds)
            for (sec in countdown downTo 1) {
                _state.value = IntervalometerState(
                    phase = IntervalometerPhase.COUNTDOWN,
                    isFlatSession = true,
                    countdownRemainingSec = sec,
                    totalFrames = count,
                    estimatedRemainingSec = sec + count * 0.25f,
                    statusDetail = "Aponte para luz branca uniforme (tela/tecido/céu)! Flats em ${sec}s..."
                )
                delay(1000L)
            }

            cameraController.pausePreviewForCapture()
            delay(120L)

            var flatExpSec = (1f / 60f).coerceIn(minExp, maxFlatExp)
            var flatSettings = settings.copy(
                exposureSeconds = flatExpSec,
                iso = baseIso,
                focusDistance = settings.focusDistance.coerceIn(0f, caps.minFocusDistance.coerceAtLeast(0f)),
                allowExtendedExposure = false
            )

            val captured = mutableListOf<RawFrameCaptureResult>()
            try {
                // Phase 1: Automatic linear ADU exposure targeting (sweet spot: 35%..65%, <2% saturated)
                val probeFile = File(tempDir, "flat_probe.raw16")
                val probeStats = FloatArray(2)
                var lastCenterNorm = 0f
                var lastSatPct = 0f

                for (attempt in 1..6) {
                    _state.value = IntervalometerState(
                        phase = IntervalometerPhase.CAPTURING,
                        isFlatSession = true,
                        currentFrame = 0,
                        totalFrames = count,
                        statusDetail = String.format(
                            Locale.US,
                            "Ajustando exposição do Flat (%d/6): %s @ ISO %d...",
                            attempt,
                            CameraStops.formatExposure(flatExpSec),
                            baseIso
                        )
                    )
                    flatSettings = flatSettings.copy(exposureSeconds = flatExpSec, iso = baseIso)
                    val probeRes = cameraController.captureSingleRawFrame(probeFile, flatSettings)
                    val pw = if (probeRes.width > 0) probeRes.width else caps.rawSize.width
                    val ph = if (probeRes.height > 0) probeRes.height else caps.rawSize.height
                    val measured = withContext(Dispatchers.Default) {
                        NativeStackerBridge.nativeMeasureFlatExposure(
                            rawPath = probeRes.rawFilePath,
                            width = pw,
                            height = ph,
                            blackLevel = probeRes.blackLevel,
                            whiteLevel = probeRes.whiteLevel,
                            outStats = probeStats
                        )
                    }
                    runCatching { probeFile.delete() }
                    if (!measured) continue

                    lastCenterNorm = probeStats[0]
                    lastSatPct = probeStats[1]
                    Log.i(
                        TAG,
                        "Flat probe #$attempt (${CameraStops.formatExposure(flatExpSec)} @ ISO $baseIso): " +
                            "centerNorm=${String.format(Locale.US, "%.1f%%", lastCenterNorm * 100f)}, " +
                            "sat=${String.format(Locale.US, "%.2f%%", lastSatPct)}"
                    )

                    if (lastCenterNorm in 0.32f..0.68f && lastSatPct < 2.0f) {
                        break
                    }

                    val nextExp = when {
                        lastSatPct >= 25.0f -> flatExpSec / 5.0f
                        lastSatPct >= 2.0f || lastCenterNorm >= 0.82f -> flatExpSec / 2.8f
                        lastCenterNorm < 0.015f -> flatExpSec * 8.0f
                        else -> flatExpSec * (0.50f / lastCenterNorm.coerceAtLeast(0.015f)).coerceIn(0.20f, 6.0f)
                    }.coerceIn(minExp, maxFlatExp)

                    if (abs(nextExp - flatExpSec) / flatExpSec.coerceAtLeast(1e-6f) < 0.04f) {
                        // Hit exposure clamp
                        break
                    }
                    flatExpSec = nextExp
                }

                if (lastCenterNorm < 0.04f) {
                    throw IllegalStateException(
                        "Luz muito fraca para Flat (${(lastCenterNorm * 100f).roundToInt()}% do sinal). " +
                            "Aponte para uma tela branca brilhante ou céu claro difuso com pano/papel branco."
                    )
                }
                if (lastSatPct > 15.0f) {
                    throw IllegalStateException(
                        "Luz muito forte/estourada para Flat (${lastSatPct.roundToInt()}% saturado). " +
                            "Reduza o brilho da tela ou adicione outra camada de papel/tecido branco."
                    )
                }

                // Phase 2: Capture N identical flat frames at the locked exposure & base ISO
                flatSettings = flatSettings.copy(exposureSeconds = flatExpSec, iso = baseIso)
                val expLabel = CameraStops.formatExposure(flatExpSec)
                val (seqCaptured, _) = cameraController.captureRawSequence(
                    totalFrames = count,
                    settings = flatSettings,
                    maxConsecutiveFailures = MAX_CONSECUTIVE_FRAME_FAILURES,
                    fileForIndex = { i ->
                        File(tempDir, "flat_${i.toString().padStart(3, '0')}.raw16")
                    },
                    onProgress = { curOneBased, goodSoFar, failedSoFar, _ ->
                        _state.value = IntervalometerState(
                            phase = IntervalometerPhase.CAPTURING,
                            isFlatSession = true,
                            currentFrame = curOneBased,
                            totalFrames = count,
                            goodFrames = goodSoFar,
                            failedFrames = failedSoFar,
                            estimatedRemainingSec = (count - (curOneBased - 1)).coerceAtLeast(1) * maxOf(flatExpSec, 0.15f),
                            statusDetail = "Capturando Flat $curOneBased/$count ($expLabel @ ISO $baseIso)"
                        )
                    }
                )
                captured.addAll(seqCaptured)
            } finally {
                cameraController.resumePreviewAfterCapture(settings)
            }

            if (captured.size < 3) {
                throw IllegalStateException("Flats insuficientes: apenas ${captured.size}/$count capturados (mínimo 3).")
            }

            val first = captured.first()
            val w = if (first.width > 0) first.width else caps.rawSize.width
            val h = if (first.height > 0) first.height else caps.rawSize.height
            val expNs = if (first.exposureNs > 0L) {
                first.exposureNs
            } else {
                (flatExpSec.toDouble() * 1_000_000_000.0).roundToLong()
            }
            val actualIso = if (first.iso > 0) first.iso else baseIso

            val perFrameBl = FloatArray(captured.size * 4)
            val perFrameWl = FloatArray(captured.size)
            for (i in captured.indices) {
                val f = captured[i]
                for (c in 0 until 4) {
                    perFrameBl[i * 4 + c] = f.blackLevel.getOrElse(c) { 0f }
                }
                perFrameWl[i] = f.whiteLevel
            }

            _state.value = IntervalometerState(
                phase = IntervalometerPhase.STACKING,
                isFlatSession = true,
                currentFrame = captured.size,
                totalFrames = count,
                stackingStage = "MASTER_FLAT",
                stackingProgress = 0.5f,
                statusDetail = "Gerando mapa Master Flat (${captured.size} frames)..."
            )

            val outTmp = File(tempDir, "master_flat.flat16")
            val flatMetrics = FloatArray(4)
            NativeStackerBridge.nativeResetCancel()
            val ok = withContext(Dispatchers.Default) {
                NativeStackerBridge.nativeBuildMasterFlat(
                    flatFramePaths = captured.map { it.rawFilePath }.toTypedArray(),
                    width = w,
                    height = h,
                    perFrameBlackLevels = perFrameBl,
                    perFrameWhiteLevels = perFrameWl,
                    outputPath = outTmp.absolutePath,
                    outMetrics = flatMetrics
                )
            }
            if (!ok || !outTmp.exists()) {
                throw IllegalStateException("Falha ao construir Master Flat.")
            }

            val centerNorm = flatMetrics[0]
            val cornerRatio = flatMetrics[1]
            val maxGain = flatMetrics[2]

            val saved = flatLibraryManager.saveMasterFlat(
                cameraId = caps.cameraId,
                width = w,
                height = h,
                frameCount = captured.size,
                exposureNs = expNs,
                iso = actualIso,
                focusDistance = flatSettings.focusDistance,
                centerMedianNorm = centerNorm,
                cornerToCenterRatio = cornerRatio,
                maxGain = maxGain,
                flatFile = outTmp
            )

            _state.value = IntervalometerState(
                phase = IntervalometerPhase.COMPLETED,
                isFlatSession = true,
                currentFrame = captured.size,
                totalFrames = count,
                stackingProgress = 1f,
                statusDetail = String.format(
                    Locale.US,
                    "Master Flat salvo (%d× • bordas %.0f%% → ganho máx %.2f×).",
                    captured.size,
                    cornerRatio * 100f,
                    maxGain
                )
            )
            return saved
        } catch (ce: CancellationException) {
            NativeStackerBridge.nativeRequestCancel()
            cameraController.resumePreviewAfterCapture(settings)
            _state.value = IntervalometerState(
                phase = IntervalometerPhase.IDLE,
                statusDetail = "Captura de flats cancelada."
            )
            throw ce
        } catch (e: Exception) {
            cameraController.resumePreviewAfterCapture(settings)
            _state.value = IntervalometerState(
                phase = IntervalometerPhase.ERROR,
                isFlatSession = true,
                statusDetail = e.message ?: "Erro ao capturar flats"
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
