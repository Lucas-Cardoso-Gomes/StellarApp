package com.astrostacker.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.astrostacker.data.model.CaptureSessionRecord
import com.astrostacker.data.model.ConnectionTestResult
import com.astrostacker.data.model.SyncConfig
import com.astrostacker.data.model.SyncStatus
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
    onOpenPreview: (String) -> Unit
) {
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
                        label = { Text("IP do Servidor") },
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
            text = "Pacotes Empilhados (${sessions.size})",
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(sessions, key = { it.captureId }) { session ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "${session.captureId.take(8)}… • ${session.telemetry.timestampUtc}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = String.format(
                                Locale.US,
                                "%d frames • %.0fs integração • Az %.1f° Alt %.1f°",
                                session.telemetry.stackInfo.frameCount,
                                session.telemetry.stackInfo.totalIntegrationSec,
                                session.telemetry.pointing.azimuthTrueDeg,
                                session.telemetry.pointing.altitudeDeg
                            ),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "Status: ${session.syncStatus.name}" +
                                (session.syncMessage?.let { " — $it" } ?: ""),
                            fontSize = 11.sp,
                            color = if (session.syncStatus == SyncStatus.FAILED) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            }
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { onOpenPreview(session.captureId) }) {
                                Text("Ver", fontSize = 11.sp)
                            }
                            OutlinedButton(onClick = { onExportSession(session.captureId) }) {
                                Text("Documents", fontSize = 11.sp)
                            }
                            Button(
                                onClick = { onUploadSession(session.captureId) },
                                enabled = session.syncStatus != SyncStatus.UPLOADING,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    if (session.syncStatus == SyncStatus.UPLOADING) "Enviando..." else "Enviar Servidor",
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
