package com.astrostacker

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.astrostacker.ui.screens.CaptureScreen
import com.astrostacker.ui.screens.ResultPreviewScreen
import com.astrostacker.ui.screens.SyncScreen
import com.astrostacker.ui.theme.AstroStackerTheme
import com.astrostacker.ui.viewmodel.AstroStackerViewModel
import com.astrostacker.ui.viewmodel.SecurityPrompt

class MainActivity : ComponentActivity() {

    private val viewModel: AstroStackerViewModel by viewModels()

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContent {
            val redNightVision by viewModel.redNightVision.collectAsState()
            val capabilities by viewModel.capabilities.collectAsState()
            val availableCameras by viewModel.availableCameras.collectAsState()
            val settings by viewModel.settings.collectAsState()
            val intervalState by viewModel.intervalometerState.collectAsState()
            val calibrationState by viewModel.calibrationState.collectAsState()
            val pointing by viewModel.livePointing.collectAsState()
            val liveFeedback by viewModel.liveCameraFeedback.collectAsState()
            val sessions by viewModel.sessions.collectAsState()
            val incompleteSessions by viewModel.incompleteSessions.collectAsState()
            val selectedSessionId by viewModel.selectedSessionId.collectAsState()
            val isRestretching by viewModel.isRestretching.collectAsState()
            val isBatchUploading by viewModel.isBatchUploading.collectAsState()
            val syncConfig by viewModel.syncConfig.collectAsState()
            val connectionTest by viewModel.connectionTest.collectAsState()
            val cameraError by viewModel.cameraError.collectAsState()
            val securityPrompt by viewModel.securityPrompt.collectAsState()
            val pinnedFingerprint by viewModel.pinnedCertFingerprint.collectAsState()
            val httpAllowedForHost by viewModel.httpAllowedForHost.collectAsState()
            val adminAuthenticated by viewModel.adminAuthenticated.collectAsState()
            val hasSavedAdminPassword by viewModel.hasSavedAdminPassword.collectAsState()
            val isAuthenticating by viewModel.isAuthenticating.collectAsState()
            val authStatusMessage by viewModel.authStatusMessage.collectAsState()
            val autoSaveGallery by viewModel.autoSaveGallery.collectAsState()
            val ignoreStorageWarning by viewModel.ignoreStorageWarning.collectAsState()
            val matchingMasterDark by viewModel.matchingMasterDark.collectAsState()
            val darkLibrary by viewModel.darkLibrary.collectAsState()
            val matchingMasterFlat by viewModel.matchingMasterFlat.collectAsState()
            val flatLibrary by viewModel.flatLibrary.collectAsState()
            val diskEstimate by viewModel.diskSpaceEstimate.collectAsState()
            val storageBreakdown by viewModel.storageBreakdown.collectAsState()
            val skyGuidance by viewModel.skyGuidance.collectAsState()
            val mosaicPlan by viewModel.mosaicPlan.collectAsState()
            val compassCalibration by viewModel.compassCalibration.collectAsState()

            var selectedTab by remember { mutableIntStateOf(0) }
            val isCaptureBusy = intervalState.phase.isBusy || calibrationState.phase.isRunning

            // Dim screen brightness in Red Night Vision mode to preserve scotopic dark adaptation
            LaunchedEffect(redNightVision) {
                val lp = window.attributes
                lp.screenBrightness = if (redNightVision) 0.14f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = lp
            }

            val requiredPermissions = remember {
                buildList {
                    add(Manifest.permission.CAMERA)
                    add(Manifest.permission.ACCESS_FINE_LOCATION)
                    add(Manifest.permission.ACCESS_COARSE_LOCATION)
                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                        add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    }
                }.toTypedArray()
            }

            var hasCameraPermission by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                )
            }

            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { grants ->
                hasCameraPermission = grants[Manifest.permission.CAMERA] == true
                if (hasCameraPermission) {
                    viewModel.refreshCapabilities()
                    viewModel.startSensorsAndLocation()
                }
            }

            LaunchedEffect(Unit) {
                if (!hasCameraPermission) {
                    permissionLauncher.launch(requiredPermissions)
                } else {
                    viewModel.startSensorsAndLocation()
                }
            }

            AstroStackerTheme(redNightVision = redNightVision) {
                // Global TLS TOFU mismatch / explicit HTTP consent dialogs
                when (val prompt = securityPrompt) {
                    is SecurityPrompt.TofuMismatch -> {
                        AlertDialog(
                            onDismissRequest = viewModel::dismissSecurityPrompt,
                            title = { Text("Certificado TLS alterado!") },
                            text = {
                                Column {
                                    Text(
                                        "O servidor ${prompt.hostKey} apresentou um certificado diferente do salvo anteriormente (TOFU).",
                                        fontSize = 13.sp
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    Text("Esperado (SHA-256):", fontWeight = FontWeight.SemiBold, fontSize = 11.sp)
                                    Text(prompt.expectedSha256, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                                    Spacer(Modifier.height(6.dp))
                                    Text("Recebido (SHA-256):", fontWeight = FontWeight.SemiBold, fontSize = 11.sp)
                                    Text(prompt.actualSha256, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        "Só aceite se você sabe que o certificado do servidor foi regenerado.",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            },
                            confirmButton = {
                                TextButton(
                                    onClick = {
                                        viewModel.confirmTrustNewCertificate(prompt.hostKey, prompt.actualSha256)
                                    },
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                                ) {
                                    Text("Confiar no novo", fontWeight = FontWeight.Bold)
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = viewModel::dismissSecurityPrompt) {
                                    Text("Cancelar")
                                }
                            }
                        )
                    }

                    is SecurityPrompt.HttpConsent -> {
                        AlertDialog(
                            onDismissRequest = viewModel::dismissSecurityPrompt,
                            title = { Text("HTTPS indisponível neste servidor") },
                            text = {
                                Text(
                                    "A conexão segura HTTPS falhou para ${prompt.hostKey}.\n\n" +
                                        "Deseja conectar via HTTP sem criptografia (${prompt.httpUrl})? " +
                                        "Esta preferência será lembrada apenas para este servidor."
                                )
                            },
                            confirmButton = {
                                TextButton(
                                    onClick = { viewModel.confirmAllowHttpFallback(prompt.hostKey) }
                                ) {
                                    Text("Usar HTTP neste host", fontWeight = FontWeight.Bold)
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = viewModel::dismissSecurityPrompt) {
                                    Text("Cancelar")
                                }
                            }
                        )
                    }

                    is SecurityPrompt.AdminLogin -> {
                        var dlgPassword by remember(prompt.hostKey) { mutableStateOf("") }
                        var dlgShowPwd by remember(prompt.hostKey) { mutableStateOf(false) }
                        AlertDialog(
                            onDismissRequest = viewModel::dismissSecurityPrompt,
                            title = { Text("Senha do Observatório") },
                            text = {
                                Column {
                                    Text(
                                        text = "${prompt.message}\n\nInforme a senha de administrador de ${prompt.hostKey}:",
                                        fontSize = 13.sp
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    OutlinedTextField(
                                        value = dlgPassword,
                                        onValueChange = { dlgPassword = it },
                                        label = { Text("Senha de administrador") },
                                        singleLine = true,
                                        visualTransformation = if (dlgShowPwd) VisualTransformation.None else PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                        trailingIcon = {
                                            IconButton(onClick = { dlgShowPwd = !dlgShowPwd }) {
                                                Icon(
                                                    imageVector = if (dlgShowPwd) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                                    contentDescription = if (dlgShowPwd) "Ocultar senha" else "Mostrar senha"
                                                )
                                            }
                                        }
                                    )
                                    if (!authStatusMessage.isNullOrBlank() && !adminAuthenticated) {
                                        Spacer(Modifier.height(6.dp))
                                        Text(
                                            text = authStatusMessage!!,
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(
                                    enabled = !isAuthenticating && dlgPassword.isNotEmpty(),
                                    onClick = { viewModel.loginAdmin(dlgPassword) }
                                ) {
                                    Text(
                                        text = if (isAuthenticating) "Entrando..." else "Entrar e Continuar",
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = viewModel::dismissSecurityPrompt) {
                                    Text("Cancelar")
                                }
                            }
                        )
                    }

                    null -> Unit
                }

                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = {
                                Text(
                                    text = if (redNightVision) "AstroStacker • NIGHT" else "AstroStacker",
                                    fontWeight = FontWeight.Bold
                                )
                            },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                                titleContentColor = MaterialTheme.colorScheme.onSurface
                            ),
                            actions = {
                                IconButton(onClick = { viewModel.toggleRedNightVision() }) {
                                    Icon(
                                        imageVector = Icons.Default.Visibility,
                                        contentDescription = "Red Night Vision",
                                        tint = if (redNightVision) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                            }
                        )
                    },
                    bottomBar = {
                        NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                            // Block tab switching during CAPTURING / STACKING / COUNTDOWN so camera stays alive
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                enabled = !isCaptureBusy || selectedTab == 0,
                                onClick = { if (!isCaptureBusy) selectedTab = 0 },
                                icon = { Icon(Icons.Default.CameraAlt, contentDescription = "Captura") },
                                label = { Text("Captura") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 1,
                                enabled = !isCaptureBusy || selectedTab == 1,
                                onClick = { if (!isCaptureBusy) selectedTab = 1 },
                                icon = { Icon(Icons.Default.Image, contentDescription = "Preview") },
                                label = { Text("Preview") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 2,
                                enabled = !isCaptureBusy || selectedTab == 2,
                                onClick = { if (!isCaptureBusy) selectedTab = 2 },
                                icon = { Icon(Icons.Default.CloudUpload, contentDescription = "Sincronizar") },
                                label = { Text("Sincronizar") }
                            )
                        }
                    }
                ) { innerPadding ->
                    Box(modifier = Modifier.padding(innerPadding).fillMaxSize()) {
                        if (!hasCameraPermission && selectedTab == 0) {
                            Column(
                                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text("Permissão de Câmera e GPS necessária para astrofotografia RAW.")
                                Spacer(Modifier.height(12.dp))
                                Button(onClick = { permissionLauncher.launch(requiredPermissions) }) {
                                    Text("Conceder Permissões")
                                }
                            }
                        } else {
                            when (selectedTab) {
                                0 -> CaptureScreen(
                                    capabilities = capabilities,
                                    availableCameras = availableCameras,
                                    settings = settings,
                                    intervalState = intervalState,
                                    calibrationState = calibrationState,
                                    pointing = pointing,
                                    liveFeedback = liveFeedback,
                                    cameraError = cameraError,
                                    redNightVision = redNightVision,
                                    matchingMasterDark = matchingMasterDark,
                                    darkCount = darkLibrary.size,
                                    matchingMasterFlat = matchingMasterFlat,
                                    flatCount = flatLibrary.size,
                                    diskSpaceEstimate = diskEstimate,
                                    storageBreakdown = storageBreakdown,
                                    ignoreStorageWarning = ignoreStorageWarning,
                                    skyGuidance = skyGuidance,
                                    mosaicPlan = mosaicPlan,
                                    compassCalibration = compassCalibration,
                                    incompleteSessions = incompleteSessions,
                                    onSurfaceAvailable = viewModel::onSurfaceAvailable,
                                    onSurfaceDestroyed = viewModel::onSurfaceDestroyed,
                                    onExposureChange = viewModel::updateExposureSeconds,
                                    onToggleExtendedExposure = viewModel::toggleExtendedExposure,
                                    onIsoChange = viewModel::updateIso,
                                    onFocusChange = viewModel::updateFocusDistance,
                                    onInfinityFocus = viewModel::setInfinityFocus,
                                    onFrameCountChange = viewModel::updateFrameCount,
                                    onCountdownChange = viewModel::updateCountdownSeconds,
                                    onZoomChange = viewModel::updateFocusAssistZoom,
                                    onTogglePreviewAuto = viewModel::togglePreviewAutoExposure,
                                    onStretchModeChange = viewModel::updateStretchMode,
                                    onApplyPreset = viewModel::applyPreset,
                                    onStartCalibration = viewModel::startHardwareCalibration,
                                    onCancelCalibration = viewModel::cancelHardwareCalibration,
                                    onApplySavedCalibration = viewModel::applySavedCalibrationProfile,
                                    onStartCapture = {
                                        viewModel.startCaptureSequence {
                                            selectedTab = 1
                                        }
                                    },
                                    onStartDarkCapture = { viewModel.startDarkCaptureSequence(9) },
                                    onStartFlatCapture = { viewModel.startFlatCaptureSequence(15) },
                                    onDeleteMatchingFlat = {
                                        matchingMasterFlat?.let { viewModel.deleteMasterFlat(it.meta.key) }
                                    },
                                    onCancelCapture = viewModel::cancelCaptureSequence,
                                    onToggleGuidance = viewModel::toggleGuidedCapture,
                                    onRefreshCoverage = viewModel::refreshCoverageGrid,
                                    onStartMosaic = viewModel::startMosaicPlan,
                                    onStopMosaic = viewModel::stopMosaicPlan,
                                    onToggleMosaicAuto = viewModel::toggleMosaicAutoTrigger,
                                    onSkipMosaicTile = viewModel::skipCurrentMosaicTile,
                                    onDeleteIncomplete = viewModel::deleteIncompleteSession,
                                    onCleanSolvedSessions = viewModel::cleanSolvedLocalSessions,
                                    onSelectCamera = viewModel::selectCamera,
                                    onToggleIgnoreStorageWarning = viewModel::toggleIgnoreStorageWarning
                                )

                                1 -> ResultPreviewScreen(
                                    session = sessions.firstOrNull { it.captureId == selectedSessionId }
                                        ?: sessions.firstOrNull(),
                                    isRestretching = isRestretching,
                                    redNightVision = redNightVision,
                                    onRestretch = viewModel::restretchSession,
                                    onExportLocal = viewModel::exportSessionLocally,
                                    onSaveToGallery = viewModel::saveSessionToGallery,
                                    onUploadSession = { id -> viewModel.uploadSession(id) },
                                    onDeleteSession = viewModel::deleteSession
                                )

                                2 -> SyncScreen(
                                    syncConfig = syncConfig,
                                    connectionTest = connectionTest,
                                    sessions = sessions,
                                    isBatchUploading = isBatchUploading,
                                    pinnedFingerprint = pinnedFingerprint,
                                    httpAllowedForHost = httpAllowedForHost,
                                    adminAuthenticated = adminAuthenticated,
                                    hasSavedAdminPassword = hasSavedAdminPassword,
                                    isAuthenticating = isAuthenticating,
                                    authStatusMessage = authStatusMessage,
                                    autoSaveGallery = autoSaveGallery,
                                    compassCalibration = compassCalibration,
                                    onServerSaved = viewModel::updateSyncServer,
                                    onTestConnection = viewModel::testServerConnection,
                                    onLoginAdmin = viewModel::loginAdmin,
                                    onLogoutAdmin = viewModel::logoutAdmin,
                                    onToggleHttpAllowed = viewModel::setHttpAllowedForCurrentHost,
                                    onClearPinnedCert = viewModel::clearPinnedCertificateForCurrentHost,
                                    onToggleAutoSaveGallery = viewModel::toggleAutoSaveGallery,
                                    onResetCompassCalibration = viewModel::resetCompassCalibration,
                                    onUploadSession = { id -> viewModel.uploadSession(id) },
                                    onUploadAllPending = viewModel::uploadAllPendingSessions,
                                    onPollStatus = { localId, srvId ->
                                        viewModel.startPollingCaptureStatus(localId, srvId)
                                    },
                                    onExportSession = viewModel::exportSessionLocally,
                                    onSaveToGallery = viewModel::saveSessionToGallery,
                                    onDeleteSession = viewModel::deleteSession,
                                    onOpenPreview = { id ->
                                        viewModel.selectSession(id)
                                        selectedTab = 1
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.startSensorsAndLocation()
    }

    override fun onPause() {
        super.onPause()
        viewModel.stopSensors()
    }
}
