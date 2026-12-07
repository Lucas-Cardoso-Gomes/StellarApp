package com.astrostacker.ui.screens

import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.astrostacker.data.model.CameraCapabilitiesInfo
import com.astrostacker.data.model.CameraStops
import com.astrostacker.data.model.CaptureSettings
import com.astrostacker.data.model.IntervalometerPhase
import com.astrostacker.data.model.IntervalometerState
import com.astrostacker.data.model.LiveCameraFeedback
import com.astrostacker.data.model.LivePointingState
import com.astrostacker.data.model.StretchMode
import com.astrostacker.sensors.CelestialTelemetryCollector
import com.astrostacker.ui.viewmodel.QuickCapturePreset
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun CaptureScreen(
    capabilities: CameraCapabilitiesInfo?,
    availableCameras: List<CameraCapabilitiesInfo>,
    settings: CaptureSettings,
    intervalState: IntervalometerState,
    pointing: LivePointingState,
    liveFeedback: LiveCameraFeedback,
    cameraError: String?,
    onSelectCamera: (String) -> Unit,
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
    onStartCapture: () -> Unit,
    onCancelCapture: () -> Unit
) {
    val isBusy = intervalState.phase == IntervalometerPhase.COUNTDOWN ||
        intervalState.phase == IntervalometerPhase.CAPTURING ||
        intervalState.phase == IntervalometerPhase.STACKING

    val fovH = capabilities?.let {
        CelestialTelemetryCollector.computeFovDeg(it.sensorWidthMm.toDouble(), it.focalLengthMm.toDouble())
    } ?: 0.0
    val fovV = capabilities?.let {
        CelestialTelemetryCollector.computeFovDeg(it.sensorHeightMm.toDouble(), it.focalLengthMm.toDouble())
    } ?: 0.0

    val exposureStops = remember(capabilities?.exposureRangeNs, settings.allowExtendedExposure) {
        CameraStops.buildExposureStops(
            capabilities?.exposureRangeNs ?: (500_000L..30_000_000_000L),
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

        // Viewfinder + Focus Assist Crosshair + Live Telemetry HUD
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
                }
            )

            // Focus reticle overlay
            val reticleColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = size.width / 2f
                val cy = size.height / 2f
                drawCircle(
                    color = reticleColor,
                    radius = 28f,
                    center = Offset(cx, cy),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(2f)
                )
                drawLine(reticleColor, Offset(cx - 42f, cy), Offset(cx - 14f, cy), strokeWidth = 2f)
                drawLine(reticleColor, Offset(cx + 14f, cy), Offset(cx + 42f, cy), strokeWidth = 2f)
                drawLine(reticleColor, Offset(cx, cy - 42f), Offset(cx, cy - 14f), strokeWidth = 2f)
                drawLine(reticleColor, Offset(cx, cy + 14f), Offset(cx, cy + 42f), strokeWidth = 2f)
            }

            // Telemetry + Real Camera2 Feedback HUD top-left
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(6.dp))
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
                Text(
                    text = String.format(
                        Locale.US,
                        "FOV %.1f°×%.1f° | ACC %d | GPS %s",
                        fovH, fovV, pointing.sensorAccuracy, if (pointing.hasGpsFix) "OK" else "..."
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
                if (liveFeedback.actualExposureNs > 0L || liveFeedback.actualIso > 0) {
                    val liveExp = CameraStops.formatExposure((liveFeedback.actualExposureNs / 1_000_000_000.0).toFloat())
                    val calBadges = buildList {
                        if (capabilities?.hasColorCalibration == true) add("D65")
                        if (liveFeedback.hasLensShadingMap) add("LSC")
                        if (liveFeedback.hasDynamicBlackLevel) add("DBL")
                    }.joinToString("·")
                    Text(
                        text = "LIVE: $liveExp • ISO ${liveFeedback.actualIso}" +
                            if (calBadges.isNotEmpty()) " [$calBadges]" else "",
                        color = MaterialTheme.colorScheme.primary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                }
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
                        IntervalometerPhase.COUNTDOWN -> 0.05f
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

        // Multi-lens RAW camera selector (shown when device exposes >1 RAW back lens)
        val rawCameras = remember(availableCameras) { availableCameras.filter { it.isRawSupported } }
        if (rawCameras.size > 1) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Lente:", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                rawCameras.forEach { cam ->
                    val label = String.format(
                        Locale.US,
                        "ID %s (%.1fmm • máx %s)",
                        cam.cameraId,
                        cam.focalLengthMm,
                        CameraStops.formatExposure(cam.maxExposureSeconds)
                    )
                    FilterChip(
                        selected = capabilities?.cameraId == cam.cameraId,
                        onClick = { onSelectCamera(cam.cameraId) },
                        enabled = !isBusy,
                        label = { Text(label, fontSize = 10.sp) }
                    )
                }
            }
        }

        // Quick Capture Presets (automatically adapted to sensor limits & analog ISO)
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
                // Exposure across full real sensor shutter range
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
                if (capabilities != null && capabilities.maxExposureSeconds < 2.0f) {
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

                // Frame count (1 - 200)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        text = if (settings.frameCount == 1) "Frames (Foto única RAW)" else "Frames (Sigma Clipping κ=2.5)",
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

                Text(
                    text = "Integração estimada: ${formatDuration(settings.totalEstimatedSeconds)} " +
                        if (settings.countdownSeconds > 0) "(inclui ${settings.countdownSeconds}s de estabilização)" else "(disparo imediato)",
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
                Text("CANCELAR SEQUÊNCIA", fontWeight = FontWeight.Bold)
            }
        } else {
            Button(
                onClick = onStartCapture,
                enabled = capabilities?.isRawSupported == true,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) {
                Text(
                    text = if (settings.frameCount == 1) {
                        "CAPTURAR FOTO RAW (1×)"
                    } else {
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
        // Portrait (ROTATION_0 / ROTATION_180): TextureView already rotates camera buffer by sensorOrientation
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
