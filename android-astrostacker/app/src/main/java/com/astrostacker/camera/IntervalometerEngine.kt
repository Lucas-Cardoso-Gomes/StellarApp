package com.astrostacker.camera

import android.content.Context
import android.os.Build
import com.astrostacker.data.model.AstroTelemetryPayload
import com.astrostacker.data.model.CameraCapabilitiesInfo
import com.astrostacker.data.model.CaptureSessionRecord
import com.astrostacker.data.model.CaptureSettings
import com.astrostacker.data.model.DeviceInfo
import com.astrostacker.data.model.IntervalometerPhase
import com.astrostacker.data.model.IntervalometerState
import com.astrostacker.data.model.LocationTelemetry
import com.astrostacker.data.model.OpticsTelemetry
import com.astrostacker.data.model.PointingTelemetry
import com.astrostacker.data.model.StackInfoTelemetry
import com.astrostacker.nativebridge.NativeStackerBridge
import com.astrostacker.nativebridge.StackProgressCallback
import com.astrostacker.sensors.CelestialTelemetryCollector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

class IntervalometerEngine(
    private val context: Context,
    private val cameraController: ManualCameraController,
    private val telemetryCollector: CelestialTelemetryCollector
) {
    private val _state = MutableStateFlow(IntervalometerState())
    val state: StateFlow<IntervalometerState> = _state.asStateFlow()

    private val json = Json { prettyPrint = true; encodeDefaults = true }

    suspend fun runSession(
        caps: CameraCapabilitiesInfo,
        settings: CaptureSettings
    ): CaptureSessionRecord {
        val captureId = UUID.randomUUID().toString()
        val sessionsRoot = File(context.filesDir, "sessions").apply { mkdirs() }
        val sessionDir = File(sessionsRoot, captureId).apply { mkdirs() }
        val rawDir = File(sessionDir, "raw").apply { mkdirs() }
        val workDir = File(sessionDir, "work").apply { mkdirs() }

        try {
            // 1. Tripod stabilization countdown
            for (sec in settings.countdownSeconds downTo 1) {
                _state.value = IntervalometerState(
                    phase = IntervalometerPhase.COUNTDOWN,
                    countdownRemainingSec = sec,
                    totalFrames = settings.frameCount,
                    estimatedRemainingSec = sec + settings.frameCount * settings.exposureSeconds,
                    statusDetail = "Estabilizando tripé... ${sec}s"
                )
                delay(1000L)
            }

            // Refresh GPS fix right before acquisition
            telemetryCollector.refreshLocation()

            val rawPaths = mutableListOf<String>()
            val middleFrameIdx = settings.frameCount / 2
            var centralFocalMm = caps.focalLengthMm.toDouble()
            var centralAperture = caps.aperture.toDouble()
            var centralTimestampIso = DateTimeFormatter.ISO_INSTANT.format(Instant.now().atOffset(ZoneOffset.UTC))

            // 2. Capture sequential RAW frames
            for (idx in 0 until settings.frameCount) {
                val remainingFrames = settings.frameCount - idx
                _state.value = IntervalometerState(
                    phase = IntervalometerPhase.CAPTURING,
                    currentFrame = idx + 1,
                    totalFrames = settings.frameCount,
                    estimatedRemainingSec = remainingFrames * settings.exposureSeconds,
                    statusDetail = "Capturando RAW ${idx + 1}/${settings.frameCount} (${settings.exposureSeconds}s @ ISO ${settings.iso})"
                )

                // Sample filtered sensor orientation around the central frame
                val sampleWindowStart = (middleFrameIdx - 1).coerceAtLeast(0)
                val sampleWindowEnd = (middleFrameIdx + 1).coerceAtMost(settings.frameCount - 1)
                if (idx == sampleWindowStart) {
                    telemetryCollector.beginCaptureAveraging()
                }

                val frameFile = File(rawDir, "frame_${idx.toString().padStart(4, '0')}.raw16")
                val captureRes = cameraController.captureSingleRawFrame(frameFile, settings)
                rawPaths.add(captureRes.rawFilePath)

                if (idx == middleFrameIdx) {
                    centralFocalMm = captureRes.focalLengthMm.toDouble()
                    centralAperture = captureRes.aperture.toDouble()
                    centralTimestampIso = DateTimeFormatter.ISO_INSTANT.format(
                        Instant.now().atOffset(ZoneOffset.UTC)
                    )
                }

                if (idx == sampleWindowEnd) {
                    telemetryCollector.finishCaptureAveraging()
                }
            }

            val pointingSnapshot = telemetryCollector.finishCaptureAveraging()

            // 3. Offline C++ NDK alignment & Sigma Clipping stack
            val outputTiff = File(sessionDir, "stacked_linear.tiff")
            val outputPreview = File(sessionDir, "preview_stretched.jpg")

            _state.value = IntervalometerState(
                phase = IntervalometerPhase.STACKING,
                currentFrame = settings.frameCount,
                totalFrames = settings.frameCount,
                stackingStage = "ALIGNING",
                stackingProgress = 0.02f,
                statusDetail = "Iniciando empilhamento C++ (Sigma Clipping κ=${settings.sigmaKappa})..."
            )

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
                    width = caps.rawSize.width,
                    height = caps.rawSize.height,
                    cfaPattern = caps.cfaPattern,
                    blackLevel = caps.blackLevel,
                    whiteLevel = caps.whiteLevel,
                    sigmaKappa = settings.sigmaKappa,
                    sigmaIterations = 2,
                    progressCallback = cb
                )
            }

            if (alignedCount <= 0 || !outputTiff.exists() || !outputPreview.exists()) {
                throw IllegalStateException("Falha no empilhamento nativo (código $alignedCount)")
            }

            // Free raw frames once stacked TIFF is written to save phone storage
            rawDir.deleteRecursively()
            workDir.deleteRecursively()

            // 4. Build exact telemetry.json contract
            val fovH = CelestialTelemetryCollector.computeFovDeg(caps.sensorWidthMm.toDouble(), centralFocalMm)
            val fovV = CelestialTelemetryCollector.computeFovDeg(caps.sensorHeightMm.toDouble(), centralFocalMm)
            val singleExp = settings.exposureSeconds.toDouble()
            val totalExp = singleExp * alignedCount

            val telemetry = AstroTelemetryPayload(
                captureId = captureId,
                timestampUtc = centralTimestampIso,
                device = DeviceInfo(
                    manufacturer = Build.MANUFACTURER,
                    model = Build.MODEL
                ),
                location = LocationTelemetry(
                    latitude = pointingSnapshot.latitude,
                    longitude = pointingSnapshot.longitude,
                    altitudeM = pointingSnapshot.altitudeM
                ),
                pointing = PointingTelemetry(
                    azimuthTrueDeg = pointingSnapshot.azimuthTrueDeg,
                    altitudeDeg = pointingSnapshot.altitudeDeg,
                    rollDeg = pointingSnapshot.rollDeg,
                    sensorAccuracy = pointingSnapshot.sensorAccuracy
                ),
                optics = OpticsTelemetry(
                    focalLengthMm = centralFocalMm,
                    sensorWidthMm = caps.sensorWidthMm.toDouble(),
                    sensorHeightMm = caps.sensorHeightMm.toDouble(),
                    fovHorizontalDeg = fovH,
                    fovVerticalDeg = fovV,
                    aperture = centralAperture
                ),
                stackInfo = StackInfoTelemetry(
                    frameCount = alignedCount,
                    singleExposureSec = singleExp,
                    totalIntegrationSec = totalExp,
                    iso = settings.iso,
                    sigmaKappa = settings.sigmaKappa.toDouble()
                )
            )

            val telemetryFile = File(sessionDir, "telemetry.json")
            telemetryFile.writeText(json.encodeToString(telemetry))

            _state.value = IntervalometerState(
                phase = IntervalometerPhase.COMPLETED,
                currentFrame = alignedCount,
                totalFrames = settings.frameCount,
                stackingProgress = 1f,
                statusDetail = "Empilhamento concluído: $alignedCount/${settings.frameCount} frames integrados."
            )

            return CaptureSessionRecord(
                captureId = captureId,
                sessionDirPath = sessionDir.absolutePath,
                tiffPath = outputTiff.absolutePath,
                previewJpgPath = outputPreview.absolutePath,
                telemetryJsonPath = telemetryFile.absolutePath,
                telemetry = telemetry,
                alignedFrames = alignedCount,
                skippedFrames = (settings.frameCount - alignedCount).coerceAtLeast(0)
            )
        } catch (ce: CancellationException) {
            sessionDir.deleteRecursively()
            _state.value = IntervalometerState(
                phase = IntervalometerPhase.IDLE,
                statusDetail = "Captura cancelada pelo usuário."
            )
            throw ce
        } catch (e: Exception) {
            rawDir.deleteRecursively()
            workDir.deleteRecursively()
            _state.value = IntervalometerState(
                phase = IntervalometerPhase.ERROR,
                statusDetail = e.message ?: "Erro desconhecido na captura"
            )
            throw e
        }
    }

    fun resetState() {
        _state.value = IntervalometerState()
    }
}
