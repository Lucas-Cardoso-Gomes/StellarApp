package com.astrostacker.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import com.astrostacker.data.model.ConnectionTestResult
import com.astrostacker.data.model.SyncConfig
import com.astrostacker.data.model.SyncStatus
import java.io.File
import java.util.Locale

@Composable
fun SyncScreen(
    syncConfig: SyncConfig,
    connectionTest: ConnectionTestResult,
    sessions: List<CaptureSessionRecord>,
    onServerChanged: (host: String, port: String) -> Unit,
    onTestConnection: () -> Unit,
    onUploadSession: (String) -> Unit,
    onExportSession: (String) -> Unit,
    onSaveToGallery: (String) -> Unit,
    onDeleteSession: (String) -> Unit,
    onOpenPreview: (String) -> Unit
) {
    var pendingDelete by remember { mutableStateOf<CaptureSessionRecord?>(null) }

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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Observatório Local (Wi-Fi)", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = syncConfig.serverHost,
                        onValueChange = { onServerChanged(it, syncConfig.serverPort.toString()) },
                        label = { Text("IP do Servidor (IPv4/IPv6)") },
                        singleLine = true,
                        modifier = Modifier.weight(2f)
                    )
                    OutlinedTextField(
                        value = syncConfig.serverPort.toString(),
                        onValueChange = { onServerChanged(syncConfig.serverHost, it) },
                        label = { Text("Porta") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                Button(
                    onClick = onTestConnection,
                    enabled = !connectionTest.isTesting,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (connectionTest.isTesting) "Testando..." else "Testar Conexão")
                }

                if (connectionTest.message.isNotBlank()) {
                    val color = when (connectionTest.isReachable) {
                        true -> MaterialTheme.colorScheme.primary
                        false -> MaterialTheme.colorScheme.error
                        null -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Text(connectionTest.message, color = color, fontSize = 12.sp)
                }
            }
        }

        Text(
            text = "Fotos Empilhadas (${sessions.size})",
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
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
                                val galleryTag = if (session.galleryUri != null) " • Na Galeria" else ""
                                Text(
                                    text = "Status: ${session.syncStatus.name}$galleryTag" +
                                        (session.syncMessage?.let { " — $it" } ?: ""),
                                    fontSize = 11.sp,
                                    color = if (session.syncStatus == SyncStatus.FAILED) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    }
                                )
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
                                onClick = { onUploadSession(session.captureId) },
                                enabled = !isUploading,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    if (isUploading) "Enviando..." else "Enviar Servidor",
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
