package com.astrostacker.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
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
    adminAuthenticated: Boolean,
    hasSavedAdminPassword: Boolean,
    isAuthenticating: Boolean,
    authStatusMessage: String?,
    autoSaveGallery: Boolean,
    compassCalibration: CompassCalibration,
    onServerSaved: (host: String, port: Int) -> Unit,
    onTestConnection: (pendingPassword: String?) -> Unit,
    onLoginAdmin: (password: String) -> Unit,
    onLogoutAdmin: () -> Unit,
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

    var hostInput by remember { mutableStateOf(syncConfig.serverHost) }
    var portInput by remember { mutableStateOf(syncConfig.serverPort.toString()) }
    var portError by remember { mutableStateOf<String?>(null) }
    var passwordInput by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }

    // Expand server settings automatically if not yet authenticated; collapsible once ready
    var serverExpanded by remember { mutableStateOf(!adminAuthenticated && !hasSavedAdminPassword) }
    var showAdvanced by remember { mutableStateOf(false) }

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
                    "Deseja apagar a captura ${target.captureId.take(8)}… e sua cópia na galeria?"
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
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Collapsible Observatory Server & Auth Card
        item(key = "server_config") {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Compact clickable summary header
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { serverExpanded = !serverExpanded },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (adminAuthenticated || hasSavedAdminPassword) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.error
                                            }
                                        )
                                )
                                Text(
                                    text = "Observatório (${syncConfig.serverHost}:${syncConfig.serverPort})",
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                text = when {
                                    adminAuthenticated -> "Admin conectado ✓"
                                    hasSavedAdminPassword -> "Senha salva • login automático"
                                    else -> "Toque para informar a senha do servidor"
                                },
                                fontSize = 11.sp,
                                color = if (adminAuthenticated || hasSavedAdminPassword) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.error
                                }
                            )
                        }
                        Icon(
                            imageVector = if (serverExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = if (serverExpanded) "Recolher" else "Expandir",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (serverExpanded) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = hostInput,
                                onValueChange = { hostInput = it },
                                label = { Text("IP / Host") },
                                singleLine = true,
                                modifier = Modifier.weight(2f)
                            )
                            OutlinedTextField(
                                value = portInput,
                                onValueChange = { raw ->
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

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = passwordInput,
                                onValueChange = { passwordInput = it },
                                label = {
                                    Text(if (adminAuthenticated) "Trocar senha" else "Senha Admin")
                                },
                                singleLine = true,
                                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                trailingIcon = {
                                    IconButton(onClick = { showPassword = !showPassword }) {
                                        Icon(
                                            imageVector = if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                            contentDescription = if (showPassword) "Ocultar" else "Mostrar"
                                        )
                                    }
                                },
                                modifier = Modifier.weight(1.8f)
                            )
                            Button(
                                onClick = {
                                    if (commitServerConfig() && passwordInput.isNotEmpty()) {
                                        val pwd = passwordInput
                                        onLoginAdmin(pwd)
                                        passwordInput = ""
                                    }
                                },
                                enabled = !isAuthenticating && passwordInput.isNotEmpty(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                modifier = Modifier
                                    .weight(0.9f)
                                    .height(48.dp)
                            ) {
                                Text(if (isAuthenticating) "…" else "Entrar", fontSize = 12.sp)
                            }
                        }

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    if (commitServerConfig()) {
                                        val pendingPwd = passwordInput.takeIf { it.isNotEmpty() }
                                        onTestConnection(pendingPwd)
                                        if (pendingPwd != null) passwordInput = ""
                                    }
                                },
                                enabled = !connectionTest.isTesting,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(36.dp)
                            ) {
                                Text(if (connectionTest.isTesting) "Testando…" else "Testar Conexão", fontSize = 11.5.sp)
                            }
                            if (adminAuthenticated || hasSavedAdminPassword) {
                                OutlinedButton(
                                    onClick = {
                                        passwordInput = ""
                                        onLogoutAdmin()
                                    },
                                    enabled = !isAuthenticating,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                    modifier = Modifier.height(36.dp)
                                ) {
                                    Text("Sair", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }

                        if (connectionTest.message.isNotBlank()) {
                            val color = when (connectionTest.isReachable) {
                                true -> MaterialTheme.colorScheme.primary
                                false -> MaterialTheme.colorScheme.error
                                null -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                            Text(connectionTest.message, color = color, fontSize = 11.sp)
                        }

                        if (!authStatusMessage.isNullOrBlank()) {
                            Text(
                                text = authStatusMessage,
                                fontSize = 11.sp,
                                color = if (adminAuthenticated) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                        }

                        // Collapsible Advanced Settings (TLS TOFU, HTTP, Gallery Auto-Save, Compass)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showAdvanced = !showAdvanced }
                                .padding(top = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Opções avançadas (TLS, Galeria, Bússola)",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Icon(
                                imageVector = if (showAdvanced) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        }

                        if (showAdvanced) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Salvar novas fotos automaticamente na Galeria",
                                    fontSize = 11.5.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                Switch(
                                    checked = autoSaveGallery,
                                    onCheckedChange = onToggleAutoSaveGallery
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Permitir HTTP sem TLS", fontSize = 11.5.sp)
                                    Text(
                                        text = pinnedFingerprint?.let { "Pin TOFU: ${it.take(18)}…" } ?: "TLS TOFU automático",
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
                                TextButton(
                                    onClick = onClearPinnedCert,
                                    contentPadding = PaddingValues(0.dp),
                                    modifier = Modifier.height(26.dp)
                                ) {
                                    Text("Esquecer certificado TOFU", fontSize = 11.sp)
                                }
                            }

                            if (compassCalibration.sampleCount > 0) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = String.format(
                                            Locale.US,
                                            "Bússola (%d): ΔAz %+.1f° · ΔAlt %+.1f°",
                                            compassCalibration.sampleCount,
                                            compassCalibration.azOffsetDeg,
                                            compassCalibration.altOffsetDeg
                                        ),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(
                                        onClick = onResetCompassCalibration,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.height(26.dp)
                                    ) {
                                        Text("Zerar", fontSize = 11.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Sessions Header + Batch Upload button
        item(key = "sessions_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Capturas (${sessions.size})",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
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
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text(
                            text = if (isBatchUploading) "Enviando…" else "Enviar todas ($pendingCount)",
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        if (sessions.isEmpty()) {
            item(key = "empty_sessions") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Nenhuma foto empilhada ainda.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp
                    )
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
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                                .size(54.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.background)
                                .clickable { onOpenPreview(session.captureId) }
                        )

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            val tags = buildList {
                                if (session.telemetry.stackInfo.darkSubtracted == true) add("Dark")
                                if (session.telemetry.stackInfo.flatApplied == true) add("Flat")
                                if (session.galleryUri != null) add("Galeria")
                            }.joinToString(" · ")
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "%d× %s • ISO %d",
                                    session.telemetry.stackInfo.frameCount,
                                    CameraStops.formatExposure(session.telemetry.stackInfo.singleExposureSec.toFloat()),
                                    session.telemetry.stackInfo.iso
                                ) + if (tags.isNotEmpty()) " • $tags" else "",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val statusColor = when (session.syncStatus) {
                                SyncStatus.FAILED, SyncStatus.SOLVE_FAILED, SyncStatus.BLOCKED -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.primary
                            }
                            Text(
                                text = formatSyncStatus(session.syncStatus) +
                                    (session.syncMessage?.let { " — $it" } ?: ""),
                                fontSize = 11.sp,
                                color = statusColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            session.serverInfo?.let { srv ->
                                val qLine = buildList {
                                    srv.qualityScore?.let { add(String.format(Locale.US, "Q %.0f", it)) }
                                    srv.limitingMag?.let { add(String.format(Locale.US, "Vlim %.1f", it)) }
                                    srv.fwhmArcsec?.let { add(String.format(Locale.US, "FWHM %.1f\"", it)) }
                                }.joinToString(" · ")
                                if (qLine.isNotEmpty()) {
                                    Text(
                                        text = qLine,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        IconButton(
                            onClick = { pendingDelete = session },
                            enabled = !isUploading,
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = "Apagar foto",
                                tint = if (isUploading) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = { onOpenPreview(session.captureId) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier.height(32.dp)
                        ) {
                            Text("Ver", fontSize = 11.sp)
                        }
                        if (session.galleryUri == null) {
                            OutlinedButton(
                                onClick = { onSaveToGallery(session.captureId) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier.height(32.dp)
                            ) {
                                Text("Galeria", fontSize = 11.sp)
                            }
                        } else {
                            OutlinedButton(
                                onClick = { onExportSession(session.captureId) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier.height(32.dp)
                            ) {
                                Text("Exportar", fontSize = 11.sp)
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
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(32.dp)
                        ) {
                            val label = when (session.syncStatus) {
                                SyncStatus.UPLOADING -> "Enviando…"
                                SyncStatus.UPLOADED -> "Atualizar"
                                SyncStatus.SOLVED -> "Resolvido ✓"
                                SyncStatus.QUEUED -> "Tentar agora"
                                SyncStatus.BLOCKED -> "Autenticar"
                                else -> "Enviar"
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
    SyncStatus.UPLOADED -> "Enviado"
    SyncStatus.SOLVED -> "Resolvido"
    SyncStatus.SOLVE_FAILED -> "Falha no solve"
    SyncStatus.FAILED -> "Falha no envio"
    SyncStatus.BLOCKED -> "Aguardando login"
}
