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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.astrostacker.ui.screens.CaptureScreen
import com.astrostacker.ui.screens.ResultPreviewScreen
import com.astrostacker.ui.screens.SyncScreen
import com.astrostacker.ui.theme.AstroStackerTheme
import com.astrostacker.ui.viewmodel.AstroStackerViewModel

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
            val pointing by viewModel.livePointing.collectAsState()
            val liveFeedback by viewModel.liveCameraFeedback.collectAsState()
            val sessions by viewModel.sessions.collectAsState()
            val selectedSessionId by viewModel.selectedSessionId.collectAsState()
            val isRestretching by viewModel.isRestretching.collectAsState()
            val syncConfig by viewModel.syncConfig.collectAsState()
            val connectionTest by viewModel.connectionTest.collectAsState()
            val cameraError by viewModel.cameraError.collectAsState()

            var selectedTab by remember { mutableIntStateOf(0) }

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
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                icon = { Icon(Icons.Default.CameraAlt, contentDescription = "Captura") },
                                label = { Text("Captura") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 1,
                                onClick = { selectedTab = 1 },
                                icon = { Icon(Icons.Default.Image, contentDescription = "Preview") },
                                label = { Text("Preview") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 2,
                                onClick = { selectedTab = 2 },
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
                                    pointing = pointing,
                                    liveFeedback = liveFeedback,
                                    cameraError = cameraError,
                                    onSelectCamera = viewModel::selectCamera,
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
                                    onStartCapture = {
                                        viewModel.startCaptureSequence {
                                            selectedTab = 1
                                        }
                                    },
                                    onCancelCapture = viewModel::cancelCaptureSequence
                                )

                                1 -> ResultPreviewScreen(
                                    session = sessions.firstOrNull { it.captureId == selectedSessionId }
                                        ?: sessions.firstOrNull(),
                                    isRestretching = isRestretching,
                                    onRestretch = viewModel::restretchSession,
                                    onExportLocal = viewModel::exportSessionLocally,
                                    onSaveToGallery = viewModel::saveSessionToGallery,
                                    onUploadSession = viewModel::uploadSession,
                                    onDeleteSession = viewModel::deleteSession
                                )

                                2 -> SyncScreen(
                                    syncConfig = syncConfig,
                                    connectionTest = connectionTest,
                                    sessions = sessions,
                                    onServerChanged = viewModel::updateSyncServer,
                                    onTestConnection = viewModel::testServerConnection,
                                    onUploadSession = viewModel::uploadSession,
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
