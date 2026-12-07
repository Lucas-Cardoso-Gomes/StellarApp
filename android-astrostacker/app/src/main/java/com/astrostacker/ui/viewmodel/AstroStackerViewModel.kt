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
import com.astrostacker.data.model.LiveCameraFeedback
import com.astrostacker.data.model.LivePointingState
import com.astrostacker.data.model.StretchMode
import com.astrostacker.data.model.SyncConfig
import com.astrostacker.data.model.SyncStatus
import com.astrostacker.nativebridge.NativeStackerBridge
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

enum class QuickCapturePreset(val label: String) {
    MOON("Lua"),
    URBAN_SKY("Céu Urbano"),
    MILKY_WAY("Via Láctea")
}

class AstroStackerViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences("astrostacker_prefs", Context.MODE_PRIVATE)
    private val capabilityChecker = CameraCapabilityChecker(application)
    private val cameraController = ManualCameraController(application)
    private val telemetryCollector = CelestialTelemetryCollector(application)
    private val intervalometer = IntervalometerEngine(application, cameraController, telemetryCollector)
    private val observatoryRepo = ObservatoryRepository()
    private val localExporter = LocalPackageExporter(application)
    private val json = Json { ignoreUnknownKeys = true }

    private val _availableCameras = MutableStateFlow<List<CameraCapabilitiesInfo>>(emptyList())
    val availableCameras: StateFlow<List<CameraCapabilitiesInfo>> = _availableCameras.asStateFlow()

    private val _capabilities = MutableStateFlow<CameraCapabilitiesInfo?>(null)
    val capabilities: StateFlow<CameraCapabilitiesInfo?> = _capabilities.asStateFlow()

    private val _settings = MutableStateFlow(CaptureSettings())
    val settings: StateFlow<CaptureSettings> = _settings.asStateFlow()

    private val _redNightVision = MutableStateFlow(false)
    val redNightVision: StateFlow<Boolean> = _redNightVision.asStateFlow()

    val intervalometerState: StateFlow<IntervalometerState> = intervalometer.state
    val livePointing: StateFlow<LivePointingState> = telemetryCollector.liveState
    val liveCameraFeedback: StateFlow<LiveCameraFeedback> = cameraController.liveFeedback

    private val _sessions = MutableStateFlow<List<CaptureSessionRecord>>(emptyList())
    val sessions: StateFlow<List<CaptureSessionRecord>> = _sessions.asStateFlow()

    private val _selectedSessionId = MutableStateFlow<String?>(null)
    val selectedSessionId: StateFlow<String?> = _selectedSessionId.asStateFlow()

    private val _isRestretching = MutableStateFlow(false)
    val isRestretching: StateFlow<Boolean> = _isRestretching.asStateFlow()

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
    private var initialSettingsCalibrated = false

    init {
        refreshCapabilities()
        loadExistingSessions()
    }

    fun refreshCapabilities() {
        val all = capabilityChecker.inspectAllBackRawCameras()
        _availableCameras.value = all
        val selected = _capabilities.value?.let { cur -> all.firstOrNull { it.cameraId == cur.cameraId } }
            ?: all.firstOrNull()
        _capabilities.value = selected
        if (selected != null && !initialSettingsCalibrated) {
            initialSettingsCalibrated = true
            clampSettingsForCamera(selected)
        }
    }

    fun selectCamera(cameraId: String) {
        val chosen = _availableCameras.value.firstOrNull { it.cameraId == cameraId } ?: return
        if (_capabilities.value?.cameraId == chosen.cameraId) return
        _capabilities.value = chosen
        clampSettingsForCamera(chosen)
        lastSurfaceTexture?.let { st ->
            viewModelScope.launch {
                try {
                    _cameraError.value = null
                    cameraController.openCamera(chosen, st, _settings.value)
                } catch (e: Exception) {
                    _cameraError.value = e.message ?: "Erro ao trocar câmera RAW"
                }
            }
        }
    }

    private fun clampSettingsForCamera(caps: CameraCapabilitiesInfo) {
        _settings.update { cur ->
            val maxExp = if (cur.allowExtendedExposure) maxOf(caps.maxExposureSeconds, 10f) else caps.maxExposureSeconds
            val safeIso = cur.iso.coerceIn(caps.isoRange.first, caps.maxAnalogIso.coerceAtLeast(caps.isoRange.first))
            val safeExp = cur.exposureSeconds.coerceIn(caps.minExposureSeconds, maxExp)
            cur.copy(iso = safeIso, exposureSeconds = safeExp)
        }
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
        val caps = _capabilities.value
        val minSec = caps?.minExposureSeconds ?: (1f / 2000f)
        val rawMax = caps?.maxExposureSeconds ?: 30f
        val maxSec = if (_settings.value.allowExtendedExposure) maxOf(rawMax, 10f) else rawMax
        updateSettings { it.copy(exposureSeconds = sec.coerceIn(minSec, maxSec)) }
    }

    fun toggleExtendedExposure() {
        val caps = _capabilities.value
        updateSettings { cur ->
            val next = !cur.allowExtendedExposure
            val minSec = caps?.minExposureSeconds ?: (1f / 2000f)
            val maxSec = if (next) maxOf(caps?.maxExposureSeconds ?: 10f, 10f) else (caps?.maxExposureSeconds ?: 30f)
            cur.copy(
                allowExtendedExposure = next,
                exposureSeconds = cur.exposureSeconds.coerceIn(minSec, maxSec)
            )
        }
    }

    fun updateIso(iso: Int) {
        val caps = _capabilities.value
        val clamped = if (caps != null) iso.coerceIn(caps.isoRange.first, caps.isoRange.last) else iso.coerceIn(50, 6400)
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
        updateSettings { it.copy(frameCount = frames.coerceIn(1, 200)) }
    }

    fun updateCountdownSeconds(sec: Int) {
        updateSettings { it.copy(countdownSeconds = sec.coerceIn(0, 15)) }
    }

    fun updateFocusAssistZoom(zoom: Float) {
        updateSettings { it.copy(focusAssistZoom = zoom.coerceIn(1f, 10f)) }
    }

    fun togglePreviewAutoExposure() {
        updateSettings { it.copy(previewAutoExposure = !it.previewAutoExposure) }
    }

    fun updateStretchMode(mode: StretchMode) {
        updateSettings { it.copy(stretchMode = mode) }
    }

    fun applyPreset(preset: QuickCapturePreset) {
        val caps = _capabilities.value
        val minExp = caps?.minExposureSeconds ?: (1f / 2000f)
        val rawMaxExp = caps?.maxExposureSeconds ?: 30f
        val maxExp = if (_settings.value.allowExtendedExposure) maxOf(rawMaxExp, 10f) else rawMaxExp
        val minIso = caps?.isoRange?.first ?: 50
        val maxIso = caps?.isoRange?.last ?: 6400
        val analogLimit = (caps?.maxAnalogIso ?: 1600).coerceIn(minIso, maxIso)

        updateSettings { cur ->
            when (preset) {
                QuickCapturePreset.MOON -> cur.copy(
                    exposureSeconds = (1f / 250f).coerceIn(minExp, maxExp),
                    iso = minIso.coerceAtLeast(100).coerceIn(minIso, analogLimit),
                    focusDistance = 0f,
                    frameCount = 10,
                    countdownSeconds = 3,
                    stretchMode = StretchMode.NATURAL
                )
                QuickCapturePreset.URBAN_SKY -> {
                    val exp = 2.0f.coerceIn(minExp, maxExp)
                    // If sensor shutter is capped short (e.g. 1/4s), compensate with more stacked frames
                    val frames = if (exp < 0.75f) {
                        (12.0f / exp).toInt().coerceIn(25, 80)
                    } else {
                        15
                    }
                    cur.copy(
                        exposureSeconds = exp,
                        iso = 400.coerceIn(minIso, analogLimit),
                        focusDistance = 0f,
                        frameCount = frames,
                        countdownSeconds = 3,
                        stretchMode = StretchMode.ASTRO_SOFT
                    )
                }
                QuickCapturePreset.MILKY_WAY -> {
                    val exp = 8.0f.coerceIn(minExp, maxExp)
                    val frames = if (exp < 1.0f) {
                        (25.0f / exp).toInt().coerceIn(40, 120)
                    } else {
                        20
                    }
                    cur.copy(
                        exposureSeconds = exp,
                        iso = 800.coerceIn(minIso, analogLimit),
                        focusDistance = 0f,
                        frameCount = frames,
                        countdownSeconds = 5,
                        stretchMode = StretchMode.ASTRO_DEEP
                    )
                }
            }
        }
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

    /**
     * Re-develops preview_stretched.jpg directly from the lossless 16-bit stacked_linear.tiff
     * using the selected StretchMode and updates the Gallery copy if published.
     */
    fun restretchSession(captureId: String, mode: StretchMode) {
        val session = _sessions.value.firstOrNull { it.captureId == captureId } ?: return
        if (_isRestretching.value) return

        viewModelScope.launch {
            _isRestretching.value = true
            try {
                val ok = withContext(Dispatchers.Default) {
                    NativeStackerBridge.nativeRestretchTiff(
                        inputTiffPath = session.tiffPath,
                        outputPreviewJpgPath = session.previewJpgPath,
                        stretchMode = mode.nativeCode
                    )
                }
                if (ok) {
                    val updated = session.copy(
                        stretchMode = mode,
                        previewVersion = System.currentTimeMillis(),
                        syncMessage = "Revelação atualizada: ${mode.label}"
                    )
                    val refreshedUri = if (session.galleryUri != null) {
                        localExporter.publishToGallery(updated, forceReplace = true).getOrNull()
                    } else {
                        null
                    }
                    updateSession(captureId) {
                        updated.copy(galleryUri = refreshedUri ?: it.galleryUri)
                    }
                }
            } finally {
                _isRestretching.value = false
            }
        }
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
                localExporter.deleteFromGallery(session)

                val sessionDir = File(session.sessionDirPath)
                if (sessionDir.exists()) {
                    sessionDir.deleteRecursively()
                }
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
                            skippedFrames = 0,
                            previewVersion = jpg.lastModified()
                        )
                        val galleryUri = if (localExporter.hasGalleryMarker(dir)) {
                            val tracked = localExporter.readTrackedGalleryUri(dir)
                            tracked?.takeIf { localExporter.isGalleryEntryPresent(it) }
                        } else {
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
