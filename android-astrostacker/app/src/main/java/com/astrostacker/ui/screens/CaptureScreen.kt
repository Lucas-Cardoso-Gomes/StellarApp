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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.text.style.TextOverflow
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
import com.astrostacker.storage.DiskSpaceChecker
import com.astrostacker.storage.DiskSpaceEstimate
import com.astrostacker.storage.StorageUsageBreakdown
import com.astrostacker.storage.MasterDarkRecord
import com.astrostacker.storage.MasterFlatRecord
import com.astrostacker.ui.viewmodel.QuickCapturePreset
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private enum class ControlPanelTab(val label: String) {
    MANUAL("Manual"),
    CALIBRATION("Calibração"),
    MOSAIC("Mosaico"),
    OPTIONS("Opções")
}

private enum class ManualParam(val shortLabel: String) {
    EXPOSURE("EXP"),
    ISO("ISO"),
    FOCUS("FOCO"),
    FRAMES("FRAMES")
}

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
    matchingMasterFlat: MasterFlatRecord?,
    flatCount: Int,
    diskSpaceEstimate: DiskSpaceEstimate?,
    storageBreakdown: StorageUsageBreakdown?,
    ignoreStorageWarning: Boolean,
    skyGuidance: SkyGuidanceState,
    mosaicPlan: MosaicPlanState,
    compassCalibration: CompassCalibration,
    incompleteSessions: List<IncompleteSessionInfo>,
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
    onStartFlatCapture: () -> Unit,
    onDeleteMatchingFlat: () -> Unit,
    onCancelCapture: () -> Unit,
    onToggleGuidance: (Boolean) -> Unit,
    onRefreshCoverage: () -> Unit,
    onStartMosaic: (MosaicPlanMode) -> Unit,
    onStopMosaic: () -> Unit,
    onToggleMosaicAuto: (Boolean) -> Unit,
    onSkipMosaicTile: () -> Unit,
    onDeleteIncomplete: (String) -> Unit,
    onCleanSolvedSessions: () -> Unit,
    onSelectCamera: (String) -> Unit,
    onToggleIgnoreStorageWarning: (Boolean) -> Unit
) {
    val isBusy = intervalState.phase.isBusy || calibrationState.phase.isRunning
    var showDarkDialog by remember { mutableStateOf(false) }
    var showFlatDialog by remember { mutableStateOf(false) }
    var showCleanSolvedDialog by remember { mutableStateOf(false) }
    var activeTab by remember { mutableStateOf(ControlPanelTab.MANUAL) }
    var selectedParam by remember { mutableStateOf(ManualParam.EXPOSURE) }
    var showCalibLog by remember { mutableStateOf(false) }

    if (showFlatDialog) {
        AlertDialog(
            onDismissRequest = { showFlatDialog = false },
            title = { Text("Capturar Master Flat (15×)") },
            text = {
                Text(
                    "Remove o círculo claro central (vinhetamento da lente) e manchas de poeira.\n\n" +
                        "1. Mantenha o foco em ∞.\n" +
                        "2. Coloque uma folha de papel ou tecido branco bem esticado sobre a lente e aponte para uma tela branca uniforme ou céu do crepúsculo.\n\n" +
                        "A exposição será ajustada automaticamente (~50% do sinal linear no ISO base) e o Master Flat valerá para todas as exposições e ISOs."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showFlatDialog = false
                        onStartFlatCapture()
                    }
                ) {
                    Text("Iniciar Flats", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showFlatDialog = false }) {
                    Text("Cancelar")
                }
            }
        )
    }

    if (showDarkDialog) {
        AlertDialog(
            onDismissRequest = { showDarkDialog = false },
            title = { Text("Capturar Master Dark (9×)") },
            text = {
                Text(
                    "Tampe completamente a lente traseira (sem nenhuma entrada de luz).\n\n" +
                        "Serão capturados 9 frames em ${CameraStops.formatExposure(settings.exposureSeconds)} @ ISO ${settings.iso} " +
                        "para subtrair ruído térmico e pixels quentes."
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

    if (showCleanSolvedDialog) {
        val count = storageBreakdown?.solvedSessionsCount ?: 0
        val sizeStr = DiskSpaceChecker.formatMb(storageBreakdown?.solvedSessionsBytes ?: 0L)
        AlertDialog(
            onDismissRequest = { showCleanSolvedDialog = false },
            title = { Text("Limpar sessões já enviadas") },
            text = {
                Text(
                    "Serão removidos do telefone $count arquivo(s) de sessão já resolvidos no observatório ($sizeStr). As fotos continuarão salvas no servidor.",
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showCleanSolvedDialog = false
                        onCleanSolvedSessions()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Limpar ($sizeStr)")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCleanSolvedDialog = false }) {
                    Text("Cancelar")
                }
            }
        )
    }

    // Consolidated single-line critical warning (if any)
    val isLowStorageBlocked = diskSpaceEstimate?.hasEnoughToStart == false && !ignoreStorageWarning
    val isShowingLowStorageBanner = cameraError.isNullOrBlank() &&
        !(capabilities != null && !capabilities.isFullyCompatible) &&
        isLowStorageBlocked
    val alertBannerText: String? = when {
        !cameraError.isNullOrBlank() -> cameraError
        capabilities != null && !capabilities.isFullyCompatible ->
            "Hardware ${capabilities.hardwareLevelLabel} (RAW=${capabilities.isRawSupported}) — controle manual limitado."
        isLowStorageBlocked -> diskSpaceEstimate?.warningMessage
        pointing.needsCompassCalibration -> "Bússola descalibrada — mova o celular em formato de 8."
        else -> null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Optional compact alert banner (only shown when something needs attention)
        if (!alertBannerText.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.error.copy(alpha = 0.18f))
                    .padding(start = 10.dp, end = if (isShowingLowStorageBanner) 4.dp else 10.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = alertBannerText,
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (isShowingLowStorageBanner) {
                    TextButton(
                        onClick = { onToggleIgnoreStorageWarning(true) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text(
                            text = "Ignorar",
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        // Viewfinder takes flexible remaining vertical space
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(12.dp))
                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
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
                    if (redNightVision) {
                        tv.setLayerType(View.LAYER_TYPE_HARDWARE, redNightPaint)
                        tv.alpha = 0.78f
                    } else {
                        tv.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                        tv.alpha = 1.0f
                    }
                }
            )

            if (redNightVision) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0x33660000))
                )
            }

            // Minimal reticle + guided arrow overlay
            val reticleColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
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

                // Subtle central focus crosshair
                drawCircle(
                    color = reticleColor,
                    radius = 24f,
                    center = Offset(cx, cy),
                    style = Stroke(1.6f)
                )
                drawLine(reticleColor, Offset(cx - 36f, cy), Offset(cx - 12f, cy), strokeWidth = 1.6f)
                drawLine(reticleColor, Offset(cx + 12f, cy), Offset(cx + 36f, cy), strokeWidth = 1.6f)
                drawLine(reticleColor, Offset(cx, cy - 36f), Offset(cx, cy - 12f), strokeWidth = 1.6f)
                drawLine(reticleColor, Offset(cx, cy + 12f), Offset(cx, cy + 36f), strokeWidth = 1.6f)

                if (targetDeltaAz != null && targetDeltaAlt != null && targetErrorDeg != null) {
                    val onTarget = targetErrorDeg <= (if (activeMosaicTile != null) mosaicPlan.toleranceDeg.toDouble() else 4.0)
                    val arrowColor = if (onTarget) guideColor else Color(0xFFF59E0B)
                    if (onTarget) {
                        drawCircle(
                            color = guideColor,
                            radius = 34f,
                            center = Offset(cx, cy),
                            style = Stroke(3.2f)
                        )
                    } else {
                        val angle = atan2(-targetDeltaAlt, targetDeltaAz).toFloat()
                        val rStart = 48f
                        val rTip = 96f
                        val sx = cx + cos(angle) * rStart
                        val sy = cy + sin(angle) * rStart
                        val tx = cx + cos(angle) * rTip
                        val ty = cy + sin(angle) * rTip
                        drawLine(arrowColor, Offset(sx, sy), Offset(tx, ty), strokeWidth = 3.5f)
                        val headLen = 16f
                        val path = Path().apply {
                            moveTo(tx, ty)
                            lineTo(tx + cos(angle + 2.55f) * headLen, ty + sin(angle + 2.55f) * headLen)
                            lineTo(tx + cos(angle - 2.55f) * headLen, ty + sin(angle - 2.55f) * headLen)
                            close()
                        }
                        drawPath(path, color = arrowColor)
                    }
                }
            }

            // Compact Telemetry Pill (top-left)
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = String.format(
                            Locale.US,
                            "AZ %.0f° · ALT %.0f°",
                            pointing.azimuthTrueDeg, pointing.altitudeDeg
                        ),
                        color = MaterialTheme.colorScheme.onBackground,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (pointing.hasGpsFix) guideColor else MaterialTheme.colorScheme.error)
                    )
                    Text(
                        text = if (pointing.hasGpsFix) "GPS" else "Sem GPS",
                        color = if (pointing.hasGpsFix) guideColor else MaterialTheme.colorScheme.error,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                }

                val activeTags = buildList {
                    if (matchingMasterFlat != null) add("FLAT")
                    if (matchingMasterDark != null) add("DARK")
                    if (calibrationState.activeProfile != null) add("NPU")
                }
                if (activeTags.isNotEmpty() || liveFeedback.actualExposureNs > 0L) {
                    val liveText = if (liveFeedback.actualExposureNs > 0L) {
                        val exp = CameraStops.formatExposure((liveFeedback.actualExposureNs / 1_000_000_000.0).toFloat())
                        "$exp · ISO ${liveFeedback.actualIso}"
                    } else ""
                    val tagsStr = if (activeTags.isNotEmpty()) activeTags.joinToString(" · ") else ""
                    val line = listOf(liveText, tagsStr).filter { it.isNotEmpty() }.joinToString("  |  ")
                    Text(
                        text = line,
                        color = MaterialTheme.colorScheme.primary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                }
            }

            // Guided / Mosaic Target HUD (top-right, ONLY when active)
            if (activeMosaicTile != null || skyGuidance.enabled) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 5.dp),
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
                        val steadyTxt = when {
                            mosaicPlan.steadyHoldSec > 0f -> String.format(Locale.US, "Disparando %.1fs…", 2.0f - mosaicPlan.steadyHoldSec)
                            err <= mosaicPlan.toleranceDeg -> if (pointing.isSteady) "No alvo ✓" else "Estabilize…"
                            else -> String.format(Locale.US, "Δ%.1f° → siga seta", err)
                        }
                        Text(
                            text = steadyTxt,
                            color = if (err <= mosaicPlan.toleranceDeg) guideColor else Color(0xFFF59E0B),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp
                        )
                    } else if (skyGuidance.enabled) {
                        Text(
                            text = "Cobertura ${skyGuidance.currentFovCoveragePct}%",
                            color = MaterialTheme.colorScheme.primary,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp
                        )
                        val sub = when {
                            skyGuidance.isLoading -> "Carregando…"
                            skyGuidance.error != null -> "Sem dados"
                            skyGuidance.angularDistDeg != null -> String.format(Locale.US, "Lacuna a %.1f°", skyGuidance.angularDistDeg)
                            skyGuidance.hasCoverageData -> "Céu coberto ✓"
                            else -> ""
                        }
                        if (sub.isNotEmpty()) {
                            Text(
                                text = sub,
                                color = Color(0xFFF59E0B),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            }

            // Viewfinder Auto/Manual toggle + lens switcher (bottom-left)
            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalButton(
                    onClick = onTogglePreviewAuto,
                    enabled = !isBusy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = if (settings.previewAutoExposure) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            Color.Black.copy(alpha = 0.68f)
                        },
                        contentColor = if (settings.previewAutoExposure) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                    ),
                    modifier = Modifier.height(30.dp)
                ) {
                    Text(
                        text = if (settings.previewAutoExposure) "Visor Auto" else "Visor Manual",
                        fontSize = 11.sp
                    )
                }

                if (availableCameras.size > 1) {
                    availableCameras.forEach { cam ->
                        val isActiveCam = capabilities?.cameraId == cam.cameraId
                        FilledTonalButton(
                            onClick = { onSelectCamera(cam.cameraId) },
                            enabled = !isBusy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = if (isActiveCam) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    Color.Black.copy(alpha = 0.68f)
                                },
                                contentColor = if (isActiveCam) {
                                    MaterialTheme.colorScheme.onPrimary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                }
                            ),
                            modifier = Modifier.height(30.dp)
                        ) {
                            Text(cam.shortLensBadge, fontSize = 10.5.sp)
                        }
                    }
                }
            }

            // Focus Assist Zoom pills (bottom-right)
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
                            containerColor = if (selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.68f),
                            contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
                        ),
                        modifier = Modifier.height(30.dp)
                    ) {
                        Text("${z.toInt()}×", fontSize = 11.sp)
                    }
                }
            }
        }

        // Active capture / calibration progress strip (ONLY visible when running or finished with message)
        if (intervalState.phase != IntervalometerPhase.IDLE) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = intervalState.statusDetail,
                            color = if (intervalState.phase == IntervalometerPhase.ERROR) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            fontWeight = FontWeight.Medium,
                            fontSize = 12.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (intervalState.estimatedRemainingSec > 0f && isBusy) {
                            Text(
                                text = formatDuration(intervalState.estimatedRemainingSec),
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.primary,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }
                    }
                    if (intervalState.phase.isBusy) {
                        val progress = when (intervalState.phase) {
                            IntervalometerPhase.COUNTDOWN, IntervalometerPhase.WAITING_GPS -> 0.05f
                            IntervalometerPhase.CAPTURING ->
                                if (intervalState.totalFrames > 0) intervalState.currentFrame.toFloat() / intervalState.totalFrames else 0f
                            IntervalometerPhase.STACKING -> intervalState.stackingProgress.coerceIn(0f, 1f)
                            else -> 0f
                        }
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    }
                    intervalState.warning?.let { warn ->
                        Text(text = warn, color = MaterialTheme.colorScheme.error, fontSize = 10.5.sp)
                    }
                }
            }
        } else if (calibrationState.phase.isRunning) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        text = calibrationState.currentAction.ifBlank { "Calibrando cena..." },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    LinearProgressIndicator(
                        progress = { calibrationState.progress.coerceIn(0.02f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        // Compact Segmented Control Bar: Manual | Calibração | Mosaico | Opções
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            ControlPanelTab.entries.forEach { tab ->
                val selected = activeTab == tab
                val hasDot = (tab == ControlPanelTab.CALIBRATION && (matchingMasterFlat != null || matchingMasterDark != null)) ||
                    (tab == ControlPanelTab.MOSAIC && (mosaicPlan.active || skyGuidance.enabled))
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                            else Color.Transparent
                        )
                        .clickable { activeTab = tab }
                        .padding(vertical = 7.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = tab.label,
                            fontSize = 11.5.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                        if (hasDot) {
                            Box(
                                modifier = Modifier
                                    .size(5.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary)
                            )
                        }
                    }
                }
            }
        }

        // Active Tab Panel (bounded height so viewfinder and shutter bar always remain visible)
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 225.dp)
        ) {
            Column(
                modifier = Modifier
                    .padding(10.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (activeTab) {
                    ControlPanelTab.MANUAL -> {
                        // 4 Pro Camera Parameter Tiles (tap to adjust with single focused slider)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            ParamTile(
                                label = ManualParam.EXPOSURE.shortLabel,
                                value = CameraStops.formatExposure(settings.exposureSeconds),
                                selected = selectedParam == ManualParam.EXPOSURE,
                                warn = false,
                                modifier = Modifier.weight(1f),
                                onClick = { selectedParam = ManualParam.EXPOSURE }
                            )
                            ParamTile(
                                label = ManualParam.ISO.shortLabel,
                                value = "${settings.iso}",
                                selected = selectedParam == ManualParam.ISO,
                                warn = isAboveAnalogIso,
                                modifier = Modifier.weight(1f),
                                onClick = { selectedParam = ManualParam.ISO }
                            )
                            ParamTile(
                                label = ManualParam.FOCUS.shortLabel,
                                value = if (settings.focusDistance < 0.01f) "∞" else String.format(Locale.US, "%.1fD", settings.focusDistance),
                                selected = selectedParam == ManualParam.FOCUS,
                                warn = false,
                                modifier = Modifier.weight(1f),
                                onClick = { selectedParam = ManualParam.FOCUS }
                            )
                            ParamTile(
                                label = ManualParam.FRAMES.shortLabel,
                                value = "${settings.frameCount}×",
                                selected = selectedParam == ManualParam.FRAMES,
                                warn = false,
                                modifier = Modifier.weight(1f),
                                onClick = { selectedParam = ManualParam.FRAMES }
                            )
                        }

                        // Focused Single Slider for the selected parameter
                        when (selectedParam) {
                            ManualParam.EXPOSURE -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Exposição: ${CameraStops.formatExposure(settings.exposureSeconds)}",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    if (capabilities != null && !capabilities.supportsMotoProExposure && capabilities.maxExposureSeconds < 2.0f) {
                                        FilterChip(
                                            selected = settings.allowExtendedExposure,
                                            onClick = onToggleExtendedExposure,
                                            enabled = !isBusy,
                                            label = { Text("Estender", fontSize = 10.sp) }
                                        )
                                    } else {
                                        capabilities?.let {
                                            Text(
                                                text = "máx ${CameraStops.formatExposure(it.maxExposureSeconds)}",
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 10.5.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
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
                            }

                            ManualParam.ISO -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "ISO ${settings.iso}",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = if (isAboveAnalogIso) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = if (isAboveAnalogIso) "Ganho digital (> $maxAnalogIso)" else "Analógico ≤ $maxAnalogIso",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.5.sp,
                                        color = if (isAboveAnalogIso) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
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
                            }

                            ManualParam.FOCUS -> {
                                val maxFocus = (capabilities?.minFocusDistance ?: 10f).coerceAtLeast(1f)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (settings.focusDistance < 0.01f) "Foco: ∞ Infinito" else String.format(Locale.US, "Foco: %.2f D", settings.focusDistance),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    OutlinedButton(
                                        onClick = onInfinityFocus,
                                        enabled = !isBusy,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                        modifier = Modifier.height(28.dp)
                                    ) {
                                        Text("∞ Infinito", fontSize = 10.5.sp)
                                    }
                                }
                                Slider(
                                    value = settings.focusDistance.coerceIn(0f, maxFocus),
                                    onValueChange = onFocusChange,
                                    valueRange = 0f..maxFocus,
                                    enabled = !isBusy
                                )
                            }

                            ManualParam.FRAMES -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (settings.frameCount == 1) "Foto única RAW" else "Empilhamento Sigma (κ=${settings.sigmaKappa})",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = "${settings.frameCount} frames",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Slider(
                                    value = settings.frameCount.toFloat(),
                                    onValueChange = { onFrameCountChange(it.roundToInt()) },
                                    valueRange = 1f..200f,
                                    enabled = !isBusy
                                )
                                diskSpaceEstimate?.let { est ->
                                    Text(
                                        text = "Livre: ${DiskSpaceChecker.formatMb(est.availableBytes)} • Estimado: ${DiskSpaceChecker.formatMb(est.rawBytes + est.outputBytes)}" +
                                            (if (est.willUseZeroTempMode && settings.frameCount > 1) " • modo 2-passos" else ""),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        color = if (!est.hasEnoughToStart && !ignoreStorageWarning) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                            }
                        }

                        // Compact Quick Presets row
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            QuickCapturePreset.entries.forEach { preset ->
                                OutlinedButton(
                                    onClick = { onApplyPreset(preset) },
                                    enabled = !isBusy,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(30.dp)
                                ) {
                                    Text(preset.label, fontSize = 11.sp, maxLines = 1)
                                }
                            }
                        }
                    }

                    ControlPanelTab.CALIBRATION -> {
                        // Master Flat row
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Master Flat (Vinhetamento)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    text = if (matchingMasterFlat != null) {
                                        String.format(
                                            Locale.US,
                                            "Ativo (%d× • bordas %.0f%%)",
                                            matchingMasterFlat.meta.frameCount,
                                            matchingMasterFlat.meta.cornerToCenterRatio * 100f
                                        )
                                    } else {
                                        "Nenhum salvo ($flatCount)"
                                    },
                                    fontSize = 11.sp,
                                    color = if (matchingMasterFlat != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (matchingMasterFlat != null) {
                                    TextButton(
                                        onClick = onDeleteMatchingFlat,
                                        enabled = !isBusy,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.height(30.dp)
                                    ) {
                                        Text("Limpar", fontSize = 10.5.sp, color = MaterialTheme.colorScheme.error)
                                    }
                                }
                                OutlinedButton(
                                    onClick = { showFlatDialog = true },
                                    enabled = !isBusy && capabilities?.isRawSupported == true,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                    modifier = Modifier.height(30.dp)
                                ) {
                                    Text(if (matchingMasterFlat != null) "Refazer" else "Capturar", fontSize = 11.sp)
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))

                        // Master Dark row
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Master Dark (Ruído Térmico)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    text = if (matchingMasterDark != null) {
                                        "Compatível (${matchingMasterDark.meta.frameCount}×)"
                                    } else {
                                        "Sem par p/ ${CameraStops.formatExposure(settings.exposureSeconds)} @ ISO ${settings.iso} ($darkCount)"
                                    },
                                    fontSize = 11.sp,
                                    color = if (matchingMasterDark != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            OutlinedButton(
                                onClick = { showDarkDialog = true },
                                enabled = !isBusy && capabilities?.isRawSupported == true,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Text("Capturar", fontSize = 11.sp)
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))

                        // NPU Closed-Loop Scene Auto-Calibration row
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Auto-Calibração NPU", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    text = calibrationState.activeProfile?.summaryNote
                                        ?: calibrationState.acceleratorInfo.ifBlank { "Ajusta exposição, ISO e foco" },
                                    fontSize = 10.5.sp,
                                    color = if (calibrationState.activeProfile != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (calibrationState.activeProfile != null && !isBusy) {
                                    TextButton(
                                        onClick = onApplySavedCalibration,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.height(30.dp)
                                    ) {
                                        Text("Aplicar", fontSize = 10.5.sp)
                                    }
                                }
                                if (calibrationState.phase.isRunning) {
                                    Button(
                                        onClick = onCancelCalibration,
                                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                        modifier = Modifier.height(30.dp)
                                    ) {
                                        Text("Parar", fontSize = 11.sp)
                                    }
                                } else {
                                    Button(
                                        onClick = onStartCalibration,
                                        enabled = !intervalState.phase.isBusy && capabilities?.isRawSupported == true,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                        modifier = Modifier.height(30.dp)
                                    ) {
                                        Text("Calibrar", fontSize = 11.sp)
                                    }
                                }
                            }
                        }

                        calibrationState.errorMessage?.let { err ->
                            Text(text = err, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.error)
                        }

                        if (calibrationState.stepsLog.isNotEmpty()) {
                            TextButton(
                                onClick = { showCalibLog = !showCalibLog },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.height(24.dp)
                            ) {
                                Text(
                                    text = if (showCalibLog) "Ocultar log (${calibrationState.stepsLog.size})" else "Ver log (${calibrationState.stepsLog.size} passos)",
                                    fontSize = 10.5.sp
                                )
                            }
                            if (showCalibLog) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(Color.Black.copy(alpha = 0.28f), RoundedCornerShape(6.dp))
                                        .padding(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    calibrationState.stepsLog.forEach { step ->
                                        Text(
                                            text = String.format(
                                                Locale.US,
                                                "#%d %s (%s ISO %d) → %s",
                                                step.stepNumber,
                                                step.stageLabel,
                                                CameraStops.formatExposure(step.actualExposureSec),
                                                step.testedIso,
                                                step.verdict
                                            ),
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 9.5.sp,
                                            color = if (step.isGood) guideColor else Color(0xFFF59E0B)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    ControlPanelTab.MOSAIC -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Guia de Lacunas no Céu", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                FilterChip(
                                    selected = skyGuidance.enabled,
                                    onClick = { onToggleGuidance(!skyGuidance.enabled) },
                                    enabled = !isBusy,
                                    label = { Text("Ativar", fontSize = 10.5.sp) }
                                )
                                if (skyGuidance.enabled) {
                                    OutlinedButton(
                                        onClick = onRefreshCoverage,
                                        enabled = !isBusy && !skyGuidance.isLoading,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                        modifier = Modifier.height(30.dp)
                                    ) {
                                        Text("Atualizar", fontSize = 10.5.sp)
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))

                        if (!mosaicPlan.active) {
                            Text("Iniciar Plano de Mosaico (30% sobreposição)", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                MosaicPlanMode.entries.forEach { mode ->
                                    OutlinedButton(
                                        onClick = { onStartMosaic(mode) },
                                        enabled = !isBusy,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(32.dp)
                                    ) {
                                        Text(mode.label, fontSize = 10.5.sp, maxLines = 1)
                                    }
                                }
                            }
                        } else {
                            val progress = if (mosaicPlan.tiles.isNotEmpty()) {
                                mosaicPlan.completedCount.toFloat() / mosaicPlan.tiles.size
                            } else 0f
                            Text(
                                text = "${mosaicPlan.mode.label}: ${mosaicPlan.completedCount}/${mosaicPlan.tiles.size} tiles",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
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
                                    label = { Text("Auto 2s", fontSize = 10.5.sp) }
                                )
                                OutlinedButton(
                                    onClick = onSkipMosaicTile,
                                    enabled = !isBusy && !mosaicPlan.isComplete,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                    modifier = Modifier.height(30.dp)
                                ) {
                                    Text("Pular", fontSize = 10.5.sp)
                                }
                                OutlinedButton(
                                    onClick = onStopMosaic,
                                    enabled = !isBusy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                    modifier = Modifier.height(30.dp)
                                ) {
                                    Text("Encerrar", fontSize = 10.5.sp)
                                }
                            }
                        }
                    }

                    ControlPanelTab.OPTIONS -> {
                        // Timer row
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

                        // Stretch mode row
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

                        // Storage warning bypass + usage breakdown
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Armazenamento", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                            FilterChip(
                                selected = ignoreStorageWarning,
                                onClick = { onToggleIgnoreStorageWarning(!ignoreStorageWarning) },
                                enabled = !isBusy,
                                label = {
                                    Text(
                                        text = if (ignoreStorageWarning) "Aviso ignorado" else "Ignorar aviso",
                                        fontSize = 10.5.sp
                                    )
                                }
                            )
                        }

                        storageBreakdown?.let { usage ->
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    text = "Livre: ${DiskSpaceChecker.formatMb(usage.availableBytes)} • App: ${DiskSpaceChecker.formatMb(usage.totalAppBytes)} " +
                                        "(sessões ${DiskSpaceChecker.formatMb(usage.sessionsBytes)} · darks ${DiskSpaceChecker.formatMb(usage.darksBytes)} · flats ${DiskSpaceChecker.formatMb(usage.flatsBytes)})",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (usage.solvedSessionsCount > 0) {
                                    OutlinedButton(
                                        onClick = { showCleanSolvedDialog = true },
                                        enabled = !isBusy,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                        modifier = Modifier.height(28.dp)
                                    ) {
                                        Text(
                                            text = "Limpar enviadas (${usage.solvedSessionsCount} • ${DiskSpaceChecker.formatMb(usage.solvedSessionsBytes)})",
                                            fontSize = 10.5.sp,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            }
                        }

                        // Compact hardware & compass summary
                        capabilities?.let { cap ->
                            Text(
                                text = "${cap.lensLabel} • ${cap.specsSummary} • FOV ${String.format(Locale.US, "%.0f°×%.0f°", fovH, fovV)}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (compassCalibration.sampleCount > 0) {
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "Bússola calibrada (%d solves): ΔAz %+.1f° · ΔAlt %+.1f°",
                                    compassCalibration.sampleCount,
                                    compassCalibration.azOffsetDeg,
                                    compassCalibration.altOffsetDeg
                                ),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        diskSpaceEstimate?.warningMessage?.let { warn ->
                            val label = if (!diskSpaceEstimate.hasEnoughToStart && ignoreStorageWarning) {
                                "Aviso ignorado: $warn"
                            } else {
                                warn
                            }
                            if (diskSpaceEstimate.hasEnoughToStart || ignoreStorageWarning) {
                                Text(text = label, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }

                        if (incompleteSessions.isNotEmpty()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
                            Text(
                                text = "RAWs interrompidos (${incompleteSessions.size})",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            incompleteSessions.forEach { inc ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "${inc.captureId.take(8)}… (${inc.frameCount} RAWs)",
                                        fontSize = 10.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(
                                        onClick = { onDeleteIncomplete(inc.captureId) },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.height(26.dp)
                                    ) {
                                        Text("Limpar", fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Fixed Bottom Shutter / Cancel Action Bar (always reachable without scrolling!)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${settings.frameCount}× ${CameraStops.formatExposure(settings.exposureSeconds)} • ISO ${settings.iso}",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "Total ~${formatDuration(settings.totalEstimatedSeconds)}" +
                        (if (matchingMasterFlat != null) " • Flat" else "") +
                        (if (matchingMasterDark != null) " • Dark" else ""),
                    fontSize = 10.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (isBusy) {
                Button(
                    onClick = {
                        if (calibrationState.phase.isRunning) onCancelCalibration() else onCancelCapture()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.height(46.dp)
                ) {
                    val label = when {
                        calibrationState.phase.isRunning -> "PARAR"
                        intervalState.isDarkSession -> "PARAR DARKS"
                        intervalState.isFlatSession -> "PARAR FLATS"
                        intervalState.phase == IntervalometerPhase.STACKING -> "CANCELAR"
                        else -> "PARAR"
                    }
                    Text(label, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            } else {
                Button(
                    onClick = onStartCapture,
                    enabled = capabilities?.isRawSupported == true && (diskSpaceEstimate?.hasEnoughToStart != false || ignoreStorageWarning),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 22.dp, vertical = 0.dp),
                    modifier = Modifier.height(46.dp)
                ) {
                    Text(
                        text = if (settings.frameCount == 1) "CAPTURAR" else "CAPTURAR (${settings.frameCount}×)",
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun ParamTile(
    label: String,
    value: String,
    selected: Boolean,
    warn: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val bg = if (selected) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
    }
    val border = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = label,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Medium,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Bold,
            color = when {
                warn -> MaterialTheme.colorScheme.error
                selected -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurface
            },
            maxLines = 1
        )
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
