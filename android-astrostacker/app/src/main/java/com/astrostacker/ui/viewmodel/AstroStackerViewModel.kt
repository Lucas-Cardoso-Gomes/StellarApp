package com.astrostacker.ui.viewmodel

import android.app.Application
import android.content.Context
import android.graphics.SurfaceTexture
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.astrostacker.camera.CameraCapabilityChecker
import com.astrostacker.camera.IntervalometerEngine
import com.astrostacker.camera.ManualCameraController
import com.astrostacker.data.model.AstroTelemetryPayload
import com.astrostacker.data.model.CameraCapabilitiesInfo
import com.astrostacker.data.model.CaptureSessionRecord
import com.astrostacker.data.model.CaptureSettings
import com.astrostacker.data.model.ConnectionTestResult
import com.astrostacker.data.model.IntervalometerState
import com.astrostacker.data.model.LivePointingState
import com.astrostacker.data.model.SyncConfig
import com.astrostacker.data.model.SyncStatus
import com.astrostacker.network.ObservatoryRepository
import com.astrostacker.sensors.CelestialTelemetryCollector
import com.astrostacker.storage.LocalPackageExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File

class AstroStackerViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences("astrostacker_prefs", Context.MODE_PRIVATE)
    private val capabilityChecker = CameraCapabilityChecker(application)
    private val cameraController = ManualCameraController(application)
    private val telemetryCollector = CelestialTelemetryCollector(application)
    private val intervalometer = IntervalometerEngine(application, cameraController, telemetryCollector)
    private val observatoryRepo = ObservatoryRepository()
    private val localExporter = LocalPackageExporter(application)
    private val json = Json { ignoreUnknownKeys = true }

    private val _capabilities = MutableStateFlow<CameraCapabilitiesInfo?>(null)
    val capabilities: StateFlow<CameraCapabilitiesInfo?> = _capabilities.asStateFlow()

    private val _settings = MutableStateFlow(CaptureSettings())
    val settings: StateFlow<CaptureSettings> = _settings.asStateFlow()

    private val _redNightVision = MutableStateFlow(false)
    val redNightVision: StateFlow<Boolean> = _redNightVision.asStateFlow()

    val intervalometerState: StateFlow<IntervalometerState> = intervalometer.state
    val livePointing: StateFlow<LivePointingState> = telemetryCollector.liveState

    private val _sessions = MutableStateFlow<List<CaptureSessionRecord>>(emptyList())
    val sessions: StateFlow<List<CaptureSessionRecord>> = _sessions.asStateFlow()

    private val _selectedSessionId = MutableStateFlow<String?>(null)
    val selectedSessionId: StateFlow<String?> = _selectedSessionId.asStateFlow()

    private val _syncConfig = MutableStateFlow(
        SyncConfig(
            serverHost = prefs.getString("server_host", "192.168.1.100") ?: "192.168.1.100",
            serverPort = prefs.getInt("server_port", 5000)
        )
    )
    val syncConfig: StateFlow<SyncConfig> = _syncConfig.asStateFlow()

    private val _connectionTest = MutableStateFlow(ConnectionTestResult())
    val connectionTest: StateFlow<ConnectionTestResult> = _connectionTest.asStateFlow()

    private val _cameraError = MutableStateFlow<String?>(null)
    val cameraError: StateFlow<String?> = _cameraError.asStateFlow()

    private var activeSessionJob: Job? = null
    private var lastSurfaceTexture: SurfaceTexture? = null

    init {
        refreshCapabilities()
        loadExistingSessions()
    }

    fun refreshCapabilities() {
        _capabilities.value = capabilityChecker.inspectBackRawCamera()
    }

    fun startSensorsAndLocation() {
        telemetryCollector.startSensors()
        viewModelScope.launch {
            telemetryCollector.refreshLocation()
        }
    }

    fun stopSensors() {
        telemetryCollector.stopSensors()
    }

    fun onSurfaceAvailable(surfaceTexture: SurfaceTexture) {
        lastSurfaceTexture = surfaceTexture
        val caps = _capabilities.value ?: capabilityChecker.inspectBackRawCamera().also {
            _capabilities.value = it
        } ?: return

        viewModelScope.launch {
            try {
                _cameraError.value = null
                cameraController.openCamera(caps, surfaceTexture, _settings.value)
            } catch (e: Exception) {
                _cameraError.value = e.message ?: "Erro ao abrir câmera RAW"
            }
        }
    }

    fun onSurfaceDestroyed() {
        lastSurfaceTexture = null
        cameraController.close()
    }

    fun toggleRedNightVision() {
        _redNightVision.update { !it }
    }

    fun updateExposureSeconds(sec: Float) {
        updateSettings { it.copy(exposureSeconds = sec.coerceIn(1f, 30f)) }
    }

    fun updateIso(iso: Int) {
        val caps = _capabilities.value
        val clamped = if (caps != null) iso.coerceIn(caps.isoRange.first, caps.isoRange.last) else iso.coerceIn(100, 6400)
        updateSettings { it.copy(iso = clamped) }
    }

    fun updateFocusDistance(focusDist: Float) {
        val maxDist = _capabilities.value?.minFocusDistance ?: 10f
        updateSettings { it.copy(focusDistance = focusDist.coerceIn(0f, maxDist)) }
    }

    fun setInfinityFocus() {
        updateFocusDistance(0.0f)
    }

    fun updateFrameCount(frames: Int) {
        updateSettings { it.copy(frameCount = frames.coerceIn(5, 100)) }
    }

    fun updateFocusAssistZoom(zoom: Float) {
        updateSettings { it.copy(focusAssistZoom = zoom.coerceIn(1f, 10f)) }
    }

    private fun updateSettings(transform: (CaptureSettings) -> CaptureSettings) {
        _settings.update(transform)
        cameraController.updatePreview(_settings.value)
    }

    fun startCaptureSequence(onCompleted: (CaptureSessionRecord) -> Unit = {}) {
        val caps = _capabilities.value ?: return
        if (!caps.isRawSupported) {
            _cameraError.value = "Este dispositivo não suporta captura RAW_SENSOR."
            return
        }
        if (activeSessionJob?.isActive == true) return

        activeSessionJob = viewModelScope.launch {
            try {
                val rawRecord = intervalometer.runSession(caps, _settings.value)
                // Automatically publish the stacked astro photo to the phone's Gallery (Pictures/AstroStacker)
                val galleryRes = localExporter.publishToGallery(rawRecord)
                val record = galleryRes.fold(
                    onSuccess = { uri ->
                        rawRecord.copy(
                            galleryUri = uri,
                            syncMessage = "Salvo na galeria (Pictures/${LocalPackageExporter.GALLERY_ALBUM_NAME})"
                        )
                    },
                    onFailure = { rawRecord }
                )
                _sessions.update { listOf(record) + it }
                _selectedSessionId.value = record.captureId
                // Re-open or refresh live preview after sequence
                lastSurfaceTexture?.let { cameraController.updatePreview(_settings.value) }
                onCompleted(record)
            } catch (_: Exception) {
                lastSurfaceTexture?.let { cameraController.updatePreview(_settings.value) }
            }
        }
    }

    fun cancelCaptureSequence() {
        activeSessionJob?.cancel()
        activeSessionJob = null
    }

    fun selectSession(captureId: String) {
        _selectedSessionId.value = captureId
    }

    fun updateSyncServer(host: String, portText: String) {
        val port = portText.toIntOrNull()?.coerceIn(1, 65535) ?: _syncConfig.value.serverPort
        val updated = SyncConfig(serverHost = host, serverPort = port)
        _syncConfig.value = updated
        prefs.edit()
            .putString("server_host", updated.serverHost)
            .putInt("server_port", updated.serverPort)
            .apply()
    }

    fun testServerConnection() {
        val cfg = _syncConfig.value
        viewModelScope.launch {
            _connectionTest.value = ConnectionTestResult(isTesting = true, message = "Testando ${cfg.baseUrl}...")
            val res = observatoryRepo.testConnection(cfg)
            _connectionTest.value = res.fold(
                onSuccess = {
                    ConnectionTestResult(isTesting = false, isReachable = true, message = "Conectado ao Observatório")
                },
                onFailure = { err ->
                    ConnectionTestResult(
                        isTesting = false,
                        isReachable = false,
                        message = err.message ?: "Sem resposta do servidor"
                    )
                }
            )
        }
    }

    fun uploadSession(captureId: String) {
        val session = _sessions.value.firstOrNull { it.captureId == captureId } ?: return
        val cfg = _syncConfig.value

        updateSession(captureId) { it.copy(syncStatus = SyncStatus.UPLOADING, syncMessage = "Enviando pacote RAW/TIFF...") }
        viewModelScope.launch {
            val result = observatoryRepo.uploadSession(cfg, session)
            result.fold(
                onSuccess = {
                    updateSession(captureId) {
                        it.copy(syncStatus = SyncStatus.UPLOADED, syncMessage = "Enviado para processamento WCS")
                    }
                },
                onFailure = { err ->
                    updateSession(captureId) {
                        it.copy(syncStatus = SyncStatus.FAILED, syncMessage = err.message ?: "Erro no envio")
                    }
                }
            )
        }
    }

    fun exportSessionLocally(captureId: String) {
        val session = _sessions.value.firstOrNull { it.captureId == captureId } ?: return
        viewModelScope.launch {
            val res = localExporter.exportToDocuments(session)
            res.fold(
                onSuccess = { path ->
                    updateSession(captureId) {
                        it.copy(exportedDocumentsPath = path, syncMessage = "Salvo em $path")
                    }
                },
                onFailure = { err ->
                    updateSession(captureId) {
                        it.copy(syncMessage = "Erro ao exportar: ${err.message}")
                    }
                }
            )
        }
    }

    fun saveSessionToGallery(captureId: String) {
        val session = _sessions.value.firstOrNull { it.captureId == captureId } ?: return
        viewModelScope.launch {
            val res = localExporter.publishToGallery(session)
            res.fold(
                onSuccess = { uri ->
                    updateSession(captureId) {
                        it.copy(
                            galleryUri = uri,
                            syncMessage = "Disponível na galeria (Pictures/${LocalPackageExporter.GALLERY_ALBUM_NAME})"
                        )
                    }
                },
                onFailure = { err ->
                    updateSession(captureId) {
                        it.copy(syncMessage = "Erro ao salvar na galeria: ${err.message}")
                    }
                }
            )
        }
    }

    fun deleteSession(captureId: String) {
        val session = _sessions.value.firstOrNull { it.captureId == captureId } ?: return
        if (session.syncStatus == SyncStatus.UPLOADING) return

        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                // Remove copy exposed in phone Gallery (Pictures/AstroStacker)
                localExporter.deleteFromGallery(session)

                // Delete local stacked package folder (TIFF, preview JPG, telemetry JSON)
                val sessionDir = File(session.sessionDirPath)
                if (sessionDir.exists()) {
                    sessionDir.deleteRecursively()
                }
                // Ensure individual files are gone even if paths were customized
                listOf(session.tiffPath, session.previewJpgPath, session.telemetryJsonPath).forEach { p ->
                    runCatching { File(p).takeIf { it.exists() }?.delete() }
                }
            }

            val remaining = _sessions.value.filterNot { it.captureId == captureId }
            _sessions.value = remaining
            if (_selectedSessionId.value == captureId) {
                _selectedSessionId.value = remaining.firstOrNull()?.captureId
            }
        }
    }

    private fun updateSession(captureId: String, transform: (CaptureSessionRecord) -> CaptureSessionRecord) {
        _sessions.update { list ->
            list.map { if (it.captureId == captureId) transform(it) else it }
        }
    }

    private fun loadExistingSessions() {
        viewModelScope.launch(Dispatchers.IO) {
            val root = File(getApplication<Application>().filesDir, "sessions")
            if (!root.exists()) return@launch
            val loaded = root.listFiles()
                ?.filter { it.isDirectory }
                ?.sortedByDescending { it.lastModified() }
                ?.mapNotNull { dir ->
                    val tiff = File(dir, "stacked_linear.tiff")
                    val jpg = File(dir, "preview_stretched.jpg")
                    val telFile = File(dir, "telemetry.json")
                    if (!tiff.exists() || !jpg.exists() || !telFile.exists()) return@mapNotNull null
                    runCatching {
                        val tel = json.decodeFromString<AstroTelemetryPayload>(telFile.readText())
                        val baseRecord = CaptureSessionRecord(
                            captureId = tel.captureId,
                            sessionDirPath = dir.absolutePath,
                            tiffPath = tiff.absolutePath,
                            previewJpgPath = jpg.absolutePath,
                            telemetryJsonPath = telFile.absolutePath,
                            telemetry = tel,
                            alignedFrames = tel.stackInfo.frameCount,
                            skippedFrames = 0
                        )
                        val galleryUri = if (localExporter.hasGalleryMarker(dir)) {
                            val tracked = localExporter.readTrackedGalleryUri(dir)
                            tracked?.takeIf { localExporter.isGalleryEntryPresent(it) }
                        } else {
                            // Auto-expose previously captured sessions to the phone's Gallery once
                            localExporter.publishToGallery(baseRecord).getOrNull()
                        }
                        baseRecord.copy(galleryUri = galleryUri)
                    }.getOrNull()
                } ?: emptyList()

            _sessions.value = loaded
            if (_selectedSessionId.value == null) {
                _selectedSessionId.value = loaded.firstOrNull()?.captureId
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        stopSensors()
        cameraController.close()
    }
}
