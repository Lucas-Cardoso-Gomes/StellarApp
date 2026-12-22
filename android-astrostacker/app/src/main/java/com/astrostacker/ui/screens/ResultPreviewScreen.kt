package com.astrostacker.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.astrostacker.data.model.CameraStops
import com.astrostacker.data.model.CaptureSessionRecord
import com.astrostacker.data.model.StretchMode
import com.astrostacker.data.model.SyncStatus
import com.astrostacker.storage.LocalPackageExporter
import java.io.File
import java.util.Locale

@Composable
fun ResultPreviewScreen(
    session: CaptureSessionRecord?,
    isRestretching: Boolean,
    redNightVision: Boolean,
    onRestretch: (String, StretchMode) -> Unit,
    onExportLocal: (String) -> Unit,
    onSaveToGallery: (String) -> Unit,
    onUploadSession: (String) -> Unit,
    onDeleteSession: (String) -> Unit
) {
    if (session == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Nenhuma captura empilhada ainda.\nCapture uma sequência na aba Captura.",
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    var showDeleteConfirm by remember(session.captureId) { mutableStateOf(false) }
    val isUploading = session.syncStatus == SyncStatus.UPLOADING
    val context = LocalContext.current

    val redColorFilter = remember {
        ColorFilter.colorMatrix(
            ColorMatrix(
                floatArrayOf(
                    0.35f, 0.50f, 0.15f, 0f, 0f,
                    0f, 0f, 0f, 0f, 0f,
                    0f, 0f, 0f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Apagar foto?") },
            text = {
                Text(
                    "Esta captura empilhada (TIFF, preview e telemetria) e sua cópia na galeria do telefone serão removidas permanentemente."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        onDeleteSession(session.captureId)
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Apagar", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("Cancelar")
                }
            }
        )
    }

    val t = session.telemetry
    val imageRequest = remember(session.previewJpgPath, session.previewVersion) {
        val cacheKey = "${session.previewJpgPath}#${session.previewVersion}"
        ImageRequest.Builder(context)
            .data(File(session.previewJpgPath))
            .memoryCacheKey(cacheKey)
            .diskCacheKey(cacheKey)
            .crossfade(false)
            .build()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Preview RAW (${session.stretchMode.label})",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground
            )
            IconButton(
                onClick = { showDeleteConfirm = true },
                enabled = !isUploading
            ) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = "Apagar foto",
                    tint = if (isUploading) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                )
            }
        }

        // Pre-upload quality warning banner (clouds / defocus)
        if (!session.qualityWarning.isNullOrBlank()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.2f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = session.qualityWarning,
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        AsyncImage(
            model = imageRequest,
            contentDescription = "Stretched Astro Preview",
            contentScale = ContentScale.Fit,
            colorFilter = if (redNightVision) redColorFilter else null,
            modifier = Modifier
                .fillMaxWidth()
                .height(320.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surface)
        )

        // Interactive non-destructive re-stretch controls from 16-bit linear TIFF
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Revelação do TIFF 16-bit (sem perda):",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    StretchMode.entries.forEach { mode ->
                        FilterChip(
                            selected = session.stretchMode == mode,
                            onClick = { onRestretch(session.captureId, mode) },
                            enabled = !isRestretching && !isUploading,
                            label = { Text(mode.label, fontSize = 11.sp) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Text(
                    text = session.stretchMode.description,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (isRestretching) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Telemetria & Integração", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text("ID: ${t.captureId}", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                Text("UTC (meio-exp): ${t.timestampUtc}", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                Text(
                    text = String.format(
                        Locale.US,
                        "Apontamento: Az %.2f° | Alt %.2f° | Roll %.2f° (Pior Acc %d)",
                        t.pointing.azimuthTrueDeg, t.pointing.altitudeDeg, t.pointing.rollDeg,
                        t.pointing.sensorAccuracyWorst ?: t.pointing.sensorAccuracy
                    ),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "Óptica: f=%.2fmm (%.0fmm eq) f/%.1f | FOV %.1f°×%.1f°",
                        t.optics.focalLengthMm,
                        t.optics.focalLength35mmEquiv ?: 0.0,
                        t.optics.aperture,
                        t.optics.fovHorizontalDeg,
                        t.optics.fovVerticalDeg
                    ),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
                val singleExpLabel = CameraStops.formatExposure(t.stackInfo.singleExposureSec.toFloat())
                val totalExpLabel = CameraStops.formatExposure(t.stackInfo.totalIntegrationSec.toFloat())
                val skippedSuffix = if (session.skippedFrames > 0) " (${session.skippedFrames} descartados)" else ""
                val darkTag = if (t.stackInfo.darkSubtracted == true) " • Dark" else ""
                Text(
                    text = String.format(
                        Locale.US,
                        "Empilhamento: %d frames × %s = %s @ ISO %d (κ=%.1f)%s%s",
                        t.stackInfo.frameCount, singleExpLabel, totalExpLabel,
                        t.stackInfo.iso, t.stackInfo.sigmaKappa, skippedSuffix, darkTag
                    ),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
                if (t.stackInfo.starCount != null) {
                    val fwhmTxt = t.stackInfo.fwhmPx?.let { String.format(Locale.US, " • FWHM %.1f px", it) } ?: ""
                    Text(
                        text = "Qualidade local: ${t.stackInfo.starCount} estrelas$fwhmTxt",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    )
                }
                val gpsLine = if (t.location.gpsFix == false || (t.location.latitude == 0.0 && t.location.longitude == 0.0)) {
                    "GPS: Sem fix"
                } else {
                    val accSuffix = t.location.accuracyM?.let { String.format(Locale.US, " ±%.0fm", it) } ?: ""
                    String.format(
                        Locale.US,
                        "GPS: %.5f, %.5f (%.1fm)%s",
                        t.location.latitude, t.location.longitude, t.location.altitudeM, accSuffix
                    )
                }
                Text(text = gpsLine, fontFamily = FontFamily.Monospace, fontSize = 11.sp)

                // Server plate-solve & photometry metrics (Contract §3)
                session.serverInfo?.let { srv ->
                    Spacer(Modifier.height(4.dp))
                    Text("Resultado do Observatório:", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    if (srv.solvedRaDeg != null && srv.solvedDecDeg != null) {
                        Text(
                            text = String.format(
                                Locale.US,
                                "WCS: RA %.3f° | Dec %+.3f° | RMS %.1f\" (%d estrelas)",
                                srv.solvedRaDeg, srv.solvedDecDeg,
                                srv.rmsErrorArcsec ?: 0.0, srv.matchedStars ?: 0
                            ),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    val metricsLine = buildList {
                        srv.qualityScore?.let { add(String.format(Locale.US, "Q %.0f/100", it)) }
                        srv.limitingMag?.let { add(String.format(Locale.US, "Vlim %.1f", it)) }
                        srv.skyBrightnessMagArcsec2?.let { add(String.format(Locale.US, "Céu %.1f mag/\"²", it)) }
                        srv.fwhmArcsec?.let { add(String.format(Locale.US, "FWHM %.1f\"", it)) }
                        srv.elongation?.let { add(String.format(Locale.US, "Elong %.2f", it)) }
                        srv.detectedStars?.let { add("$it estr.") }
                    }.joinToString(" • ")
                    if (metricsLine.isNotEmpty()) {
                        Text(
                            text = metricsLine,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Text(
                    text = if (session.galleryUri != null) {
                        "Galeria: Exposta em Pictures/${LocalPackageExporter.GALLERY_ALBUM_NAME}"
                    } else {
                        "Galeria: Apenas no app (use o botão Galeria para exportar)"
                    },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = if (session.galleryUri != null) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                session.syncMessage?.let {
                    Text(it, color = MaterialTheme.colorScheme.primary, fontSize = 12.sp)
                }
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { onExportLocal(session.captureId) },
                modifier = Modifier.weight(1f)
            ) {
                Text("Documents", fontSize = 12.sp)
            }
            if (session.galleryUri == null) {
                OutlinedButton(
                    onClick = { onSaveToGallery(session.captureId) },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.PhotoLibrary,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("Galeria", fontSize = 12.sp)
                }
            }
            Button(
                onClick = { onUploadSession(session.captureId) },
                enabled = !isUploading,
                modifier = Modifier.weight(1f)
            ) {
                val btnText = when (session.syncStatus) {
                    SyncStatus.UPLOADING -> "Enviando..."
                    SyncStatus.UPLOADED -> "Ver status"
                    SyncStatus.SOLVED -> "Resolvido"
                    SyncStatus.QUEUED -> "Na fila"
                    else -> "Enviar Wi-Fi"
                }
                Text(btnText, fontSize = 12.sp)
            }
        }

        OutlinedButton(
            onClick = { showDeleteConfirm = true },
            enabled = !isUploading,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text("Apagar Foto", fontSize = 12.sp)
        }
    }
}
