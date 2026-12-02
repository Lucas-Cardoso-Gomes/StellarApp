package com.astrostacker.ui.screens

import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.astrostacker.data.model.CameraCapabilitiesInfo
import com.astrostacker.data.model.CaptureSettings
import com.astrostacker.data.model.IntervalometerPhase
import com.astrostacker.data.model.IntervalometerState
import com.astrostacker.data.model.LivePointingState
import com.astrostacker.sensors.CelestialTelemetryCollector
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun CaptureScreen(
    capabilities: CameraCapabilitiesInfo?,
    settings: CaptureSettings,
    intervalState: IntervalometerState,
    pointing: LivePointingState,
    cameraError: String?,
    onSurfaceAvailable: (SurfaceTexture) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onExposureChange: (Float) -> Unit,
    onIsoChange: (Int) -> Unit,
    onFocusChange: (Float) -> Unit,
    onInfinityFocus: () -> Unit,
    onFrameCountChange: (Int) -> Unit,
    onZoomChange: (Float) -> Unit,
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
                    text = "Compatibilidade: HW=${capabilities.hardwareLevelLabel}, RAW=${capabilities.isRawSupported}. " +
                        "Requer nível FULL/LEVEL_3 e RAW_SENSOR.",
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
                .height(270.dp)
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp))
                .background(Color.Black, RoundedCornerShape(10.dp))
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    TextureView(ctx).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                onSurfaceAvailable(st)
                            }
                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                onSurfaceDestroyed()
                                return true
                            }
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                }
            )

            // Focus reticle overlay
            val reticleColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = size.width / 2f
                val cy = size.height / 2f
                drawCircle(color = reticleColor, radius = 28f, center = Offset(cx, cy), style = androidx.compose.ui.graphics.drawscope.Stroke(2f))
                drawLine(reticleColor, Offset(cx - 42f, cy), Offset(cx - 14f, cy), strokeWidth = 2f)
                drawLine(reticleColor, Offset(cx + 14f, cy), Offset(cx + 42f, cy), strokeWidth = 2f)
                drawLine(reticleColor, Offset(cx, cy - 42f), Offset(cx, cy - 14f), strokeWidth = 2f)
                drawLine(reticleColor, Offset(cx, cy + 14f), Offset(cx, cy + 42f), strokeWidth = 2f)
            }

            // Telemetry HUD top-left
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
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
            }

            // Focus Assist Zoom pills bottom-right
            Row(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                listOf(1f, 2f, 5f, 10f).forEach { z ->
                    val selected = kotlin.math.abs(settings.focusAssistZoom - z) < 0.1f
                    FilledTonalButton(
                        onClick = { onZoomChange(z) },
                        enabled = !isBusy,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = if (selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.7f),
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

        // Manual Camera2 Controls
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // Exposure (1s - 30s)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Exposição", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text("${settings.exposureSeconds.roundToInt()} s", fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                }
                Slider(
                    value = settings.exposureSeconds,
                    onValueChange = { onExposureChange(it.roundToInt().toFloat()) },
                    valueRange = 1f..30f,
                    steps = 28,
                    enabled = !isBusy
                )

                // ISO (100 - 6400)
                val isoMin = (capabilities?.isoRange?.first ?: 100).toFloat()
                val isoMax = (capabilities?.isoRange?.last ?: 6400).toFloat().coerceAtLeast(isoMin + 100f)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("ISO", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text("ISO ${settings.iso}", fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                }
                Slider(
                    value = settings.iso.toFloat().coerceIn(isoMin, isoMax),
                    onValueChange = { onIsoChange((it / 100f).roundToInt() * 100) },
                    valueRange = isoMin..isoMax,
                    enabled = !isBusy
                )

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

                // Frame count (5 - 100)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Frames (Sigma Clipping κ=2.5)", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text("${settings.frameCount}×", fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                }
                Slider(
                    value = settings.frameCount.toFloat(),
                    onValueChange = { onFrameCountChange(it.roundToInt()) },
                    valueRange = 5f..100f,
                    enabled = !isBusy
                )

                Text(
                    text = "Integração total estimada: ${formatDuration(settings.totalEstimatedSeconds)} " +
                        "(inclui ${settings.countdownSeconds}s de estabilização)",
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
                Text("INICIAR CAPTURA RAW + EMPILHAMENTO", fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

private fun formatDuration(totalSec: Float): String {
    val s = totalSec.roundToInt().coerceAtLeast(0)
    val min = s / 60
    val rem = s % 60
    return if (min > 0) "${min}m ${rem}s" else "${rem}s"
}
