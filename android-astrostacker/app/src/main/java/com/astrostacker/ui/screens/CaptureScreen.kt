package com.astrostacker.ui.screens

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as ComposeSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.astrostacker.astro.MosaicPlanMode
import com.astrostacker.astro.MosaicPlanState
import com.astrostacker.astro.SkyGuidanceEngine
import com.astrostacker.astro.SkyGuidanceState
import com.astrostacker.data.model.CalibrationPhase
import com.astrostacker.data.model.CalibrationUiState
import com.astrostacker.data.model.CameraCapabilitiesInfo
import com.astrostacker.data.model.CameraStops
import com.astrostacker.data.model.CaptureSettings
import com.astrostacker.data.model.IncompleteSessionInfo
import com.astrostacker.data.model.IntervalometerPhase
import com.astrostacker.data.model.IntervalometerState
import com.astrostacker.data.model.LiveCameraFeedback
import com.astrostacker.data.model.LivePointingState
import com.astrostacker.data.model.StretchMode
import com.astrostacker.sensors.AstronomyMath
import com.astrostacker.sensors.CelestialTelemetryCollector
import com.astrostacker.sensors.CompassCalibration
import com.astrostacker.storage.DiskSpaceEstimate
import com.astrostacker.storage.MasterDarkRecord
import com.astrostacker.ui.viewmodel.QuickCapturePreset
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
fun CaptureScreen(
    capabilities: CameraCapabilitiesInfo?,
    availableCameras: List<CameraCapabilitiesInfo>,
    settings: CaptureSettings,
    intervalState: IntervalometerState,
    calibrationState: CalibrationUiState,
    pointing: LivePointingState,
    liveFeedback: LiveCameraFeedback,
    cameraError: String?,
    redNightVision: Boolean,
    matchingMasterDark: MasterDarkRecord?,
    darkCount: Int,
    diskSpaceEstimate: DiskSpaceEstimate?,
    skyGuidance: SkyGuidanceState,
    mosaicPlan: MosaicPlanState,
    compassCalibration: CompassCalibration,
    incompleteSessions: List<IncompleteSessionInfo>,
    restrictedOemAuxCount: Int = 0,
    onSelectCamera: (String) -> Unit,
    onRefreshCameras: () -> Unit = {},
    onSurfaceAvailable: (SurfaceTexture) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onExposureChange: (Float) -> Unit,
    onToggleExtendedExposure: () -> Unit,
    onIsoChange: (Int) -> Unit,
    onFocusChange: (Float) -> Unit,
    onInfinityFocus: () -> Unit,
    onFrameCountChange: (Int) -> Unit,
    onCountdownChange: (Int) -> Unit,
    onZoomChange: (Float) -> Unit,
    onTogglePreviewAuto: () -> Unit,
    onStretchModeChange: (StretchMode) -> Unit,
    onApplyPreset: (QuickCapturePreset) -> Unit,
    onStartCalibration: () -> Unit,
    onCancelCalibration: () -> Unit,
    onApplySavedCalibration: () -> Unit,
    onStartCapture: () -> Unit,
    onStartDarkCapture: () -> Unit,
    onCancelCapture: () -> Unit,
    onToggleGuidance: (Boolean) -> Unit,
    onRefreshCoverage: () -> Unit,
    onStartMosaic: (MosaicPlanMode) -> Unit,
    onStopMosaic: () -> Unit,
    onToggleMosaicAuto: (Boolean) -> Unit,
    onSkipMosaicTile: () -> Unit,
    onDeleteIncomplete: (String) -> Unit
) {
    val isBusy = intervalState.phase.isBusy || calibrationState.phase.isRunning
    var showDarkDialog by remember { mutableStateOf(false) }

    if (showDarkDialog) {
        AlertDialog(
            onDismissRequest = { showDarkDialog = false },
            title = { Text("Capturar Master Dark (9×)") },
            text = {
                Text(
                    "Cubra completamente a lente traseira (ex.: sobre uma superfície escura ou pano preto) " +
                        "sem deixar luz entrar.\n\n" +
                        "Serão capturados 9 frames em ${CameraStops.formatExposure(settings.exposureSeconds)} @ ISO ${settings.iso} " +
                        "para gerar o Master Dark mediano desta câmera e subtrair ruído térmico e pixels quentes automaticamente."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDarkDialog = false
                        onStartDarkCapture()
                    }
                ) {
                    Text("Iniciar Darks", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDarkDialog = false }) {
                    Text("Cancelar")
                }
            }
        )
    }

    val fovH = capabilities?.let {
        CelestialTelemetryCollector.computeFovDeg(it.sensorWidthMm.toDouble(), it.focalLengthMm.toDouble())
    } ?: 0.0
    val fovV = capabilities?.let {
        CelestialTelemetryCollector.computeFovDeg(it.sensorHeightMm.toDouble(), it.focalLengthMm.toDouble())
    } ?: 0.0

    val exposureStops = remember(capabilities?.effectiveExposureRangeNs, settings.allowExtendedExposure) {
        CameraStops.buildExposureStops(
            capabilities?.effectiveExposureRangeNs ?: (500_000L..32_000_000_000L),
            allowExtended = settings.allowExtendedExposure
        )
    }
    val isoStops = remember(capabilities?.isoRange) {
        CameraStops.buildIsoStops(capabilities?.isoRange ?: (50..6400))
    }

    val expStopIdx = CameraStops.nearestIndex(exposureStops, settings.exposureSeconds)
    val isoStopIdx = CameraStops.nearestIsoIndex(isoStops, settings.iso)
    val maxAnalogIso = capabilities?.maxAnalogIso ?: 1600
    val isAboveAnalogIso = settings.iso > maxAnalogIso
    val guideColor = if (redNightVision) Color(0xFFFF3333) else Color(0xFF22C55E)

    // Red-only hardware layer Paint for scotopic night vision on TextureView
    val redNightPaint = remember {
        Paint().apply {
            val cm = ColorMatrix(
                floatArrayOf(
                    0.35f, 0.50f, 0.15f, 0f, 0f,
                    0f, 0f, 0f, 0f, 0f,
                    0f, 0f, 0f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            colorFilter = ColorMatrixColorFilter(cm)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Hardware compatibility banner
        if (capabilities != null && !capabilities.isFullyCompatible) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.2f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Compatibilidade: HW=${capabilities.hardwareLevelLabel}, RAW=${capabilities.isRawSupported}, " +
                        "Manual=${capabilities.manualSensorSupported}. Requer RAW_SENSOR + controle manual.",
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }
        if (!cameraError.isNullOrBlank()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.2f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = cameraError, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(10.dp))
            }
        }

        // Compass figure-8 calibration prompt when magnetometer accuracy is low
        if (pointing.needsCompassCalibration) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.16f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Bússola com baixa precisão — movimente o celular em formato de 8 no ar para calibrar o magnetômetro.",
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                )
            }
        }

        // Disk space warning banner
        if (diskSpaceEstimate?.warningMessage != null) {
            val isBlocking = !diskSpaceEstimate.hasEnoughToStart
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (isBlocking) {
                        MaterialTheme.colorScheme.error.copy(alpha = 0.2f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    }
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = diskSpaceEstimate.warningMessage,
                    color = if (isBlocking) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                )
            }
        }

        // Viewfinder + Focus Reticle + Guided Sky / Mosaic HUD + Red Night Filter
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(310.dp)
                .clip(RoundedCornerShape(10.dp))
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp))
                .background(Color.Black)
        ) {
            val previewSize = capabilities?.previewSize ?: Size(1280, 960)
            val sensorOrientation = capabilities?.sensorOrientation ?: 90
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    TextureView(ctx).apply {
                        if (redNightVision) {
                            setLayerType(View.LAYER_TYPE_HARDWARE, redNightPaint)
                        }
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                configurePreviewTransform(this@apply, w, h, previewSize, sensorOrientation)
                                onSurfaceAvailable(st)
                            }
                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                                configurePreviewTransform(this@apply, w, h, previewSize, sensorOrientation)
                            }
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                onSurfaceDestroyed()
                                return true
                            }
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                },
                update = { tv ->
                    if (tv.width > 0 && tv.height > 0) {
                        configurePreviewTransform(tv, tv.width, tv.height, previewSize, sensorOrientation)
                    }
                    // Apply/remove true red-channel-only hardware filter for scotopic night vision
                    if (redNightVision) {
                        tv.setLayerType(View.LAYER_TYPE_HARDWARE, redNightPaint)
                        tv.alpha = 0.78f
                    } else {
                        tv.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                        tv.alpha = 1.0f
                    }
                }
            )

            // Additional subtle red tint scrim in night mode
            if (redNightVision) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0x33660000))
                )
            }

            // Focus reticle + FOV box + Guided Capture / Mosaic Target Direction Arrow
            val reticleColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
            val activeMosaicTile = if (mosaicPlan.active) mosaicPlan.currentTile else null

            val targetDeltaAz: Double?
            val targetDeltaAlt: Double?
            val targetErrorDeg: Double?
            if (activeMosaicTile != null) {
                targetDeltaAz = AstronomyMath.wrapSigned180(activeMosaicTile.targetAzDeg - pointing.azimuthTrueDeg)
                targetDeltaAlt = activeMosaicTile.targetAltDeg - pointing.altitudeDeg
                targetErrorDeg = SkyGuidanceEngine.errorToTileDeg(pointing, activeMosaicTile)
            } else if (skyGuidance.enabled && skyGuidance.targetAzDeg != null && skyGuidance.targetAltDeg != null) {
                targetDeltaAz = skyGuidance.deltaAzDeg
                targetDeltaAlt = skyGuidance.deltaAltDeg
                targetErrorDeg = skyGuidance.angularDistDeg
            } else {
                targetDeltaAz = null
                targetDeltaAlt = null
                targetErrorDeg = null
            }

            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = size.width / 2f
                val cy = size.height / 2f

                if (capabilities?.isMultiCameraFusion == true &&
                    capabilities.fusionInnerWidthRatio > 0f &&
                    capabilities.fusionInnerHeightRatio > 0f
                ) {
                    // Outer wide-FOV boundary indicator
                    val outerPad = 8f
                    drawRect(
                        color = reticleColor.copy(alpha = 0.25f),
                        topLeft = Offset(outerPad, outerPad),
                        size = ComposeSize(size.width - outerPad * 2f, size.height - outerPad * 2f),
                        style = Stroke(1.2f)
                    )

                    // Match TextureView center-crop scale so the inner HD lens box aligns with live preview
                    val sensorRotated = (sensorOrientation == 90 || sensorOrientation == 270)
                    val bufW = (if (sensorRotated) previewSize.height else previewSize.width).toFloat().coerceAtLeast(1f)
                    val bufH = (if (sensorRotated) previewSize.width else previewSize.height).toFloat().coerceAtLeast(1f)
                    val viewAspect = size.width / size.height.coerceAtLeast(1f)
                    val bufAspect = bufW / bufH
                    val cropScaleX = if (viewAspect > bufAspect) 1f else bufAspect / viewAspect
                    val cropScaleY = if (viewAspect > bufAspect) viewAspect / bufAspect else 1f
                    val zoom = settings.focusAssistZoom.coerceAtLeast(1f)

                    val horizRatio = if (sensorRotated) capabilities.fusionInnerHeightRatio else capabilities.fusionInnerWidthRatio
                    val vertRatio = if (sensorRotated) capabilities.fusionInnerWidthRatio else capabilities.fusionInnerHeightRatio
                    val hdW = (size.width * horizRatio * cropScaleX * zoom)
                        .coerceIn(size.width * 0.18f, size.width * 0.90f)
                    val hdH = (size.height * vertRatio * cropScaleY * zoom)
                        .coerceIn(size.height * 0.18f, size.height * 0.82f)
                    val left = cx - hdW / 2f
                    val top = cy - hdH / 2f
                    val right = cx + hdW / 2f
                    val bottom = cy + hdH / 2f
                    val hdColor = if (redNightVision) Color(0xFFFF5555) else Color(0xFF38BDF8)

                    drawRect(
                        color = hdColor.copy(alpha = 0.42f),
                        topLeft = Offset(left, top),
                        size = ComposeSize(hdW, hdH),
                        style = Stroke(1.6f)
                    )
                    val corner = minOf(hdW, hdH) * 0.11f
                    val bracketStroke = 3.2f
                    // Top-left bracket
                    drawLine(hdColor, Offset(left, top), Offset(left + corner, top), bracketStroke)
                    drawLine(hdColor, Offset(left, top), Offset(left, top + corner), bracketStroke)
                    // Top-right bracket
                    drawLine(hdColor, Offset(right, top), Offset(right - corner, top), bracketStroke)
                    drawLine(hdColor, Offset(right, top), Offset(right, top + corner), bracketStroke)
                    // Bottom-left bracket
                    drawLine(hdColor, Offset(left, bottom), Offset(left + corner, bottom), bracketStroke)
                    drawLine(hdColor, Offset(left, bottom), Offset(left, bottom - corner), bracketStroke)
                    // Bottom-right bracket
                    drawLine(hdColor, Offset(right, bottom), Offset(right - corner, bottom), bracketStroke)
                    drawLine(hdColor, Offset(right, bottom), Offset(right, bottom - corner), bracketStroke)
                } else {
                    // Single-lens FOV framing box
                    val boxW = size.width * 0.76f
                    val boxH = size.height * 0.76f
                    drawRect(
                        color = reticleColor.copy(alpha = 0.28f),
                        topLeft = Offset(cx - boxW / 2f, cy - boxH / 2f),
                        size = ComposeSize(boxW, boxH),
                        style = Stroke(1.5f)
                    )
                }

                // Central focus reticle
                drawCircle(
                    color = reticleColor,
                    radius = 28f,
                    center = Offset(cx, cy),
                    style = Stroke(2f)
                )
                drawLine(reticleColor, Offset(cx - 42f, cy), Offset(cx - 14f, cy), strokeWidth = 2f)
                drawLine(reticleColor, Offset(cx + 14f, cy), Offset(cx + 42f, cy), strokeWidth = 2f)
                drawLine(reticleColor, Offset(cx, cy - 42f), Offset(cx, cy - 14f), strokeWidth = 2f)
                drawLine(reticleColor, Offset(cx, cy + 14f), Offset(cx, cy + 42f), strokeWidth = 2f)

                // Direction arrow toward target (Mosaic tile or nearest uncovered sky region)
                if (targetDeltaAz != null && targetDeltaAlt != null && targetErrorDeg != null) {
                    val onTarget = targetErrorDeg <= (if (activeMosaicTile != null) mosaicPlan.toleranceDeg.toDouble() else 4.0)
                    val arrowColor = if (onTarget) guideColor else Color(0xFFF59E0B)
                    if (onTarget) {
                        drawCircle(
                            color = guideColor,
                            radius = 38f,
                            center = Offset(cx, cy),
                            style = Stroke(3.5f)
                        )
                    } else {
                        // Screen X = +deltaAz (right), Screen Y = -deltaAlt (up)
                        val angle = atan2(-targetDeltaAlt, targetDeltaAz).toFloat()
                        val rStart = 52f
                        val rTip = 105f
                        val sx = cx + cos(angle) * rStart
                        val sy = cy + sin(angle) * rStart
                        val tx = cx + cos(angle) * rTip
                        val ty = cy + sin(angle) * rTip
                        drawLine(arrowColor, Offset(sx, sy), Offset(tx, ty), strokeWidth = 4f)
                        val headLen = 18f
                        val leftAng = angle + 2.55f
                        val rightAng = angle - 2.55f
                        val path = Path().apply {
                            moveTo(tx, ty)
                            lineTo(tx + cos(leftAng) * headLen, ty + sin(leftAng) * headLen)
                            lineTo(tx + cos(rightAng) * headLen, ty + sin(rightAng) * headLen)
                            close()
                        }
                        drawPath(path, color = arrowColor)
                    }
                }
            }

            // Telemetry + Real Camera2 Feedback HUD top-left
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                Text(
                    text = String.format(
                        Locale.US,
                        "AZ %.1f° | ALT %.1f° | ROLL %.1f°",
                        pointing.azimuthTrueDeg, pointing.altitudeDeg, pointing.rollDeg
                    ),
                    color = MaterialTheme.colorScheme.onBackground,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
                val gpsLabel = when {
                    pointing.waitingForGps -> "Aguardando GPS..."
                    pointing.hasGpsFix -> pointing.gpsAccuracyM?.let {
                        String.format(Locale.US, "GPS OK (±%.0fm)", it)
                    } ?: "GPS OK"
                    else -> "Aguardando GPS..."
                }
                Text(
                    text = String.format(
                        Locale.US,
                        "FOV %.1f°×%.1f° | ACC %d | %s",
                        fovH, fovV, pointing.sensorAccuracy, gpsLabel
                    ),
                    color = if (pointing.hasGpsFix) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
                if (liveFeedback.actualExposureNs > 0L || liveFeedback.actualIso > 0) {
                    val liveExp = CameraStops.formatExposure((liveFeedback.actualExposureNs / 1_000_000_000.0).toFloat())
                    val calBadges = buildList {
                        if (capabilities?.hasColorCalibration == true) add("D65")
                        if (liveFeedback.lensShadingInHardware) add("HW-LSC")
                        else if (liveFeedback.hasLensShadingMap) add("LSC")
                        if (liveFeedback.hasDynamicBlackLevel) add("DBL")
                        if (matchingMasterDark != null) add("DARK")
                        if (calibrationState.activeProfile != null) add("NPU-CAL")
                    }.joinToString("·")
                    Text(
                        text = "LIVE: $liveExp • ISO ${liveFeedback.actualIso}" +
                            if (calBadges.isNotEmpty()) " [$calBadges]" else "",
                        color = MaterialTheme.colorScheme.primary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                }
                if (compassCalibration.sampleCount > 0) {
                    Text(
                        text = String.format(
                            Locale.US,
                            "CAL BÚSSOLA: ΔAz %+.1f° ΔAlt %+.1f° (%d)",
                            compassCalibration.azOffsetDeg, compassCalibration.altOffsetDeg, compassCalibration.sampleCount
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp
                    )
                }
            }

            // Guided Capture / Active Mosaic Target HUD top-right
            if (activeMosaicTile != null || skyGuidance.enabled) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .background(Color.Black.copy(alpha = 0.76f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.End
                ) {
                    if (activeMosaicTile != null) {
                        val err = targetErrorDeg ?: 0.0
                        Text(
                            text = "MOSAICO ${mosaicPlan.completedCount + 1}/${mosaicPlan.tiles.size}",
                            color = MaterialTheme.colorScheme.primary,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp
                        )
                        Text(
                            text = String.format(
                                Locale.US,
                                "Alvo Az %.0f° Alt %.0f° (Δ%.1f°)",
                                activeMosaicTile.targetAzDeg, activeMosaicTile.targetAltDeg, err
                            ),
                            color = MaterialTheme.colorScheme.onBackground,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp
                        )
                        val steadyTxt = when {
                            mosaicPlan.steadyHoldSec > 0f -> String.format(Locale.US, "Disparando em %.1fs...", 2.0f - mosaicPlan.steadyHoldSec)
                            err <= mosaicPlan.toleranceDeg -> if (pointing.isSteady) "No alvo!" else "Estabilize..."
                            else -> "Siga a seta"
                        }
                        Text(
                            text = steadyTxt,
                            color = if (err <= mosaicPlan.toleranceDeg) guideColor else Color(0xFFF59E0B),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp
                        )
                    } else if (skyGuidance.enabled) {
                        Text(
                            text = "Cobertura FOV: ${skyGuidance.currentFovCoveragePct}%",
                            color = MaterialTheme.colorScheme.primary,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp
                        )
                        if (skyGuidance.isLoading) {
                            Text("Carregando mapa...", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else if (skyGuidance.error != null) {
                            Text(skyGuidance.error, fontSize = 9.sp, color = MaterialTheme.colorScheme.error)
                        } else if (skyGuidance.targetAzDeg != null && skyGuidance.targetAltDeg != null) {
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "Lacuna >25°: Az %.0f° Alt %.0f°",
                                    skyGuidance.targetAzDeg, skyGuidance.targetAltDeg
                                ),
                                color = MaterialTheme.colorScheme.onBackground,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp
                            )
                            Text(
                                text = String.format(Locale.US, "Distância: %.1f°", skyGuidance.angularDistDeg ?: 0.0),
                                color = Color(0xFFF59E0B),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp
                            )
                        } else if (skyGuidance.hasCoverageData) {
                            Text("Céu >25° coberto!", fontSize = 10.sp, color = guideColor)
                        }
                    }
                }
            }

            // Multi-Camera Inner HD Center Region Badge
            if (capabilities?.isMultiCameraFusion == true && capabilities.fusionCenterBadgeLabel.isNotBlank()) {
                val hdBadgeColor = if (redNightVision) Color(0xFFFF6666) else Color(0xFF38BDF8)
                Text(
                    text = "${capabilities.fusionCenterBadgeLabel} + CAMPO AMPLO",
                    color = hdBadgeColor,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 9.5.sp,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 45.dp)
                        .background(Color.Black.copy(alpha = 0.75f), RoundedCornerShape(6.dp))
                        .border(1.dp, hdBadgeColor.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }

            // Viewfinder Auto-Framing toggle bottom-left (affects viewfinder ONLY, never RAW)
            FilledTonalButton(
                onClick = onTogglePreviewAuto,
                enabled = !isBusy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = if (settings.previewAutoExposure) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        Color.Black.copy(alpha = 0.72f)
                    },
                    contentColor = if (settings.previewAutoExposure) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                ),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp)
                    .height(32.dp)
            ) {
                Text(
                    text = if (settings.previewAutoExposure) "Visor: Auto" else "Visor: Manual",
                    fontSize = 11.sp
                )
            }

            // Focus Assist Zoom pills bottom-right
            Row(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                listOf(1f, 2f, 5f, 10f).forEach { z ->
                    val selected = abs(settings.focusAssistZoom - z) < 0.1f
                    FilledTonalButton(
                        onClick = { onZoomChange(z) },
                        enabled = !isBusy,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = if (selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.72f),
                            contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
                        ),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text("${z.toInt()}x", fontSize = 11.sp)
                    }
                }
            }
        }

        // Always-Visible Multi-Camera Discovery & Selection Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Seleção de Câmera (${availableCameras.size} identificada${if (availableCameras.size == 1) "" else "s"})",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    OutlinedButton(
                        onClick = onRefreshCameras,
                        enabled = !isBusy,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text("Reescanear", fontSize = 10.sp)
                    }
                }

                if (availableCameras.isEmpty()) {
                    Text(
                        text = "Nenhuma câmera identificada pelo serviço Camera2. Toque em Reescanear.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    availableCameras.forEach { cam ->
                        val isSelected = capabilities?.cameraId == cam.cameraId
                        val rowBg = if (isSelected) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                        } else {
                            Color.Black.copy(alpha = 0.22f)
                        }
                        val rowBorder = if (isSelected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(rowBg)
                                .border(1.dp, rowBorder, RoundedCornerShape(8.dp))
                                .clickable(enabled = !isBusy) { onSelectCamera(cam.cameraId) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = cam.lensLabel,
                                    fontSize = 12.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = cam.specsSummary,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                text = when {
                                    isSelected -> "ATIVA"
                                    cam.isMultiCameraFusion -> "FUSÃO HD"
                                    cam.isRawSupported -> "RAW"
                                    else -> "VISOR"
                                },
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 10.sp,
                                color = when {
                                    isSelected -> MaterialTheme.colorScheme.primary
                                    cam.isMultiCameraFusion -> Color(0xFF38BDF8)
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }
                    }
                }

                if (restrictedOemAuxCount > 0) {
                    Text(
                        text = "Info de hardware: +$restrictedOemAuxCount sensor(es) auxiliar(es) oculto(s) pelo firmware da fabricante para apps externos (aux packagelist).",
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Guided Capture & Automatic Mosaic Planner Controls
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Guia do Céu & Plano de Mosaico", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = skyGuidance.enabled,
                            onClick = { onToggleGuidance(!skyGuidance.enabled) },
                            enabled = !isBusy,
                            label = { Text("Lacunas", fontSize = 10.sp) }
                        )
                        if (skyGuidance.enabled) {
                            OutlinedButton(
                                onClick = onRefreshCoverage,
                                enabled = !isBusy && !skyGuidance.isLoading,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Text("Atualizar", fontSize = 10.sp)
                            }
                        }
                    }
                }

                if (!mosaicPlan.active) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        MosaicPlanMode.entries.forEach { mode ->
                            OutlinedButton(
                                onClick = { onStartMosaic(mode) },
                                enabled = !isBusy,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(34.dp)
                            ) {
                                Text(mode.label, fontSize = 10.sp, maxLines = 1)
                            }
                        }
                    }
                } else {
                    val progress = if (mosaicPlan.tiles.isNotEmpty()) {
                        mosaicPlan.completedCount.toFloat() / mosaicPlan.tiles.size
                    } else 0f
                    Text(
                        text = if (mosaicPlan.isComplete) {
                            "Mosaico concluído (${mosaicPlan.completedCount}/${mosaicPlan.tiles.size} tiles)!"
                        } else {
                            "${mosaicPlan.mode.label}: ${mosaicPlan.completedCount}/${mosaicPlan.tiles.size} tiles (sobreposição 30%)"
                        },
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    if (mosaicPlan.steadyHoldSec > 0f) {
                        LinearProgressIndicator(
                            progress = { (mosaicPlan.steadyHoldSec / 2.0f).coerceIn(0f, 1f) },
                            color = guideColor,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = mosaicPlan.autoTriggerEnabled,
                            onClick = { onToggleMosaicAuto(!mosaicPlan.autoTriggerEnabled) },
                            enabled = !isBusy,
                            label = { Text("Auto-disparo (2s)", fontSize = 10.sp) }
                        )
                        OutlinedButton(
                            onClick = onSkipMosaicTile,
                            enabled = !isBusy && !mosaicPlan.isComplete,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(30.dp)
                        ) {
                            Text("Pular", fontSize = 10.sp)
                        }
                        OutlinedButton(
                            onClick = onStopMosaic,
                            enabled = !isBusy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(30.dp)
                        ) {
                            Text("Encerrar", fontSize = 10.sp)
                        }
                    }
                }
            }
        }

        // Intervalometer Progress Card
        if (intervalState.phase != IntervalometerPhase.IDLE) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = intervalState.statusDetail,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp
                    )
                    val progress = when (intervalState.phase) {
                        IntervalometerPhase.COUNTDOWN, IntervalometerPhase.WAITING_GPS -> 0.05f
                        IntervalometerPhase.CAPTURING ->
                            if (intervalState.totalFrames > 0) intervalState.currentFrame.toFloat() / intervalState.totalFrames else 0f
                        IntervalometerPhase.STACKING -> intervalState.stackingProgress.coerceIn(0f, 1f)
                        IntervalometerPhase.COMPLETED -> 1f
                        else -> 0f
                    }
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (intervalState.failedFrames > 0) {
                        Text(
                            text = "Frames bons: ${intervalState.goodFrames} • Pulados/falhos: ${intervalState.failedFrames}",
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 11.sp
                        )
                    }
                    intervalState.warning?.let { warn ->
                        Text(
                            text = warn,
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 11.sp
                        )
                    }
                    if (intervalState.estimatedRemainingSec > 0f && isBusy) {
                        Text(
                            text = "Restante estimado: ${formatDuration(intervalState.estimatedRemainingSec)}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        // Preserved RAW sessions notice (if a previous capture was interrupted)
        if (incompleteSessions.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Sessões RAW preservadas (${incompleteSessions.size})",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp
                    )
                    incompleteSessions.forEach { inc ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${inc.captureId.take(8)}… (${inc.frameCount} RAWs) — ${inc.reason}",
                                fontSize = 10.sp,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { onDeleteIncomplete(inc.captureId) }) {
                                Text("Limpar", fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }

        // Hardware-Assisted Closed-Loop Auto-Calibration Card (NPU / OpenCL / NNAPI)
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Modo Calibrar por Hardware (NPU)",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (calibrationState.acceleratorInfo.isNotBlank()) {
                            Text(
                                text = "Acelerador: ${calibrationState.acceleratorInfo}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    if (calibrationState.phase.isRunning) {
                        Button(
                            onClick = onCancelCalibration,
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.height(34.dp)
                        ) {
                            Text("Cancelar", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    } else {
                        Button(
                            onClick = onStartCalibration,
                            enabled = !intervalState.phase.isBusy && capabilities?.isRawSupported == true,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.height(34.dp)
                        ) {
                            Text("Calibrar Cena", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                Text(
                    text = "Dispara sondas RAW em malha fechada, analisa saturação/céu/estrelas/foco na NPU+GPU, ajusta exposição + ISO analógico + foco e revalida sem estourar.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (calibrationState.phase.isRunning) {
                    LinearProgressIndicator(
                        progress = { calibrationState.progress.coerceIn(0.02f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (calibrationState.currentAction.isNotBlank()) {
                    val statusColor = when (calibrationState.phase) {
                        CalibrationPhase.ERROR -> MaterialTheme.colorScheme.error
                        CalibrationPhase.COMPLETED -> guideColor
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                    Text(
                        text = calibrationState.currentAction,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = statusColor
                    )
                }

                calibrationState.errorMessage?.let { err ->
                    Text(text = err, fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                }

                if (calibrationState.stepsLog.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color.Black.copy(alpha = 0.28f), RoundedCornerShape(6.dp))
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        calibrationState.stepsLog.forEach { step ->
                            val badgeColor = if (step.isGood) guideColor else Color(0xFFF59E0B)
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "#%d %s (%s • ISO %d • %.2fD) → [%s]",
                                    step.stepNumber,
                                    step.stageLabel,
                                    CameraStops.formatExposure(step.actualExposureSec),
                                    step.testedIso,
                                    step.testedFocusDiopters,
                                    step.verdict
                                ),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 10.sp,
                                color = badgeColor
                            )
                            Text(
                                text = step.detail,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                calibrationState.activeProfile?.let { prof ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Perfil salvo: ${prof.summaryNote}",
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f)
                        )
                        if (!isBusy) {
                            OutlinedButton(
                                onClick = onApplySavedCalibration,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier
                                    .padding(start = 6.dp)
                                    .height(28.dp)
                            ) {
                                Text("Reaplicar", fontSize = 10.sp)
                            }
                        }
                    }
                }
            }
        }

        // Quick Capture Presets (Mosaico [NPF], Céu Urbano, Via Láctea)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            QuickCapturePreset.entries.forEach { preset ->
                OutlinedButton(
                    onClick = { onApplyPreset(preset) },
                    enabled = !isBusy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                ) {
                    Text(preset.label, fontSize = 12.sp, maxLines = 1)
                }
            }
        }

        // Manual Camera2 Controls
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Exposição", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    val rangeHint = capabilities?.let {
                        " (HAL: ${CameraStops.formatExposure(it.minExposureSeconds)}–${CameraStops.formatExposure(it.maxExposureSeconds)})"
                    } ?: ""
                    Text(
                        text = CameraStops.formatExposure(settings.exposureSeconds) + rangeHint,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp
                    )
                }
                Slider(
                    value = expStopIdx.toFloat(),
                    onValueChange = { idx ->
                        val i = idx.roundToInt().coerceIn(0, (exposureStops.size - 1).coerceAtLeast(0))
                        onExposureChange(exposureStops[i])
                    },
                    valueRange = 0f..(exposureStops.size - 1).coerceAtLeast(1).toFloat(),
                    steps = (exposureStops.size - 2).coerceAtLeast(0),
                    enabled = !isBusy
                )
                if (capabilities?.supportsMotoProExposure == true) {
                    Text(
                        text = "Modo Pro Motorola ativo: longa exposição RAW nativa desbloqueada até ${CameraStops.formatExposure(capabilities.maxExposureSeconds)} (visor rápido ≤ 1/8s para focar).",
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 11.sp
                    )
                } else if (capabilities != null && capabilities.maxExposureSeconds < 2.0f) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (settings.allowExtendedExposure) {
                                "Modo estendido ativo (confirme no HUD LIVE se o sensor aceitou)."
                            } else {
                                "HAL limita a ${CameraStops.formatExposure(capabilities.maxExposureSeconds)}. Empilhe mais frames ou teste estender:"
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 11.sp,
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = settings.allowExtendedExposure,
                            onClick = onToggleExtendedExposure,
                            enabled = !isBusy,
                            label = { Text("Estender", fontSize = 10.sp) }
                        )
                    }
                }

                // ISO across real sensor range with Analog ISO Limit awareness
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("ISO", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text(
                        text = "ISO ${settings.iso} (Analógico ≤ $maxAnalogIso)",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = if (isAboveAnalogIso) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                    )
                }
                Slider(
                    value = isoStopIdx.toFloat(),
                    onValueChange = { idx ->
                        val i = idx.roundToInt().coerceIn(0, (isoStops.size - 1).coerceAtLeast(0))
                        onIsoChange(isoStops[i])
                    },
                    valueRange = 0f..(isoStops.size - 1).coerceAtLeast(1).toFloat(),
                    steps = (isoStops.size - 2).coerceAtLeast(0),
                    enabled = !isBusy
                )
                if (isAboveAnalogIso) {
                    Text(
                        text = "Acima do limite analógico do sensor (ISO $maxAnalogIso): ganho digital aumenta ruído. " +
                            "Prefira ISO ≤ $maxAnalogIso e mais frames empilhados.",
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 11.sp
                    )
                }

                // Manual Focus + Infinity (0.0f) quick button
                val maxFocus = (capabilities?.minFocusDistance ?: 10f).coerceAtLeast(1f)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Foco Manual (Dioptrias)", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = if (settings.focusDistance < 0.01f) "∞ (0.00)" else String.format(Locale.US, "%.2f", settings.focusDistance),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp
                        )
                        OutlinedButton(
                            onClick = onInfinityFocus,
                            enabled = !isBusy,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier.height(32.dp)
                        ) {
                            Text("∞ Infinito", fontSize = 11.sp)
                        }
                    }
                }
                Slider(
                    value = settings.focusDistance.coerceIn(0f, maxFocus),
                    onValueChange = onFocusChange,
                    valueRange = 0f..maxFocus,
                    enabled = !isBusy
                )

                // Frame count (1 - 200) — κ label dynamically reflects actual settings.sigmaKappa
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        text = if (settings.frameCount == 1) {
                            "Frames (Foto única RAW)"
                        } else {
                            String.format(Locale.US, "Frames (Sigma Clipping κ=%.1f)", settings.sigmaKappa)
                        },
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text("${settings.frameCount}×", fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                }
                Slider(
                    value = settings.frameCount.toFloat(),
                    onValueChange = { onFrameCountChange(it.roundToInt()) },
                    valueRange = 1f..200f,
                    enabled = !isBusy
                )

                // Master Dark status + Capture Darks button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (matchingMasterDark != null) {
                                "Master Dark compatível (${matchingMasterDark.meta.frameCount}×)"
                            } else {
                                "Sem Master Dark para este exp/ISO ($darkCount salvos)"
                            },
                            fontSize = 11.sp,
                            color = if (matchingMasterDark != null) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                    OutlinedButton(
                        onClick = { showDarkDialog = true },
                        enabled = !isBusy && capabilities?.isRawSupported == true,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text("Capturar darks", fontSize = 11.sp)
                    }
                }

                // Timer & Stretch Mode row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Timer", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0, 3, 5, 10).forEach { sec ->
                            FilterChip(
                                selected = settings.countdownSeconds == sec,
                                onClick = { onCountdownChange(sec) },
                                enabled = !isBusy,
                                label = { Text("${sec}s", fontSize = 11.sp) }
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Revelação", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        StretchMode.entries.forEach { mode ->
                            FilterChip(
                                selected = settings.stretchMode == mode,
                                onClick = { onStretchModeChange(mode) },
                                enabled = !isBusy,
                                label = { Text(mode.label, fontSize = 10.sp) }
                            )
                        }
                    }
                }
                Text(
                    text = settings.stretchMode.description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp
                )

                val estSeconds = settings.totalEstimatedSecondsFor(capabilities)
                Text(
                    text = "Integração estimada: ${formatDuration(estSeconds)} " +
                        if (capabilities?.isMultiCameraFusion == true) {
                            "(${capabilities.fusionMemberIds.size} lentes × ${settings.frameCount} RAWs)"
                        } else if (settings.countdownSeconds > 0) {
                            "(inclui ${settings.countdownSeconds}s de estabilização)"
                        } else {
                            "(disparo imediato)"
                        },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp
                )
            }
        }

        // Capture / Cancel Action Button
        if (isBusy) {
            Button(
                onClick = onCancelCapture,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
            ) {
                val label = when {
                    intervalState.isDarkSession -> "CANCELAR DARKS"
                    intervalState.phase == IntervalometerPhase.STACKING -> "CANCELAR EMPILHAMENTO"
                    else -> "CANCELAR SEQUÊNCIA"
                }
                Text(label, fontWeight = FontWeight.Bold)
            }
        } else {
            Button(
                onClick = onStartCapture,
                enabled = capabilities?.isRawSupported == true && diskSpaceEstimate?.hasEnoughToStart != false,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) {
                Text(
                    text = when {
                        capabilities?.isMultiCameraFusion == true ->
                            "FUSÃO MULTI-CÂMERA (${capabilities.fusionMemberIds.size} LENTES × ${settings.frameCount})"
                        settings.frameCount == 1 ->
                            "CAPTURAR FOTO RAW (1×)"
                        else ->
                            "INICIAR CAPTURA RAW + EMPILHAMENTO (${settings.frameCount}×)"
                    },
                    fontWeight = FontWeight.Bold
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

/**
 * Configures TextureView Matrix for distortion-free center-crop preview across
 * portrait/landscape display rotations and camera sensor aspect ratios.
 */
private fun configurePreviewTransform(
    textureView: TextureView,
    viewWidth: Int,
    viewHeight: Int,
    previewSize: Size,
    sensorOrientation: Int
) {
    if (viewWidth <= 0 || viewHeight <= 0 || previewSize.width <= 0 || previewSize.height <= 0) return

    val rotation = textureView.display?.rotation ?: Surface.ROTATION_0
    val matrix = Matrix()
    val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
    val centerX = viewRect.centerX()
    val centerY = viewRect.centerY()

    if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
        val bufferRect = RectF(0f, 0f, previewSize.height.toFloat(), previewSize.width.toFloat())
        bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
        matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
        val scale = maxOf(
            viewHeight.toFloat() / previewSize.height.toFloat(),
            viewWidth.toFloat() / previewSize.width.toFloat()
        )
        matrix.postScale(scale, scale, centerX, centerY)
        matrix.postRotate((90 * (rotation - 2)).toFloat(), centerX, centerY)
    } else {
        val sensorRotated = (sensorOrientation == 90 || sensorOrientation == 270)
        val bufW = if (sensorRotated) previewSize.height.toFloat() else previewSize.width.toFloat()
        val bufH = if (sensorRotated) previewSize.width.toFloat() else previewSize.height.toFloat()

        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val bufAspect = bufW / bufH

        val scaleX: Float
        val scaleY: Float
        if (viewAspect > bufAspect) {
            scaleX = 1f
            scaleY = viewAspect / bufAspect
        } else {
            scaleX = bufAspect / viewAspect
            scaleY = 1f
        }
        matrix.setScale(scaleX, scaleY, centerX, centerY)
        if (rotation == Surface.ROTATION_180) {
            matrix.postRotate(180f, centerX, centerY)
        }
    }

    textureView.setTransform(matrix)
}

private fun formatDuration(totalSec: Float): String {
    if (totalSec < 1f) return "<1s"
    val s = totalSec.roundToInt().coerceAtLeast(0)
    val min = s / 60
    val rem = s % 60
    return if (min > 0) "${min}m ${rem}s" else "${rem}s"
}
