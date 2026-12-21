package com.astrostacker.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.astrostacker.data.model.CameraStops
import com.astrostacker.data.model.CaptureSessionRecord
import com.astrostacker.data.model.ConnectionTestResult
import com.astrostacker.data.model.SyncConfig
import com.astrostacker.data.model.SyncStatus
import com.astrostacker.sensors.CompassCalibration
import java.io.File
import java.util.Locale

@Composable
fun SyncScreen(
    syncConfig: SyncConfig,
    connectionTest: ConnectionTestResult,
    sessions: List<CaptureSessionRecord>,
    isBatchUploading: Boolean,
    pinnedFingerprint: String?,
    httpAllowedForHost: Boolean,
    autoSaveGallery: Boolean,
    compassCalibration: CompassCalibration,
    onServerSaved: (host: String, port: Int) -> Unit,
    onTestConnection: () -> Unit,
    onToggleHttpAllowed: (Boolean) -> Unit,
    onClearPinnedCert: () -> Unit,
    onToggleAutoSaveGallery: (Boolean) -> Unit,
    onResetCompassCalibration: () -> Unit,
    onUploadSession: (String) -> Unit,
    onUploadAllPending: () -> Unit,
    onPollStatus: (localId: String, serverId: String) -> Unit,
    onExportSession: (String) -> Unit,
    onSaveToGallery: (String) -> Unit,
    onDeleteSession: (String) -> Unit,
    onOpenPreview: (String) -> Unit
) {
    var pendingDelete by remember { mutableStateOf<CaptureSessionRecord?>(null) }

    // Free-editing text states for host & port (port can be cleared and edited freely, validated on save)
    var hostInput by remember { mutableStateOf(syncConfig.serverHost) }
    var portInput by remember { mutableStateOf(syncConfig.serverPort.toString()) }
    var portError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(syncConfig.serverHost, syncConfig.serverPort) {
        if (hostInput != syncConfig.serverHost) hostInput = syncConfig.serverHost
        val parsed = portInput.toIntOrNull()
        if (parsed != syncConfig.serverPort && portError == null) {
            portInput = syncConfig.serverPort.toString()
        }
    }

    fun commitServerConfig(): Boolean {
        val port = portInput.trim().toIntOrNull()
        if (port == null || port !in 1..65535) {
            portError = "Porta inválida (1–65535)"
            return false
        }
        portError = null
        onServerSaved(hostInput.trim(), port)
        return true
    }

    val pendingCount = remember(sessions) {
        sessions.count {
            it.syncStatus == SyncStatus.LOCAL_ONLY ||
                it.syncStatus == SyncStatus.FAILED ||
                it.syncStatus == SyncStatus.QUEUED ||
                it.syncStatus == SyncStatus.BLOCKED
        }
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Apagar foto?") },
            text = {
                Text(
                    "Deseja apagar a captura ${target.captureId.take(8)}…?\n\n" +
                        "Os arquivos empilhados no app e a foto correspondente na galeria do telefone serão removidos."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val id = target.captureId
                        pendingDelete = null
                        onDeleteSession(id)
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Apagar", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text("Cancelar")
                }
            }
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "server_config") {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Observatório Local (Wi-Fi)", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = hostInput,
                            onValueChange = { hostInput = it },
                            label = { Text("IP/Host do Servidor") },
                            singleLine = true,
                            modifier = Modifier.weight(2f)
                        )
                        OutlinedTextField(
                            value = portInput,
                            onValueChange = { raw ->
                                // Allow clearing and typing digits freely
                                if (raw.length <= 5 && raw.all { it.isDigit() }) {
                                    portInput = raw
                                    portError = null
                                }
                            },
                            label = { Text("Porta") },
                            isError = portError != null,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                    }

                    portError?.let { err ->
                        Text(err, color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { commitServerConfig() },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Salvar")
                        }
                        Button(
                            onClick = {
                                if (commitServerConfig()) {
                                    onTestConnection()
                                }
                            },
                            enabled = !connectionTest.isTesting,
                            modifier = Modifier.weight(1.5f)
                        ) {
                            Text(if (connectionTest.isTesting) "Testando..." else "Testar Conexão")
                        }
                    }

                    if (connectionTest.message.isNotBlank()) {
                        val color = when (connectionTest.isReachable) {
                            true -> MaterialTheme.colorScheme.primary
                            false -> MaterialTheme.colorScheme.error
                            null -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Text(connectionTest.message, color = color, fontSize = 12.sp)
                    }

                    // TLS TOFU fingerprint & explicit HTTP consent toggle
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Permitir HTTP sem TLS neste servidor",
                                fontSize = 12.sp
                            )
                            Text(
                                text = if (pinnedFingerprint != null) {
                                    "Pin TOFU: ${pinnedFingerprint.take(23)}…"
                                } else {
                                    "TLS TOFU: será fixado na 1ª conexão HTTPS"
                                },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = httpAllowedForHost,
                            onCheckedChange = onToggleHttpAllowed
                        )
                    }

                    if (pinnedFingerprint != null) {
                        OutlinedButton(
                            onClick = onClearPinnedCert,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier.height(30.dp)
                        ) {
                            Text("Esquecer certificado TOFU", fontSize = 11.sp)
                        }
                    }

                    // Explicit Gallery auto-save toggle (off by default; never auto-published at startup)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Salvar novas fotos automaticamente na Galeria",
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = autoSaveGallery,
                            onCheckedChange = onToggleAutoSaveGallery
                        )
                    }

                    // Compass calibration status from server plate-solves
                    if (compassCalibration.sampleCount > 0) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "Calibração bússola (%d solves): ΔAz %+.1f° | ΔAlt %+.1f°",
                                    compassCalibration.sampleCount,
                                    compassCalibration.azOffsetDeg,
                                    compassCalibration.altOffsetDeg
                                ),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = onResetCompassCalibration) {
                                Text("Zerar", fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }

        item(key = "sessions_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Fotos Empilhadas (${sessions.size})",
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                if (pendingCount > 0) {
                    Button(
                        onClick = {
                            if (commitServerConfig()) {
                                onUploadAllPending()
                            }
                        },
                        enabled = !isBatchUploading,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.height(34.dp)
                    ) {
                        Text(
                            text = if (isBatchUploading) "Enviando lote..." else "Enviar pendentes ($pendingCount)",
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        items(sessions, key = { it.captureId }) { session ->
            val isUploading = session.syncStatus == SyncStatus.UPLOADING
            val context = LocalContext.current
            val thumbRequest = remember(session.previewJpgPath, session.previewVersion) {
                val key = "${session.previewJpgPath}#${session.previewVersion}"
                ImageRequest.Builder(context)
                    .data(File(session.previewJpgPath))
                    .memoryCacheKey(key)
                    .diskCacheKey(key)
                    .build()
            }
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AsyncImage(
                            model = thumbRequest,
                            contentDescription = "Miniatura da captura",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(56.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.background)
                                .clickable { onOpenPreview(session.captureId) }
                        )

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "${session.captureId.take(8)}… • ${session.telemetry.timestampUtc}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "%d frames • %s • ISO %d • Az %.1f° Alt %.1f°",
                                    session.telemetry.stackInfo.frameCount,
                                    CameraStops.formatExposure(session.telemetry.stackInfo.totalIntegrationSec.toFloat()),
                                    session.telemetry.stackInfo.iso,
                                    session.telemetry.pointing.azimuthTrueDeg,
                                    session.telemetry.pointing.altitudeDeg
                                ),
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            val galleryTag = if (session.galleryUri != null) " • Galeria" else ""
                            val darkTag = if (session.telemetry.stackInfo.darkSubtracted == true) " • Dark" else ""
                            val statusColor = when (session.syncStatus) {
                                SyncStatus.FAILED, SyncStatus.SOLVE_FAILED, SyncStatus.BLOCKED -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.primary
                            }
                            Text(
                                text = "Status: ${formatSyncStatus(session.syncStatus)}$galleryTag$darkTag" +
                                    (session.syncMessage?.let { " — $it" } ?: ""),
                                fontSize = 11.sp,
                                color = statusColor
                            )
                            session.qualityWarning?.let { warn ->
                                Text(text = warn, fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
                            }
                            session.serverInfo?.let { srv ->
                                val qualityLine = buildList {
                                    srv.qualityScore?.let { add(String.format(Locale.US, "Q %.0f", it)) }
                                    srv.limitingMag?.let { add(String.format(Locale.US, "Vlim %.1f", it)) }
                                    srv.skyBrightnessMagArcsec2?.let { add(String.format(Locale.US, "Céu %.1f", it)) }
                                    srv.fwhmArcsec?.let { add(String.format(Locale.US, "FWHM %.1f\"", it)) }
                                    srv.elongation?.let { add(String.format(Locale.US, "Elong %.2f", it)) }
                                    srv.detectedStars?.let { add("$it estr.") }
                                }.joinToString(" • ")
                                if (qualityLine.isNotEmpty()) {
                                    Text(
                                        text = qualityLine,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        IconButton(
                            onClick = { pendingDelete = session },
                            enabled = !isUploading
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = "Apagar foto",
                                tint = if (isUploading) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.error
                                }
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { onOpenPreview(session.captureId) }) {
                            Text("Ver", fontSize = 11.sp)
                        }
                        if (session.galleryUri == null) {
                            OutlinedButton(onClick = { onSaveToGallery(session.captureId) }) {
                                Text("Galeria", fontSize = 11.sp)
                            }
                        } else {
                            OutlinedButton(onClick = { onExportSession(session.captureId) }) {
                                Text("Documents", fontSize = 11.sp)
                            }
                        }
                        Button(
                            onClick = {
                                if (commitServerConfig()) {
                                    if (session.syncStatus == SyncStatus.UPLOADED) {
                                        onPollStatus(session.captureId, session.serverCaptureId ?: session.captureId)
                                    } else {
                                        onUploadSession(session.captureId)
                                    }
                                }
                            },
                            enabled = !isUploading,
                            modifier = Modifier.weight(1f)
                        ) {
                            val label = when (session.syncStatus) {
                                SyncStatus.UPLOADING -> "Enviando..."
                                SyncStatus.UPLOADED -> "Atualizar Status"
                                SyncStatus.SOLVED -> "Resolvido ✓"
                                SyncStatus.QUEUED -> "Tentar Agora"
                                SyncStatus.BLOCKED -> "Desbloquear"
                                else -> "Enviar Servidor"
                            }
                            Text(label, fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}

private fun formatSyncStatus(status: SyncStatus): String = when (status) {
    SyncStatus.LOCAL_ONLY -> "Local"
    SyncStatus.QUEUED -> "Na fila"
    SyncStatus.UPLOADING -> "Enviando"
    SyncStatus.UPLOADED -> "Enviado (resolvendo)"
    SyncStatus.SOLVED -> "Resolvido"
    SyncStatus.SOLVE_FAILED -> "Falha no solve"
    SyncStatus.FAILED -> "Falha no envio"
    SyncStatus.BLOCKED -> "Aguardando confirmação"
}
