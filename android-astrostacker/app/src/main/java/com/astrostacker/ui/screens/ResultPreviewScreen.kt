package com.astrostacker.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
                text = "Nenhuma captura ainda.\nCapture uma sequência na aba Captura.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp
            )
        }
        return
    }

    var showDeleteConfirm by remember(session.captureId) { mutableStateOf(false) }
    var showTechDetails by remember(session.captureId) { mutableStateOf(false) }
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
                    "Esta captura (TIFF, preview e telemetria) e a cópia na galeria serão removidas permanentemente."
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
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Large clean image preview
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(340.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surface)
        ) {
            AsyncImage(
                model = imageRequest,
                contentDescription = "Stretched Astro Preview",
                contentScale = ContentScale.Fit,
                colorFilter = if (redNightVision) redColorFilter else null,
                modifier = Modifier.fillMaxSize()
            )
            IconButton(
                onClick = { showDeleteConfirm = true },
                enabled = !isUploading,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.background.copy(alpha = 0.72f))
                    .size(34.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = "Apagar foto",
                    tint = if (isUploading) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        // Quality warning only when present
        if (!session.qualityWarning.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.error.copy(alpha = 0.16f))
                    .padding(horizontal = 10.dp, vertical = 7.dp)
            ) {
                Text(
                    text = session.qualityWarning,
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 11.5.sp
                )
            }
        }

        // Compact Stretch Mode selector
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            StretchMode.entries.forEach { mode ->
                FilterChip(
                    selected = session.stretchMode == mode,
                    onClick = { onRestretch(session.captureId, mode) },
                    enabled = !isRestretching && !isUploading,
                    label = { Text(mode.label, fontSize = 11.sp, maxLines = 1) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
        if (isRestretching) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        // Primary Actions Row
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (session.galleryUri == null) {
                OutlinedButton(
                    onClick = { onSaveToGallery(session.captureId) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                ) {
                    Icon(Icons.Default.PhotoLibrary, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Galeria", fontSize = 12.sp)
                }
            } else {
                OutlinedButton(
                    onClick = { onExportLocal(session.captureId) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                ) {
                    Text("Documents", fontSize = 12.sp)
                }
            }
            Button(
                onClick = { onUploadSession(session.captureId) },
                enabled = !isUploading,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                modifier = Modifier
                    .weight(1.4f)
                    .height(42.dp)
            ) {
                val btnText = when (session.syncStatus) {
                    SyncStatus.UPLOADING -> "Enviando…"
                    SyncStatus.UPLOADED -> "Atualizar status"
                    SyncStatus.SOLVED -> "Resolvido ✓"
                    SyncStatus.QUEUED -> "Na fila"
                    SyncStatus.BLOCKED -> "Autenticar / Enviar"
                    else -> "Enviar Servidor"
                }
                Text(btnText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        // Clean Summary Card with collapsible Technical Telemetry
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val singleExpLabel = CameraStops.formatExposure(t.stackInfo.singleExposureSec.toFloat())
                val totalExpLabel = CameraStops.formatExposure(t.stackInfo.totalIntegrationSec.toFloat())
                val calTags = buildList {
                    if (t.stackInfo.darkSubtracted == true) add("Dark")
                    if (t.stackInfo.flatApplied == true) add("Flat")
                    if (session.galleryUri != null) add("Galeria")
                }.joinToString(" · ")

                Text(
                    text = String.format(
                        Locale.US,
                        "%d× %s (%s) • ISO %d",
                        t.stackInfo.frameCount,
                        singleExpLabel,
                        totalExpLabel,
                        t.stackInfo.iso
                    ) + if (calTags.isNotEmpty()) " • $calTags" else "",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp
                )

                val quickMetrics = buildList {
                    t.stackInfo.starCount?.let { add("$it estrelas") }
                    t.stackInfo.fwhmPx?.let { add(String.format(Locale.US, "FWHM %.1f px", it)) }
                    session.serverInfo?.qualityScore?.let { add(String.format(Locale.US, "Q %.0f", it)) }
                    session.serverInfo?.limitingMag?.let { add(String.format(Locale.US, "Vlim %.1f", it)) }
                }.joinToString(" • ")

                if (quickMetrics.isNotEmpty()) {
                    Text(
                        text = quickMetrics,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                session.syncMessage?.let {
                    Text(it, color = MaterialTheme.colorScheme.primary, fontSize = 11.5.sp)
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))

                // Collapsible Technical Details header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showTechDetails = !showTechDetails }
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Detalhes técnicos & Telemetria",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Icon(
                        imageVector = if (showTechDetails) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }

                if (showTechDetails) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("ID: ${t.captureId}", fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("UTC: ${t.timestampUtc}", fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            text = String.format(
                                Locale.US,
                                "Apontamento: Az %.2f° · Alt %.2f° · Roll %.2f°",
                                t.pointing.azimuthTrueDeg, t.pointing.altitudeDeg, t.pointing.rollDeg
                            ),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = String.format(
                                Locale.US,
                                "Óptica: %.2fmm (%.0fmm eq) f/%.1f · FOV %.1f°×%.1f°",
                                t.optics.focalLengthMm,
                                t.optics.focalLength35mmEquiv ?: 0.0,
                                t.optics.aperture,
                                t.optics.fovHorizontalDeg,
                                t.optics.fovVerticalDeg
                            ),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val gpsLine = if (t.location.gpsFix == false || (t.location.latitude == 0.0 && t.location.longitude == 0.0)) {
                            "GPS: Sem fix"
                        } else {
                            String.format(Locale.US, "GPS: %.5f, %.5f (%.0fm)", t.location.latitude, t.location.longitude, t.location.altitudeM)
                        }
                        Text(text = gpsLine, fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

                        session.serverInfo?.let { srv ->
                            if (srv.solvedRaDeg != null && srv.solvedDecDeg != null) {
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "WCS: RA %.3f° · Dec %+.3f° · RMS %.1f\" (%d estr.)",
                                        srv.solvedRaDeg, srv.solvedDecDeg,
                                        srv.rmsErrorArcsec ?: 0.0, srv.matchedStars ?: 0
                                    ),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.5.sp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }

                        if (session.galleryUri != null) {
                            Text(
                                text = "Galeria: Pictures/${LocalPackageExporter.GALLERY_ALBUM_NAME}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }

                        if (session.galleryUri == null) {
                            TextButton(
                                onClick = { onExportLocal(session.captureId) },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.height(28.dp)
                            ) {
                                Text("Exportar pacote completo para Documents", fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}
