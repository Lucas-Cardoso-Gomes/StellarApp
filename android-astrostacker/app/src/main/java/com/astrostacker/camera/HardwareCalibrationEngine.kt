package com.astrostacker.camera

import android.content.Context
import com.astrostacker.data.model.CalibratedCameraProfile
import com.astrostacker.data.model.CalibrationPhase
import com.astrostacker.data.model.CalibrationStepEntry
import com.astrostacker.data.model.CalibrationUiState
import com.astrostacker.data.model.CameraCapabilitiesInfo
import com.astrostacker.data.model.CameraStops
import com.astrostacker.data.model.CaptureSettings
import com.astrostacker.data.model.RawCalibrationMetrics
import com.astrostacker.data.model.StretchMode
import com.astrostacker.nativebridge.NativeStackerBridge
import com.astrostacker.sensors.AstronomyMath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Closed-loop hardware-assisted auto-calibration engine:
 *   1. Probes real Camera2 HAL exposure ceiling, dynamic black/white level & NPU/OpenCL backend.
 *   2. Brackets multiple (Exposure, Analog ISO) combinations based on measured photon flux + NPU EV shift.
 *   3. Evaluates what is good or bad in each shot (clipping/blowout, skyglow, read noise, stars, FWHM).
 *   4. Sweeps fine VCM focus around optical infinity/hyperfocal to maximize star PSF sharpness.
 *   5. Fires a closed-loop validation shot (with automatic corrective trim if needed) and saves profile.
 */
class HardwareCalibrationEngine(
    private val context: Context,
    private val cameraController: ManualCameraController,
    private val profileStore: CalibrationProfileStore
) {
    private val _state = MutableStateFlow(
        CalibrationUiState(
            acceleratorInfo = runCatching { NativeStackerBridge.nativeGetHardwareAcceleratorInfo() }
                .getOrDefault("ARMv8 NEON SIMD")
        )
    )
    val state: StateFlow<CalibrationUiState> = _state.asStateFlow()

    fun refreshActiveProfile(cameraId: String?) {
        val prof = cameraId?.let { profileStore.loadProfile(it) }
        _state.update { it.copy(activeProfile = prof) }
    }

    fun clearStatusBanner() {
        _state.update { cur ->
            if (cur.phase.isRunning) cur else cur.copy(phase = CalibrationPhase.IDLE, errorMessage = null)
        }
    }

    private data class EvaluatedShot(
        val requestedExpSec: Float,
        val actualExpSec: Float,
        val requestedIso: Int,
        val actualIso: Int,
        val focusDiopters: Float,
        val allowExtended: Boolean,
        val metrics: RawCalibrationMetrics,
        val score: Float,
        val verdict: String,
        val isGood: Boolean,
        val detail: String
    )

    suspend fun runClosedLoopCalibration(
        caps: CameraCapabilitiesInfo,
        baseSettings: CaptureSettings,
        stagePrefix: String = "",
        sharedSteps: MutableList<CalibrationStepEntry>? = null,
        progressOffset: Float = 0f,
        progressScale: Float = 1f
    ): CalibratedCameraProfile {
        if (!caps.isRawSupported) {
            throw IllegalStateException("Esta lente não suporta captura RAW_SENSOR.")
        }
        if (!cameraController.isOpen) {
            throw IllegalStateException("Aguarde o visor da câmera abrir antes de calibrar.")
        }

        val accelSummary = runCatching { NativeStackerBridge.nativeGetHardwareAcceleratorInfo() }
            .getOrDefault("ARMv8 NEON SIMD")
        val probeFile = File(context.cacheDir, "npu_cal_probe.raw16")
        val steps = sharedSteps ?: mutableListOf()
        var stepCounter = steps.size

        _state.value = CalibrationUiState(
            phase = CalibrationPhase.PROBING_HAL,
            progress = (progressOffset + 0.05f * progressScale).coerceIn(0.03f, 0.98f),
            acceleratorInfo = accelSummary,
            currentAction = "${stagePrefix}Iniciando sonda de hardware ($accelSummary)...",
            stepsLog = steps.toList(),
            activeProfile = profileStore.loadProfile(caps.cameraId)
        )

        cameraController.pausePreviewForCapture()
        delay(140L)

        try {
            val analogMaxIso = caps.maxAnalogIso.coerceIn(caps.isoRange.first, caps.isoRange.last)
            val minIso = caps.isoRange.first

            suspend fun shootProbe(
                phase: CalibrationPhase,
                stageLabel: String,
                progress: Float,
                expSec: Float,
                iso: Int,
                focusDist: Float,
                allowExt: Boolean,
                isNightFluxHint: Boolean = true
            ): EvaluatedShot {
                val nextNum = ++stepCounter
                val fullStage = "$stagePrefix$stageLabel"
                val reqLabel = "${CameraStops.formatExposure(expSec)} • ISO $iso • Foco ${String.format(Locale.US, "%.2f", focusDist)}"
                _state.update {
                    it.copy(
                        phase = phase,
                        progress = (progressOffset + progress * progressScale).coerceIn(0.04f, 0.98f),
                        currentAction = "[$fullStage] Capturando e analisando na NPU ($reqLabel)..."
                    )
                }

                val testSettings = baseSettings.copy(
                    exposureSeconds = expSec,
                    iso = iso,
                    focusDistance = focusDist,
                    allowExtendedExposure = allowExt
                )

                val rawRes = cameraController.captureSingleRawFrame(probeFile, testSettings)
                val actualExpSec = (rawRes.exposureNs / 1_000_000_000.0).toFloat().coerceAtLeast(caps.minExposureSeconds)
                val actualIso = rawRes.iso.takeIf { it > 0 } ?: iso

                val metrics = withContext(Dispatchers.Default) {
                    NativeStackerBridge.analyzeRawCalibrationFrame(
                        rawPath = probeFile.absolutePath,
                        width = rawRes.width.takeIf { it > 0 } ?: caps.rawSize.width,
                        height = rawRes.height.takeIf { it > 0 } ?: caps.rawSize.height,
                        cfaPattern = caps.cfaPattern,
                        blackLevel = rawRes.blackLevel,
                        whiteLevel = rawRes.whiteLevel
                    )
                } ?: throw IllegalStateException("Falha ao analisar buffer RAW de calibração.")

                val evaluated = scoreProbeShot(
                    requestedExpSec = expSec,
                    actualExpSec = actualExpSec,
                    requestedIso = iso,
                    actualIso = actualIso,
                    focusDiopters = focusDist,
                    allowExtended = allowExt,
                    analogMaxIso = analogMaxIso,
                    metrics = metrics,
                    isNightMode = isNightFluxHint
                )

                val entry = CalibrationStepEntry(
                    stepNumber = nextNum,
                    stageLabel = fullStage,
                    testedExposureSec = expSec,
                    actualExposureSec = actualExpSec,
                    testedIso = actualIso,
                    testedFocusDiopters = focusDist,
                    verdict = evaluated.verdict,
                    isGood = evaluated.isGood,
                    detail = evaluated.detail,
                    score = evaluated.score
                )
                steps.add(entry)
                _state.update {
                    it.copy(
                        acceleratorInfo = metrics.acceleratorUsed.ifBlank { accelSummary },
                        stepsLog = steps.toList(),
                        currentAction = "${entry.verdict}: ${entry.detail}"
                    )
                }
                return evaluated
            }

            // =====================================================================
            // STAGE 1: Baseline Sensor & HAL Extended Exposure Probe
            // =====================================================================
            val baseProbeExp = minOf(0.125f, caps.nativeMaxExposureSeconds).coerceAtLeast(caps.minExposureSeconds)
            val baseProbeIso = 400.coerceIn(minIso, analogMaxIso)
            var refShot = shootProbe(
                phase = CalibrationPhase.PROBING_HAL,
                stageLabel = "Sonda Inicial",
                progress = 0.14f,
                expSec = baseProbeExp,
                iso = baseProbeIso,
                focusDist = 0.0f,
                allowExt = false
            )

            // If baseline is heavily blown out (e.g. bright twilight, indoor room, direct light),
            // fire a fast low-exposure anchor so we measure true unsaturated linear photon flux!
            if (refShot.metrics.skyMedianLinear >= 0.72f || refShot.metrics.skySaturatedPct >= 8.0f) {
                val fastExp = (baseProbeExp / 32f).coerceAtLeast(caps.minExposureSeconds)
                refShot = shootProbe(
                    phase = CalibrationPhase.PROBING_HAL,
                    stageLabel = "Sonda Anti-Estouro",
                    progress = 0.24f,
                    expSec = fastExp,
                    iso = minIso,
                    focusDist = 0.0f,
                    allowExt = false,
                    isNightFluxHint = false
                )
            }

            // Estimate normalized scene brightness: linear full-well fraction per 1s at ISO 100.
            // True night skies (even Bortle 8-9 urban skies) are < 0.08 linear/s @ ISO 100;
            // indoor rooms and civil twilight are typically 0.15..50+ linear/s @ ISO 100.
            val fluxPerSecIso100 = (refShot.metrics.skyMedianLinear.coerceAtLeast(2e-4f)) /
                (refShot.actualExpSec.coerceAtLeast(1e-4f) * (refShot.actualIso.toFloat() / 100f).coerceAtLeast(0.25f))
            val isNightScene = fluxPerSecIso100 < 0.085f

            // Probe whether HAL genuinely integrates >1/4s in RAW_SENSOR (either via Motorola Pro
            // AEC priority vendor tags up to 32s, or via extended manual exposure on standard HALs).
            var allowExtended = false
            var measuredHalMaxExp = caps.maxExposureSeconds
            if (isNightScene && caps.nativeMaxExposureSeconds < 0.9f && refShot.metrics.skyMedianLinear < 0.22f) {
                val extTestExp = 1.0f
                val needExtFlag = !caps.supportsMotoProExposure
                val extOutcome = runCatching {
                    shootProbe(
                        phase = CalibrationPhase.PROBING_HAL,
                        stageLabel = if (caps.supportsMotoProExposure) "Validação Pro 32s" else "Teste Teto HAL",
                        progress = 0.32f,
                        expSec = extTestExp,
                        iso = minIso,
                        focusDist = 0.0f,
                        allowExt = needExtFlag,
                        isNightFluxHint = true
                    )
                }
                extOutcome.fold(
                    onSuccess = { extProbe ->
                        if (extProbe.actualExpSec >= caps.nativeMaxExposureSeconds * 1.45f && extProbe.actualExpSec >= 0.65f) {
                            allowExtended = needExtFlag
                            measuredHalMaxExp = if (caps.supportsMotoProExposure) {
                                caps.maxExposureSeconds
                            } else {
                                maxOf(extProbe.actualExpSec, 8.0f)
                            }
                        } else {
                            allowExtended = false
                            measuredHalMaxExp = maxOf(caps.nativeMaxExposureSeconds, extProbe.actualExpSec)
                        }
                    },
                    onFailure = { err ->
                        if (err is CancellationException || err is CameraClosedException) throw err
                        allowExtended = false
                        measuredHalMaxExp = caps.nativeMaxExposureSeconds
                        val nextNum = ++stepCounter
                        val limitEntry = CalibrationStepEntry(
                            stepNumber = nextNum,
                            stageLabel = "Teste Teto HAL",
                            testedExposureSec = extTestExp,
                            actualExposureSec = caps.nativeMaxExposureSeconds,
                            testedIso = minIso,
                            testedFocusDiopters = 0.0f,
                            verdict = "LIMITE HAL",
                            isGood = true,
                            detail = "HAL bloqueia RAW > ${CameraStops.formatExposure(caps.nativeMaxExposureSeconds)} — usando teto nativo + empilhamento multi-frame.",
                            score = 75f
                        )
                        steps.add(limitEntry)
                        _state.update {
                            it.copy(
                                stepsLog = steps.toList(),
                                currentAction = limitEntry.detail
                            )
                        }
                        // Give HAL 120ms to recover cleanly after a rejected out-of-range request
                        delay(120L)
                    }
                )
            }

            // =====================================================================
            // STAGE 2: Adaptive Exposure & Analog Sensitivity Bracketing
            // =====================================================================
            val npfLimitSec = AstronomyMath.computeNpfExposureSec(
                focalLengthMm = caps.focalLengthMm.toDouble(),
                aperture = caps.aperture.toDouble(),
                pixelPitchUm = caps.pixelPitchUm,
                decDeg = 0.0,
                focalLength35mmEquiv = caps.focalLength35mm()
            ).toFloat().coerceIn(0.5f, 10.0f)

            val maxUsableShutterSec = minOf(measuredHalMaxExp, npfLimitSec)
                .coerceAtLeast(caps.minExposureSeconds)

            val expStops = CameraStops.buildExposureStops(caps.effectiveExposureRangeNs, allowExtended)
                .filter { it <= maxUsableShutterSec * 1.03f }
                .ifEmpty { listOf(caps.minExposureSeconds, maxUsableShutterSec).distinct().sorted() }
            val analogIsoStops = CameraStops.buildIsoStops(minIso..analogMaxIso)

            // Ideal sky linear full-well target:
            //   Night sky: ~5.5% linear (zero clipping, >4 stops star color headroom, read noise swamped)
            //   Bright / twilight / indoor test: ~13% linear (clean middle tone, zero highlight blowout)
            val targetLinear = if (isNightScene) 0.055f else 0.13f
            val physicsTargetEvProd = targetLinear / fluxPerSecIso100.coerceAtLeast(1e-5f)

            // Fuse radiometric physics target with NPU spatial ConvNet recommended EV shift
            val refEvProd = refShot.actualExpSec * (refShot.actualIso / 100f)
            val npuTargetEvProd = refEvProd * 2.0f.pow(refShot.metrics.npuRecommendedEvShift)
            val fusedTargetEvProd = if (refShot.metrics.skyMedianLinear in 0.003f..0.75f) {
                kotlin.math.sqrt(physicsTargetEvProd.coerceAtLeast(1e-6f) * npuTargetEvProd.coerceAtLeast(1e-6f))
            } else {
                physicsTargetEvProd
            }

            // Build 3 bracketed (Exposure, Analog ISO) candidates:
            //   1. Highlight-safe (-0.85 EV)
            //   2. Optimal balanced target (0.0 EV, prioritizing photon shutter before analog gain)
            //   3. Faint-detail / sensitivity test (+0.85 EV)
            val candidateMultipliers = listOf(0.55f, 1.0f, 1.80f)
            val testedPairs = mutableSetOf<Pair<Int, Int>>()
            testedPairs.add((refShot.actualExpSec * 10000f).roundToInt() to refShot.actualIso)

            val candidateShots = mutableListOf<EvaluatedShot>()
            candidateShots.add(refShot)

            candidateMultipliers.forEachIndexed { idx, mult ->
                val desiredProd = fusedTargetEvProd * mult
                val (candExp, candIso) = solveOptimalShutterAndAnalogIso(
                    desiredSecAtIso100 = desiredProd,
                    expStops = expStops,
                    isoStops = analogIsoStops,
                    preferLowIso = (idx == 0)
                )
                val key = (candExp * 10000f).roundToInt() to candIso
                if (testedPairs.add(key)) {
                    val shot = shootProbe(
                        phase = CalibrationPhase.BRACKETING_EXPOSURE,
                        stageLabel = "Exposição/ISO #${idx + 1}",
                        progress = 0.42f + idx * 0.11f,
                        expSec = candExp,
                        iso = candIso,
                        focusDist = 0.0f,
                        allowExt = allowExtended,
                        isNightFluxHint = isNightScene
                    )
                    candidateShots.add(shot)
                }
            }

            // Emergency step-down if ALL candidates so far were still too bright / clipped
            var bestExpShot = candidateShots.maxByOrNull { it.score } ?: refShot
            if (!bestExpShot.isGood &&
                (bestExpShot.metrics.skySaturatedPct > 0.35f || bestExpShot.metrics.skyMedianLinear > 0.30f)
            ) {
                val safeExp = (bestExpShot.actualExpSec * 0.25f).coerceIn(caps.minExposureSeconds, maxUsableShutterSec)
                val snappedSafeExp = expStops[CameraStops.nearestIndex(expStops, safeExp)]
                val rescueShot = shootProbe(
                    phase = CalibrationPhase.BRACKETING_EXPOSURE,
                    stageLabel = "Correção Anti-Saturação",
                    progress = 0.72f,
                    expSec = snappedSafeExp,
                    iso = minIso,
                    focusDist = 0.0f,
                    allowExt = allowExtended,
                    isNightFluxHint = isNightScene
                )
                candidateShots.add(rescueShot)
                bestExpShot = candidateShots.maxByOrNull { it.score } ?: rescueShot
            }

            val chosenExp = expStops[CameraStops.nearestIndex(expStops, bestExpShot.requestedExpSec)]
            val chosenIso = analogIsoStops[CameraStops.nearestIsoIndex(analogIsoStops, bestExpShot.actualIso)]

            // =====================================================================
            // STAGE 3: Fine Optical Focus Sweep (compensating APPROXIMATE VCM infinity)
            // =====================================================================
            var chosenFocus = 0.0f
            if (caps.minFocusDistance > 0.05f) {
                val hf = caps.hyperfocalDistance.takeIf { it in 0.03f..1.5f } ?: 0.12f
                val focusCandidates = buildList {
                    add(0.0f)
                    add(hf.coerceAtMost(caps.minFocusDistance))
                    add((hf * 2.0f).coerceAtMost(caps.minFocusDistance))
                    // When testing indoors / close range, sweep 0.9D (~1.1m) and 2.2D (~45cm)
                    if (!isNightScene && caps.minFocusDistance >= 1.0f) {
                        add(0.90f)
                        if (caps.minFocusDistance >= 2.5f) {
                            add(2.20f)
                        }
                    }
                }.distinctBy { (it * 100f).roundToInt() }

                var bestFocusMetric = focusQualityMetric(bestExpShot.metrics)
                chosenFocus = bestExpShot.focusDiopters

                focusCandidates.drop(1).forEachIndexed { fIdx, fDiopter ->
                    val fShot = shootProbe(
                        phase = CalibrationPhase.TUNING_FOCUS,
                        stageLabel = "Foco #${fIdx + 1}",
                        progress = 0.76f + fIdx * 0.06f,
                        expSec = chosenExp,
                        iso = chosenIso,
                        focusDist = fDiopter,
                        allowExt = allowExtended,
                        isNightFluxHint = isNightScene
                    )
                    val m = focusQualityMetric(fShot.metrics)
                    if (m > bestFocusMetric * 1.02f) {
                        bestFocusMetric = m
                        chosenFocus = fDiopter
                    }
                }
            }

            // =====================================================================
            // STAGE 4: Closed-Loop Final Validation (+ Automatic Trim if Needed)
            // =====================================================================
            var finalExp = chosenExp
            var finalIso = chosenIso
            var valShot = shootProbe(
                phase = CalibrationPhase.VALIDATING,
                stageLabel = "Validação Final",
                progress = 0.92f,
                expSec = finalExp,
                iso = finalIso,
                focusDist = chosenFocus,
                allowExt = allowExtended,
                isNightFluxHint = isNightScene
            )

            // Closed-loop re-validation: if final check still shows clipping/overexposure, trim -1 stop & re-verify!
            val maxAllowedSkyMed = if (isNightScene) 0.17f else 0.34f
            if (valShot.metrics.skySaturatedPct > 0.30f || valShot.metrics.skyMedianLinear > maxAllowedSkyMed) {
                if (finalIso > minIso) {
                    val lowerIsoIdx = (CameraStops.nearestIsoIndex(analogIsoStops, finalIso) - 2).coerceAtLeast(0)
                    finalIso = analogIsoStops[lowerIsoIdx]
                } else {
                    val lowerExpIdx = (CameraStops.nearestIndex(expStops, finalExp) - 2).coerceAtLeast(0)
                    finalExp = expStops[lowerExpIdx]
                }
                valShot = shootProbe(
                    phase = CalibrationPhase.VALIDATING,
                    stageLabel = "Revalidação Corrigida",
                    progress = 0.97f,
                    expSec = finalExp,
                    iso = finalIso,
                    focusDist = chosenFocus,
                    allowExt = allowExtended,
                    isNightFluxHint = isNightScene
                )
            }

            // Compute optimal stacking frame count & stretch mode for the calibrated conditions
            val vm = valShot.metrics
            val recommendedStretch = when {
                !isNightScene -> StretchMode.AUTO
                vm.skyMedianLinear <= 0.045f && vm.npuHorizonGlare < 0.42f && vm.starCount >= 20 -> StretchMode.ASTRO_DEEP
                else -> StretchMode.ASTRO_SOFT
            }

            val recommendedFrames = when {
                !isNightScene -> 6
                valShot.actualExpSec <= 0.35f -> {
                    // Short shutter: stack 40-56 frames (~10-14s integration)
                    if (vm.skyMedianLinear > 0.07f) 40 else 56
                }
                valShot.actualExpSec <= 1.2f -> (18f / valShot.actualExpSec).roundToInt().coerceIn(15, 36)
                else -> (24f / valShot.actualExpSec).roundToInt().coerceIn(10, 20)
            }

            val nowIso = DateTimeFormatter.ISO_INSTANT.format(Instant.now().atOffset(ZoneOffset.UTC))
            val summaryNote = String.format(
                Locale.US,
                "%s @ ISO %d • Foco %.2fD • %d× (%s) • Céu %.1f%% linear • Estouro %.2f%% • %d estrelas",
                CameraStops.formatExposure(finalExp),
                finalIso,
                chosenFocus,
                recommendedFrames,
                recommendedStretch.label,
                vm.skyMedianLinear * 100f,
                vm.skySaturatedPct,
                vm.starCount
            )

            val profile = CalibratedCameraProfile(
                cameraId = caps.cameraId,
                lensLabel = caps.lensLabel,
                exposureSeconds = finalExp,
                iso = finalIso,
                focusDistance = chosenFocus,
                recommendedFrameCount = recommendedFrames,
                recommendedStretchModeCode = recommendedStretch.nativeCode,
                allowExtendedExposure = allowExtended,
                measuredHalMaxExposureSec = measuredHalMaxExp,
                effectiveWhiteLevel = vm.effectiveWhiteLevel,
                skyMedianLinear = vm.skyMedianLinear,
                skySaturatedPct = vm.skySaturatedPct,
                starCount = vm.starCount,
                fwhmPx = vm.medianFwhmPx,
                npuOverallScore = vm.npuOverallScore,
                acceleratorName = vm.acceleratorUsed.ifBlank { accelSummary },
                calibratedAtUtc = nowIso,
                summaryNote = summaryNote
            )
            profileStore.saveProfile(profile)

            _state.update {
                it.copy(
                    phase = CalibrationPhase.COMPLETED,
                    progress = (progressOffset + progressScale).coerceIn(0.05f, 1.0f),
                    activeProfile = profile,
                    currentAction = "${stagePrefix}Calibrado e validado: $summaryNote",
                    errorMessage = null
                )
            }
            return profile
        } catch (ce: CancellationException) {
            _state.update {
                it.copy(
                    phase = CalibrationPhase.IDLE,
                    progress = 0f,
                    currentAction = "Calibração cancelada pelo usuário."
                )
            }
            throw ce
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    phase = CalibrationPhase.ERROR,
                    progress = 0f,
                    currentAction = "Falha na calibração",
                    errorMessage = e.message ?: "Erro inesperado durante a calibração"
                )
            }
            throw e
        } finally {
            runCatching { if (probeFile.exists()) probeFile.delete() }
            cameraController.resumePreviewAfterCapture(baseSettings)
        }
    }

    /**
     * Sequentially switches across all physical lenses of a Multi-Camera Fusion configuration,
     * calibrates each lens in closed loop on the NPU/GPU (saving each lens's individual profile),
     * saves a combined Multi-Camera Fusion profile, and restores the wide framing viewfinder.
     */
    suspend fun runMultiCameraClosedLoopCalibration(
        fusionCaps: CameraCapabilitiesInfo,
        memberCameras: List<CameraCapabilitiesInfo>,
        baseSettings: CaptureSettings
    ): CalibratedCameraProfile {
        require(memberCameras.size >= 2) { "Fusão multi-câmera requer pelo menos 2 lentes RAW." }
        val ordered = memberCameras.sortedBy { it.focalLength35mm() }
        val combinedSteps = mutableListOf<CalibrationStepEntry>()
        val memberProfiles = mutableListOf<CalibratedCameraProfile>()

        try {
            for ((idx, member) in ordered.withIndex()) {
                val eqMm = member.focalLength35mm().roundToInt()
                val prefix = "[Lente ${idx + 1}/${ordered.size} • ${eqMm}mm] "
                _state.update {
                    it.copy(
                        phase = CalibrationPhase.PROBING_HAL,
                        progress = (idx.toFloat() / ordered.size).coerceIn(0.02f, 0.95f),
                        currentAction = "${prefix}Alternando sensor físico para calibração NPU..."
                    )
                }
                cameraController.switchCameraForSequence(member, baseSettings)
                val prof = runClosedLoopCalibration(
                    caps = member,
                    baseSettings = baseSettings,
                    stagePrefix = prefix,
                    sharedSteps = combinedSteps,
                    progressOffset = idx.toFloat() / ordered.size,
                    progressScale = 1.0f / ordered.size
                )
                memberProfiles.add(prof)
            }

            val widestProf = memberProfiles.first()
            val focusProf = memberProfiles.lastOrNull { p ->
                ordered.firstOrNull { it.cameraId == p.cameraId }?.minFocusDistance?.let { it > 0.05f } == true
            } ?: memberProfiles.last()

            val nowIso = DateTimeFormatter.ISO_INSTANT.format(Instant.now().atOffset(ZoneOffset.UTC))
            val perLensSummary = ordered.zip(memberProfiles).joinToString(" | ") { (cam, p) ->
                "${cam.focalLength35mm().roundToInt()}mm: ${CameraStops.formatExposure(p.exposureSeconds)}@ISO${p.iso}"
            }
            val fusionSummary = "$perLensSummary • Foco ${String.format(Locale.US, "%.2fD", focusProf.focusDistance)} • ${widestProf.recommendedFrameCount}×/lente"

            val fusionProfile = CalibratedCameraProfile(
                cameraId = fusionCaps.cameraId,
                lensLabel = fusionCaps.lensLabel,
                exposureSeconds = widestProf.exposureSeconds,
                iso = widestProf.iso,
                focusDistance = focusProf.focusDistance,
                recommendedFrameCount = widestProf.recommendedFrameCount,
                recommendedStretchModeCode = widestProf.recommendedStretchModeCode,
                allowExtendedExposure = memberProfiles.all { it.allowExtendedExposure },
                measuredHalMaxExposureSec = memberProfiles.minOf { it.measuredHalMaxExposureSec },
                effectiveWhiteLevel = widestProf.effectiveWhiteLevel,
                skyMedianLinear = widestProf.skyMedianLinear,
                skySaturatedPct = memberProfiles.maxOf { it.skySaturatedPct },
                starCount = memberProfiles.maxOf { it.starCount },
                fwhmPx = focusProf.fwhmPx,
                npuOverallScore = memberProfiles.map { it.npuOverallScore }.average().toFloat(),
                acceleratorName = widestProf.acceleratorName,
                calibratedAtUtc = nowIso,
                summaryNote = fusionSummary
            )
            profileStore.saveProfile(fusionProfile)
            _state.update {
                it.copy(
                    phase = CalibrationPhase.COMPLETED,
                    progress = 1.0f,
                    activeProfile = fusionProfile,
                    stepsLog = combinedSteps.toList(),
                    currentAction = "Multi-lente calibrado: $fusionSummary",
                    errorMessage = null
                )
            }
            return fusionProfile
        } finally {
            runCatching {
                cameraController.switchCameraForSequence(fusionCaps, baseSettings)
            }
        }
    }

    /**
     * Solves for (shutterStop, analogIsoStop) closest to desiredSecAtIso100 while maximizing
     * real photon integration time first and keeping ISO strictly inside pure analog gain.
     */
    private fun solveOptimalShutterAndAnalogIso(
        desiredSecAtIso100: Float,
        expStops: List<Float>,
        isoStops: List<Int>,
        preferLowIso: Boolean
    ): Pair<Float, Int> {
        val minIso = isoStops.first()
        val maxIso = isoStops.last()
        val maxExp = expStops.last()

        // First try longest safe shutter at base analog ISO, then raise analog ISO only as needed
        val expAtBaseIso = (desiredSecAtIso100 / (minIso / 100f)).coerceIn(expStops.first(), maxExp)
        val snappedExp = expStops[CameraStops.nearestIndex(expStops, expAtBaseIso)]

        val neededIsoRaw = ((desiredSecAtIso100 / snappedExp.coerceAtLeast(1e-5f)) * 100f)
        val isoBias = if (preferLowIso) 0.82f else 1.0f
        val targetIso = (neededIsoRaw * isoBias).roundToInt().coerceIn(minIso, maxIso)
        val snappedIso = isoStops[CameraStops.nearestIsoIndex(isoStops, targetIso)]
        return snappedExp to snappedIso
    }

    private fun focusQualityMetric(m: RawCalibrationMetrics): Float {
        return if (m.starCount >= 5 && m.medianFwhmPx > 0.5f) {
            val pinpoint = (m.starCount.coerceAtMost(120).toFloat() / m.medianFwhmPx.coerceAtLeast(1.2f)) * 4.0f
            pinpoint + m.npuSharpnessScore * 20.0f + m.sharpnessEnergy * 0.4f
        } else {
            m.sharpnessEnergy * 1.5f + m.npuSharpnessScore * 35.0f
        }
    }

    private fun scoreProbeShot(
        requestedExpSec: Float,
        actualExpSec: Float,
        requestedIso: Int,
        actualIso: Int,
        focusDiopters: Float,
        allowExtended: Boolean,
        analogMaxIso: Int,
        metrics: RawCalibrationMetrics,
        isNightMode: Boolean
    ): EvaluatedShot {
        val skyPct = metrics.skyMedianLinear * 100f
        val idealLinear = if (isNightMode) 0.055f else 0.13f

        // Log-distance from ideal linear background level
        val logDist = abs(ln((metrics.skyMedianLinear.coerceAtLeast(0.001f) / idealLinear).toDouble())).toFloat()
        var score = 82.0f - logDist * 18.0f + metrics.npuOverallScore * 18.0f

        // Hard penalties for clipping / blowout / excess skyglow / digital gain
        score -= metrics.skySaturatedPct * 28.0f
        score -= (metrics.totalSaturatedPct - metrics.skySaturatedPct).coerceAtLeast(0f) * 4.5f
        if (isNightMode && metrics.skyMedianLinear > 0.15f) {
            score -= (metrics.skyMedianLinear - 0.15f) * 190.0f
        } else if (!isNightMode && metrics.skyMedianLinear > 0.34f) {
            score -= (metrics.skyMedianLinear - 0.34f) * 160.0f
        }
        if (actualIso > analogMaxIso) {
            score -= 18.0f
        }

        // Reward detected pinpoint stars & optical sharpness
        if (metrics.starCount > 0) {
            val fwhmFactor = if (metrics.medianFwhmPx > 0.5f) (3.0f / metrics.medianFwhmPx.coerceIn(1.2f, 10f)) else 1.0f
            score += (metrics.starCount.coerceAtMost(80) * 0.18f * fwhmFactor)
        }
        score = score.coerceIn(0f, 100f)

        val halClampedNote = if (requestedExpSec > actualExpSec * 1.35f) {
            " [HAL limitou a ${CameraStops.formatExposure(actualExpSec)}]"
        } else {
            ""
        }
        val starNote = if (metrics.starCount > 0) {
            val fwhmStr = if (metrics.medianFwhmPx > 0f) String.format(Locale.US, " (FWHM %.1fpx)", metrics.medianFwhmPx) else ""
            " • ${metrics.starCount} estr.$fwhmStr"
        } else {
            String.format(Locale.US, " • nitidez %.1f", metrics.sharpnessEnergy)
        }

        val (verdict, isGood, reason) = when {
            metrics.skySaturatedPct > 0.35f || metrics.skyMedianLinear > (if (isNightMode) 0.35f else 0.58f) ->
                Triple(
                    "ESTOUROU",
                    false,
                    String.format(
                        Locale.US,
                        "Fundo em %.1f%% linear, %.2f%% saturado — excesso de luz/ganho%s",
                        skyPct, metrics.skySaturatedPct, halClampedNote
                    )
                )

            metrics.skyMedianLinear > (if (isNightMode) 0.16f else 0.33f) || metrics.totalSaturatedPct > 3.5f ->
                Triple(
                    "CLARO",
                    false,
                    String.format(
                        Locale.US,
                        "Céu claro (%.1f%% linear, sat total %.1f%%) — pouco headroom p/ estrelas%s",
                        skyPct, metrics.totalSaturatedPct, halClampedNote
                    )
                )

            metrics.skyMedianLinear < 0.008f && metrics.starCount < 6 ->
                Triple(
                    "ESCURO",
                    false,
                    String.format(
                        Locale.US,
                        "Subexposto (%.2f%% linear)%s — dominado por ruído de leitura%s",
                        skyPct, starNote, halClampedNote
                    )
                )

            actualIso > analogMaxIso ->
                Triple(
                    "GANHO DIGITAL",
                    false,
                    String.format(
                        Locale.US,
                        "ISO %d acima do analógico (%d) — reduz alcance dinâmico",
                        actualIso, analogMaxIso
                    )
                )

            else ->
                Triple(
                    if (score >= 78f) "ÓTIMO" else "BOM",
                    true,
                    String.format(
                        Locale.US,
                        "Céu %.1f%% linear • %.2f%% sat • %.1f stops headroom%s • NPU %.0f%%%s",
                        skyPct,
                        metrics.skySaturatedPct,
                        metrics.headroomStops,
                        starNote,
                        metrics.npuOverallScore * 100f,
                        halClampedNote
                    )
                )
        }

        return EvaluatedShot(
            requestedExpSec = requestedExpSec,
            actualExpSec = actualExpSec,
            requestedIso = requestedIso,
            actualIso = actualIso,
            focusDiopters = focusDiopters,
            allowExtended = allowExtended,
            metrics = metrics,
            score = score,
            verdict = verdict,
            isGood = isGood,
            detail = reason
        )
    }
}
