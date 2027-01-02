package com.astrostacker.ui.viewmodel

import android.app.Application
import android.content.Context
import android.graphics.SurfaceTexture
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.astrostacker.astro.MosaicPlanMode
import com.astrostacker.astro.MosaicPlanState
import com.astrostacker.astro.SkyCoverageGrid
import com.astrostacker.astro.SkyGuidanceEngine
import com.astrostacker.astro.SkyGuidanceState
import com.astrostacker.camera.CalibrationProfileStore
import com.astrostacker.camera.CameraCapabilityChecker
import com.astrostacker.camera.HardwareCalibrationEngine
import com.astrostacker.camera.IntervalometerEngine
import com.astrostacker.camera.ManualCameraController
import com.astrostacker.data.model.AstroTelemetryPayload
import com.astrostacker.data.model.CalibratedCameraProfile
import com.astrostacker.data.model.CalibrationUiState
import com.astrostacker.data.model.CameraCapabilitiesInfo
import com.astrostacker.data.model.CameraStops
import com.astrostacker.data.model.CaptureSessionRecord
import com.astrostacker.data.model.CaptureSettings
import com.astrostacker.data.model.ConnectionTestResult
import com.astrostacker.data.model.IncompleteSessionInfo
import com.astrostacker.data.model.IntervalometerState
import com.astrostacker.data.model.LiveCameraFeedback
import com.astrostacker.data.model.LivePointingState
import com.astrostacker.data.model.ServerCaptureInfo
import com.astrostacker.data.model.StretchMode
import com.astrostacker.data.model.SyncConfig
import com.astrostacker.data.model.SyncStatus
import com.astrostacker.data.model.TelemetryJson
import com.astrostacker.nativebridge.NativeStackerBridge
import com.astrostacker.network.AdminAuthRequiredException
import com.astrostacker.network.CaptureUploadWorker
import com.astrostacker.network.HttpConsentRequiredException
import com.astrostacker.network.ObservatoryRepository
import com.astrostacker.network.TofuCertificateMismatchException
import com.astrostacker.sensors.AstronomyMath
import com.astrostacker.sensors.CelestialTelemetryCollector
import com.astrostacker.sensors.CompassCalibration
import com.astrostacker.sensors.CompassCalibrationStore
import com.astrostacker.storage.DarkLibraryManager
import com.astrostacker.storage.DiskSpaceChecker
import com.astrostacker.storage.DiskSpaceEstimate
import com.astrostacker.storage.StorageUsageBreakdown
import com.astrostacker.storage.FlatLibraryManager
import com.astrostacker.storage.LocalPackageExporter
import com.astrostacker.storage.MasterDarkRecord
import com.astrostacker.storage.MasterFlatRecord
import com.astrostacker.storage.PersistedServerInfo
import com.astrostacker.storage.PersistedSyncState
import com.astrostacker.storage.SyncStateStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.roundToLong

enum class QuickCapturePreset(val label: String) {
    MOSAIC("Mosaico"),
    URBAN_SKY("Céu Urbano"),
    MILKY_WAY("Via Láctea")
}

sealed class SecurityPrompt {
    data class TofuMismatch(
        val hostKey: String,
        val expectedSha256: String,
        val actualSha256: String
    ) : SecurityPrompt()

    data class HttpConsent(
        val hostKey: String,
        val httpUrl: String
    ) : SecurityPrompt()

    data class AdminLogin(
        val hostKey: String,
        val message: String
    ) : SecurityPrompt()
}

class AstroStackerViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences("astrostacker_prefs", Context.MODE_PRIVATE)
    private val capabilityChecker = CameraCapabilityChecker(application)
    private val cameraController = ManualCameraController(application)
    private val compassCalibrationStore = CompassCalibrationStore(application)
    private val telemetryCollector = CelestialTelemetryCollector(application, compassCalibrationStore)
    private val darkLibraryManager = DarkLibraryManager(application)
    private val flatLibraryManager = FlatLibraryManager(application)
    private val calibrationProfileStore = CalibrationProfileStore(application)
    private val calibrationEngine = HardwareCalibrationEngine(
        application,
        cameraController,
        calibrationProfileStore
    )
    private val intervalometer = IntervalometerEngine(
        application,
        cameraController,
        telemetryCollector,
        darkLibraryManager,
        flatLibraryManager
    )
    private val observatoryRepo = ObservatoryRepository(application)
    private val localExporter = LocalPackageExporter(application)

    private val _capabilities = MutableStateFlow<CameraCapabilitiesInfo?>(null)
    val capabilities: StateFlow<CameraCapabilitiesInfo?> = _capabilities.asStateFlow()

    private val _availableCameras = MutableStateFlow<List<CameraCapabilitiesInfo>>(emptyList())
    val availableCameras: StateFlow<List<CameraCapabilitiesInfo>> = _availableCameras.asStateFlow()

    private val _settings = MutableStateFlow(CaptureSettings())
    val settings: StateFlow<CaptureSettings> = _settings.asStateFlow()

    private val _redNightVision = MutableStateFlow(false)
    val redNightVision: StateFlow<Boolean> = _redNightVision.asStateFlow()

    private val _autoSaveGallery = MutableStateFlow(prefs.getBoolean("auto_save_gallery", false))
    val autoSaveGallery: StateFlow<Boolean> = _autoSaveGallery.asStateFlow()

    private val _ignoreStorageWarning = MutableStateFlow(prefs.getBoolean("ignore_storage_warning", false))
    val ignoreStorageWarning: StateFlow<Boolean> = _ignoreStorageWarning.asStateFlow()

    val intervalometerState: StateFlow<IntervalometerState> = intervalometer.state
    val calibrationState: StateFlow<CalibrationUiState> = calibrationEngine.state
    val livePointing: StateFlow<LivePointingState> = telemetryCollector.liveState
    val liveCameraFeedback: StateFlow<LiveCameraFeedback> = cameraController.liveFeedback
    val compassCalibration: StateFlow<CompassCalibration> = compassCalibrationStore.calibration

    private val _sessions = MutableStateFlow<List<CaptureSessionRecord>>(emptyList())
    val sessions: StateFlow<List<CaptureSessionRecord>> = _sessions.asStateFlow()

    private val _incompleteSessions = MutableStateFlow<List<IncompleteSessionInfo>>(emptyList())
    val incompleteSessions: StateFlow<List<IncompleteSessionInfo>> = _incompleteSessions.asStateFlow()

    private val _selectedSessionId = MutableStateFlow<String?>(null)
    val selectedSessionId: StateFlow<String?> = _selectedSessionId.asStateFlow()

    private val _isRestretching = MutableStateFlow(false)
    val isRestretching: StateFlow<Boolean> = _isRestretching.asStateFlow()

    private val _isBatchUploading = MutableStateFlow(false)
    val isBatchUploading: StateFlow<Boolean> = _isBatchUploading.asStateFlow()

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

    private val _securityPrompt = MutableStateFlow<SecurityPrompt?>(null)
    val securityPrompt: StateFlow<SecurityPrompt?> = _securityPrompt.asStateFlow()

    private val _pinnedCertFingerprint = MutableStateFlow<String?>(null)
    val pinnedCertFingerprint: StateFlow<String?> = _pinnedCertFingerprint.asStateFlow()

    private val _httpAllowedForHost = MutableStateFlow(false)
    val httpAllowedForHost: StateFlow<Boolean> = _httpAllowedForHost.asStateFlow()

    private val _adminAuthenticated = MutableStateFlow(false)
    val adminAuthenticated: StateFlow<Boolean> = _adminAuthenticated.asStateFlow()

    private val _hasSavedAdminPassword = MutableStateFlow(false)
    val hasSavedAdminPassword: StateFlow<Boolean> = _hasSavedAdminPassword.asStateFlow()

    private val _isAuthenticating = MutableStateFlow(false)
    val isAuthenticating: StateFlow<Boolean> = _isAuthenticating.asStateFlow()

    private val _authStatusMessage = MutableStateFlow<String?>(null)
    val authStatusMessage: StateFlow<String?> = _authStatusMessage.asStateFlow()

    private val _darkLibrary = MutableStateFlow<List<MasterDarkRecord>>(emptyList())
    val darkLibrary: StateFlow<List<MasterDarkRecord>> = _darkLibrary.asStateFlow()

    private val _matchingMasterDark = MutableStateFlow<MasterDarkRecord?>(null)
    val matchingMasterDark: StateFlow<MasterDarkRecord?> = _matchingMasterDark.asStateFlow()

    private val _flatLibrary = MutableStateFlow<List<MasterFlatRecord>>(emptyList())
    val flatLibrary: StateFlow<List<MasterFlatRecord>> = _flatLibrary.asStateFlow()

    private val _matchingMasterFlat = MutableStateFlow<MasterFlatRecord?>(null)
    val matchingMasterFlat: StateFlow<MasterFlatRecord?> = _matchingMasterFlat.asStateFlow()

    private val _diskSpaceEstimate = MutableStateFlow<DiskSpaceEstimate?>(null)
    val diskSpaceEstimate: StateFlow<DiskSpaceEstimate?> = _diskSpaceEstimate.asStateFlow()

    private val _storageBreakdown = MutableStateFlow<StorageUsageBreakdown?>(null)
    val storageBreakdown: StateFlow<StorageUsageBreakdown?> = _storageBreakdown.asStateFlow()

    private val _skyGuidance = MutableStateFlow(SkyGuidanceState())
    val skyGuidance: StateFlow<SkyGuidanceState> = _skyGuidance.asStateFlow()

    private val _mosaicPlan = MutableStateFlow(MosaicPlanState())
    val mosaicPlan: StateFlow<MosaicPlanState> = _mosaicPlan.asStateFlow()

    private var cachedCoverageGrid: SkyCoverageGrid? = null
    private var activeSessionJob: Job? = null
    private var activeCalibrationJob: Job? = null
    private var lastSurfaceTexture: SurfaceTexture? = null
    private var initialSettingsCalibrated = false
    private var pendingSecurityRetry: (() -> Unit)? = null
    private val pollingJobs = mutableMapOf<String, Job>()

    init {
        refreshCapabilities()
        refreshSecurityStateForCurrentHost()
        refreshDarkLibrary()
        refreshFlatLibrary()
        loadExistingSessions()
        startGuidanceAndMosaicLoop()
    }

    fun refreshCapabilities() {
        val allBack = capabilityChecker.inspectAllBackRawCameras()
        _availableCameras.value = allBack
        val savedId = prefs.getString("selected_camera_id", null)
        val selected = allBack.firstOrNull { it.cameraId == savedId }
            ?: allBack.firstOrNull()
        _capabilities.value = selected
        calibrationEngine.refreshActiveProfile(selected?.cameraId)
        if (selected != null && !initialSettingsCalibrated) {
            initialSettingsCalibrated = true
            val savedCal = calibrationProfileStore.loadProfile(selected.cameraId)
            if (savedCal != null) {
                applyCalibrationProfileInternal(selected, savedCal, updateCameraPreview = false)
            } else {
                clampSettingsForCamera(selected)
            }
        }
        recomputeMatchingDarkAndDisk()
    }

    fun selectCamera(cameraId: String) {
        if (activeSessionJob?.isActive == true || activeCalibrationJob?.isActive == true) return
        val target = _availableCameras.value.firstOrNull { it.cameraId == cameraId } ?: return
        if (_capabilities.value?.cameraId == target.cameraId) return

        prefs.edit().putString("selected_camera_id", target.cameraId).apply()
        _capabilities.value = target
        calibrationEngine.refreshActiveProfile(target.cameraId)
        val savedCal = calibrationProfileStore.loadProfile(target.cameraId)
        if (savedCal != null) {
            applyCalibrationProfileInternal(target, savedCal, updateCameraPreview = false)
        } else {
            clampSettingsForCamera(target)
        }
        recomputeMatchingDarkAndDisk()

        val st = lastSurfaceTexture ?: return
        viewModelScope.launch {
            try {
                _cameraError.value = null
                cameraController.openCamera(
                    caps = target,
                    surfaceTexture = st,
                    initialSettings = _settings.value,
                    isStillValid = { lastSurfaceTexture === st && _capabilities.value?.cameraId == target.cameraId }
                )
            } catch (e: Exception) {
                _cameraError.value = e.message ?: "Erro ao trocar lente"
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
                cameraController.openCamera(
                    caps = caps,
                    surfaceTexture = surfaceTexture,
                    initialSettings = _settings.value,
                    isStillValid = { lastSurfaceTexture === surfaceTexture }
                )
            } catch (e: Exception) {
                _cameraError.value = e.message ?: "Erro ao abrir câmera RAW"
            }
        }
    }

    fun onSurfaceDestroyed() {
        lastSurfaceTexture = null
        // Completes any pending RAW frame await with CameraClosedException so capture aborts cleanly
        // and preserves already-captured RAW frames on disk.
        cameraController.close("Superfície do visor destruída")
    }

    fun toggleRedNightVision() {
        _redNightVision.update { !it }
    }

    fun toggleAutoSaveGallery(enabled: Boolean) {
        _autoSaveGallery.value = enabled
        prefs.edit().putBoolean("auto_save_gallery", enabled).apply()
    }

    fun toggleIgnoreStorageWarning(enabled: Boolean) {
        _ignoreStorageWarning.value = enabled
        prefs.edit().putBoolean("ignore_storage_warning", enabled).apply()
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
        val stops = CameraStops.buildExposureStops(
            caps?.effectiveExposureRangeNs ?: (500_000L..32_000_000_000L),
            allowExtended = _settings.value.allowExtendedExposure
        )

        updateSettings { cur ->
            when (preset) {
                QuickCapturePreset.MOSAIC -> {
                    // NPF rule at Dec=0° (fallback 500-rule), capped by camera max and snapped to stop
                    val npfRaw = if (caps != null) {
                        AstronomyMath.computeNpfExposureSec(
                            focalLengthMm = caps.focalLengthMm.toDouble(),
                            aperture = caps.aperture.toDouble(),
                            pixelPitchUm = caps.pixelPitchUm,
                            decDeg = 0.0,
                            focalLength35mmEquiv = caps.focalLength35mm()
                        ).toFloat()
                    } else {
                        6.0f
                    }
                    val clampedExp = npfRaw.coerceIn(minExp, maxExp)
                    val snappedExp = if (stops.isNotEmpty()) {
                        stops[CameraStops.nearestIndex(stops, clampedExp)]
                    } else {
                        clampedExp
                    }
                    val targetIso = 800.coerceIn(minIso, analogLimit)
                    val frames = if (snappedExp < 1.5f) {
                        (18.0f / snappedExp).toInt().coerceIn(15, 60)
                    } else {
                        12
                    }
                    cur.copy(
                        exposureSeconds = snappedExp,
                        iso = targetIso,
                        focusDistance = 0f,
                        frameCount = frames,
                        countdownSeconds = 3,
                        stretchMode = StretchMode.ASTRO_SOFT
                    )
                }

                QuickCapturePreset.URBAN_SKY -> {
                    val exp = 2.0f.coerceIn(minExp, maxExp)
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
        recomputeMatchingDarkAndDisk()
    }

    private fun recomputeMatchingDarkAndDisk() {
        val caps = _capabilities.value ?: return
        val s = _settings.value
        val expNs = (s.exposureSeconds.toDouble() * 1_000_000_000.0).roundToLong()
        _matchingMasterDark.value = darkLibraryManager.findMatchingMasterDark(
            cameraId = caps.cameraId,
            exposureNs = expNs,
            iso = s.iso,
            width = caps.rawSize.width,
            height = caps.rawSize.height
        )
        _matchingMasterFlat.value = flatLibraryManager.findMatchingMasterFlat(
            cameraId = caps.cameraId,
            width = caps.rawSize.width,
            height = caps.rawSize.height
        )
        _diskSpaceEstimate.value = DiskSpaceChecker.estimateForSession(
            context = getApplication(),
            frameCount = s.frameCount,
            width = caps.rawSize.width,
            height = caps.rawSize.height
        )
        refreshStorageBreakdown()
    }

    fun refreshStorageBreakdown() {
        viewModelScope.launch(Dispatchers.IO) {
            val solvedIds = _sessions.value
                .filter { it.syncStatus == SyncStatus.SOLVED }
                .map { it.captureId }
                .toSet()
            val incompleteIds = _incompleteSessions.value
                .map { it.captureId }
                .toSet()
            _storageBreakdown.value = DiskSpaceChecker.computeUsageBreakdown(
                context = getApplication(),
                solvedCaptureIds = solvedIds,
                incompleteCaptureIds = incompleteIds
            )
        }
    }

    fun cleanSolvedLocalSessions() {
        val solved = _sessions.value.filter { it.syncStatus == SyncStatus.SOLVED }
        if (solved.isEmpty()) return
        val solvedIds = solved.map { it.captureId }.toSet()
        solvedIds.forEach { pollingJobs.remove(it)?.cancel() }

        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                solved.forEach { s ->
                    val dir = File(s.sessionDirPath)
                    if (dir.exists()) dir.deleteRecursively()
                }
            }
            val remaining = _sessions.value.filterNot { it.captureId in solvedIds }
            _sessions.value = remaining
            if (_selectedSessionId.value in solvedIds) {
                _selectedSessionId.value = remaining.firstOrNull()?.captureId
            }
            recomputeMatchingDarkAndDisk()
        }
    }

    fun refreshDarkLibrary() {
        viewModelScope.launch(Dispatchers.IO) {
            _darkLibrary.value = darkLibraryManager.listMasterDarks()
            recomputeMatchingDarkAndDisk()
        }
    }

    fun deleteMasterDark(key: String) {
        viewModelScope.launch(Dispatchers.IO) {
            darkLibraryManager.deleteMasterDark(key)
            _darkLibrary.value = darkLibraryManager.listMasterDarks()
            recomputeMatchingDarkAndDisk()
        }
    }

    fun refreshFlatLibrary() {
        viewModelScope.launch(Dispatchers.IO) {
            _flatLibrary.value = flatLibraryManager.listMasterFlats()
            recomputeMatchingDarkAndDisk()
        }
    }

    fun deleteMasterFlat(key: String) {
        viewModelScope.launch(Dispatchers.IO) {
            flatLibraryManager.deleteMasterFlat(key)
            _flatLibrary.value = flatLibraryManager.listMasterFlats()
            recomputeMatchingDarkAndDisk()
        }
    }

    private fun applyCalibrationProfileInternal(
        caps: CameraCapabilitiesInfo,
        profile: CalibratedCameraProfile,
        updateCameraPreview: Boolean
    ) {
        val maxExp = if (profile.allowExtendedExposure) {
            maxOf(caps.maxExposureSeconds, profile.measuredHalMaxExposureSec, 10f)
        } else {
            caps.maxExposureSeconds
        }
        _settings.update { cur ->
            cur.copy(
                exposureSeconds = profile.exposureSeconds.coerceIn(caps.minExposureSeconds, maxExp),
                iso = profile.iso.coerceIn(caps.isoRange.first, caps.isoRange.last),
                focusDistance = profile.focusDistance.coerceIn(0f, caps.minFocusDistance.coerceAtLeast(0f)),
                frameCount = profile.recommendedFrameCount.coerceIn(1, 200),
                stretchMode = profile.recommendedStretchMode,
                allowExtendedExposure = profile.allowExtendedExposure
            )
        }
        if (updateCameraPreview) {
            cameraController.updatePreview(_settings.value)
        }
        recomputeMatchingDarkAndDisk()
    }

    fun applySavedCalibrationProfile() {
        if (intervalometerState.value.phase.isBusy || calibrationState.value.phase.isRunning) return
        val caps = _capabilities.value ?: return
        val profile = calibrationState.value.activeProfile
            ?: calibrationProfileStore.loadProfile(caps.cameraId)
            ?: return
        applyCalibrationProfileInternal(caps, profile, updateCameraPreview = true)
    }

    fun startHardwareCalibration() {
        val caps = _capabilities.value ?: return
        if (!caps.isRawSupported) {
            _cameraError.value = "Este dispositivo não suporta captura RAW_SENSOR."
            return
        }
        if (activeSessionJob?.isActive == true || activeCalibrationJob?.isActive == true) return

        activeCalibrationJob = viewModelScope.launch {
            try {
                _cameraError.value = null
                val profile = calibrationEngine.runClosedLoopCalibration(caps, _settings.value)
                applyCalibrationProfileInternal(caps, profile, updateCameraPreview = true)
            } catch (e: Exception) {
                if (e !is kotlinx.coroutines.CancellationException) {
                    _cameraError.value = e.message ?: "Erro na calibração por hardware"
                }
                lastSurfaceTexture?.let { cameraController.updatePreview(_settings.value) }
            }
        }
    }

    fun cancelHardwareCalibration() {
        activeCalibrationJob?.cancel()
        activeCalibrationJob = null
    }

    fun startDarkCaptureSequence(darkFrameCount: Int = 9) {
        val caps = _capabilities.value ?: return
        if (!caps.isRawSupported) {
            _cameraError.value = "Este dispositivo não suporta captura RAW_SENSOR."
            return
        }
        if (activeSessionJob?.isActive == true || activeCalibrationJob?.isActive == true) return

        activeSessionJob = viewModelScope.launch {
            try {
                _cameraError.value = null
                intervalometer.runDarkSession(
                    caps,
                    _settings.value,
                    darkFrameCount,
                    ignoreStorageWarning = _ignoreStorageWarning.value
                )
                refreshDarkLibrary()
                lastSurfaceTexture?.let { cameraController.updatePreview(_settings.value) }
            } catch (e: Exception) {
                if (e !is kotlinx.coroutines.CancellationException) {
                    _cameraError.value = e.message ?: "Erro ao capturar Master Dark"
                }
                lastSurfaceTexture?.let { cameraController.updatePreview(_settings.value) }
            }
        }
    }

    fun startFlatCaptureSequence(flatFrameCount: Int = 15) {
        val caps = _capabilities.value ?: return
        if (!caps.isRawSupported) {
            _cameraError.value = "Este dispositivo não suporta captura RAW_SENSOR."
            return
        }
        if (activeSessionJob?.isActive == true || activeCalibrationJob?.isActive == true) return

        activeSessionJob = viewModelScope.launch {
            try {
                _cameraError.value = null
                intervalometer.runFlatSession(
                    caps,
                    _settings.value,
                    flatFrameCount,
                    ignoreStorageWarning = _ignoreStorageWarning.value
                )
                refreshFlatLibrary()
                lastSurfaceTexture?.let { cameraController.updatePreview(_settings.value) }
            } catch (e: Exception) {
                if (e !is kotlinx.coroutines.CancellationException) {
                    _cameraError.value = e.message ?: "Erro ao capturar Master Flat"
                }
                lastSurfaceTexture?.let { cameraController.updatePreview(_settings.value) }
            }
        }
    }

    fun startCaptureSequence(
        fromMosaicAutoTrigger: Boolean = false,
        onCompleted: (CaptureSessionRecord) -> Unit = {}
    ) {
        val caps = _capabilities.value ?: return
        if (!caps.isRawSupported) {
            _cameraError.value = "Este dispositivo não suporta captura RAW_SENSOR."
            return
        }
        if (activeSessionJob?.isActive == true || activeCalibrationJob?.isActive == true) return

        activeSessionJob = viewModelScope.launch {
            try {
                _cameraError.value = null
                val rawRecord = intervalometer.runSession(
                    caps,
                    _settings.value,
                    ignoreStorageWarning = _ignoreStorageWarning.value
                )
                // Only auto-publish to Gallery if the user explicitly enabled the toggle
                val record = if (_autoSaveGallery.value) {
                    localExporter.publishToGallery(rawRecord).fold(
                        onSuccess = { uri ->
                            rawRecord.copy(
                                galleryUri = uri,
                                syncMessage = "Salvo na galeria (Pictures/${LocalPackageExporter.GALLERY_ALBUM_NAME})"
                            )
                        },
                        onFailure = { rawRecord }
                    )
                } else {
                    rawRecord
                }
                _sessions.update { listOf(record) + it }
                _selectedSessionId.value = record.captureId
                recomputeMatchingDarkAndDisk()
                lastSurfaceTexture?.let { cameraController.updatePreview(_settings.value) }

                // If mosaic plan is active, mark current tile completed and advance
                if (_mosaicPlan.value.active) {
                    markCurrentMosaicTileCaptured(record.captureId)
                } else if (!fromMosaicAutoTrigger) {
                    onCompleted(record)
                }
            } catch (_: Exception) {
                loadIncompleteSessions()
                lastSurfaceTexture?.let { cameraController.updatePreview(_settings.value) }
            }
        }
    }

    fun cancelCaptureSequence() {
        intervalometer.requestNativeCancel()
        activeSessionJob?.cancel()
        activeSessionJob = null
    }

    fun selectSession(captureId: String) {
        _selectedSessionId.value = captureId
    }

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

    // -------------------------------------------------------------------------
    // Server config, TOFU TLS, explicit HTTP consent, upload, batch & polling
    // -------------------------------------------------------------------------

    fun updateSyncServer(host: String, port: Int) {
        val safePort = port.coerceIn(1, 65535)
        val updated = SyncConfig(serverHost = host.trim(), serverPort = safePort)
        val changed = updated.hostKey != _syncConfig.value.hostKey
        _syncConfig.value = updated
        prefs.edit()
            .putString("server_host", updated.serverHost)
            .putInt("server_port", updated.serverPort)
            .apply()
        if (changed) {
            _authStatusMessage.value = null
        }
        refreshSecurityStateForCurrentHost()
    }

    private fun refreshSecurityStateForCurrentHost() {
        val hostKey = _syncConfig.value.hostKey
        _pinnedCertFingerprint.value = observatoryRepo.tofuStore.getPinnedFingerprint(hostKey)
        _httpAllowedForHost.value = observatoryRepo.tofuStore.isHttpAllowed(hostKey)
        _adminAuthenticated.value = observatoryRepo.authStore.hasSession(hostKey)
        _hasSavedAdminPassword.value = observatoryRepo.authStore.hasSavedPassword(hostKey)
    }

    fun loginAdmin(password: String) {
        if (_isAuthenticating.value) return
        val cfg = _syncConfig.value
        viewModelScope.launch {
            _isAuthenticating.value = true
            _authStatusMessage.value = "Autenticando no Observatório..."
            val res = observatoryRepo.loginAdmin(cfg, password, rememberPassword = true)
            refreshSecurityStateForCurrentHost()
            _isAuthenticating.value = false
            res.fold(
                onSuccess = { msg ->
                    _authStatusMessage.value = msg
                    val retry = pendingSecurityRetry
                    if (_securityPrompt.value is SecurityPrompt.AdminLogin) {
                        _securityPrompt.value = null
                        pendingSecurityRetry = null
                    }
                    retry?.invoke()
                },
                onFailure = { err ->
                    if (!handleSecurityException(err) { loginAdmin(password) }) {
                        _authStatusMessage.value = err.message ?: "Falha na autenticação"
                    }
                }
            )
        }
    }

    fun logoutAdmin() {
        val cfg = _syncConfig.value
        viewModelScope.launch {
            _isAuthenticating.value = true
            observatoryRepo.logoutAdmin(cfg)
            refreshSecurityStateForCurrentHost()
            _isAuthenticating.value = false
            _authStatusMessage.value = "Sessão encerrada neste servidor."
        }
    }

    fun setHttpAllowedForCurrentHost(allowed: Boolean) {
        val hostKey = _syncConfig.value.hostKey
        observatoryRepo.tofuStore.setHttpAllowed(hostKey, allowed)
        refreshSecurityStateForCurrentHost()
    }

    fun clearPinnedCertificateForCurrentHost() {
        val hostKey = _syncConfig.value.hostKey
        observatoryRepo.tofuStore.clearPin(hostKey)
        refreshSecurityStateForCurrentHost()
        _connectionTest.value = ConnectionTestResult(
            isTesting = false,
            isReachable = null,
            message = "Certificado salvo removido para $hostKey. Será fixado no próximo acesso (TOFU)."
        )
    }

    fun dismissSecurityPrompt() {
        _securityPrompt.value = null
        pendingSecurityRetry = null
    }

    fun confirmTrustNewCertificate(hostKey: String, newSha256: String) {
        observatoryRepo.tofuStore.pinFingerprint(hostKey, newSha256)
        refreshSecurityStateForCurrentHost()
        val retry = pendingSecurityRetry
        _securityPrompt.value = null
        pendingSecurityRetry = null
        retry?.invoke()
    }

    fun confirmAllowHttpFallback(hostKey: String) {
        observatoryRepo.tofuStore.setHttpAllowed(hostKey, true)
        refreshSecurityStateForCurrentHost()
        val retry = pendingSecurityRetry
        _securityPrompt.value = null
        pendingSecurityRetry = null
        retry?.invoke()
    }

    private fun handleSecurityException(err: Throwable, retryAction: () -> Unit): Boolean {
        return when (err) {
            is TofuCertificateMismatchException -> {
                pendingSecurityRetry = retryAction
                _securityPrompt.value = SecurityPrompt.TofuMismatch(
                    hostKey = err.hostKey,
                    expectedSha256 = err.expectedSha256,
                    actualSha256 = err.actualSha256
                )
                true
            }
            is HttpConsentRequiredException -> {
                pendingSecurityRetry = retryAction
                _securityPrompt.value = SecurityPrompt.HttpConsent(
                    hostKey = err.hostKey,
                    httpUrl = err.httpUrl
                )
                true
            }
            is AdminAuthRequiredException -> {
                pendingSecurityRetry = retryAction
                _authStatusMessage.value = err.detail
                _securityPrompt.value = SecurityPrompt.AdminLogin(
                    hostKey = err.hostKey,
                    message = err.detail
                )
                true
            }
            else -> false
        }
    }

    fun testServerConnection(pendingPassword: String? = null) {
        val cfg = _syncConfig.value
        viewModelScope.launch {
            val targetUrl = observatoryRepo.effectiveBaseUrl(cfg)
            _connectionTest.value = ConnectionTestResult(isTesting = true, message = "Testando $targetUrl...")
            if (!pendingPassword.isNullOrEmpty()) {
                _isAuthenticating.value = true
                val loginRes = observatoryRepo.loginAdmin(cfg, pendingPassword, rememberPassword = true)
                refreshSecurityStateForCurrentHost()
                _isAuthenticating.value = false
                loginRes.fold(
                    onSuccess = { _authStatusMessage.value = it },
                    onFailure = { err ->
                        if (handleSecurityException(err) { testServerConnection(pendingPassword) }) {
                            _connectionTest.value = ConnectionTestResult(
                                isTesting = false,
                                isReachable = false,
                                message = err.message ?: "Confirmação de segurança necessária"
                            )
                            return@launch
                        }
                        _authStatusMessage.value = err.message ?: "Falha na autenticação"
                    }
                )
            }
            val res = observatoryRepo.testConnection(cfg)
            refreshSecurityStateForCurrentHost()
            res.fold(
                onSuccess = { msg ->
                    _connectionTest.value = ConnectionTestResult(isTesting = false, isReachable = true, message = msg)
                },
                onFailure = { err ->
                    handleSecurityException(err) { testServerConnection(pendingPassword) }
                    _connectionTest.value = ConnectionTestResult(
                        isTesting = false,
                        isReachable = false,
                        message = err.message ?: "Sem resposta do servidor"
                    )
                }
            )
        }
    }

    fun uploadSession(captureId: String, forceReupload: Boolean = false) {
        val session = _sessions.value.firstOrNull { it.captureId == captureId } ?: return
        val cfg = _syncConfig.value
        val targetServer = observatoryRepo.effectiveBaseUrl(cfg)

        if (!forceReupload && (session.syncStatus == SyncStatus.UPLOADED || session.syncStatus == SyncStatus.SOLVED)) {
            val srvId = session.serverCaptureId ?: session.captureId
            startPollingCaptureStatus(captureId, srvId)
            return
        }

        updateSession(captureId) {
            it.copy(syncStatus = SyncStatus.UPLOADING, syncMessage = "Enviando pacote RAW/TIFF...")
        }
        viewModelScope.launch {
            val result = observatoryRepo.uploadSession(cfg, session)
            refreshSecurityStateForCurrentHost()
            result.fold(
                onSuccess = { accepted ->
                    val dir = File(session.sessionDirPath)
                    SyncStateStore.write(
                        dir,
                        PersistedSyncState(
                            status = SyncStatus.UPLOADED.name,
                            captureId = accepted.serverCaptureId,
                            server = accepted.serverBaseUrl,
                            lastError = null
                        )
                    )
                    updateSession(captureId) {
                        it.copy(
                            syncStatus = SyncStatus.UPLOADED,
                            serverCaptureId = accepted.serverCaptureId,
                            syncMessage = accepted.statusText
                        )
                    }
                    startPollingCaptureStatus(captureId, accepted.serverCaptureId)
                },
                onFailure = { err ->
                    val dir = File(session.sessionDirPath)
                    if (handleSecurityException(err) { uploadSession(captureId, forceReupload) }) {
                        SyncStateStore.write(
                            dir,
                            PersistedSyncState(
                                status = SyncStatus.BLOCKED.name,
                                server = targetServer,
                                lastError = err.message
                            )
                        )
                        updateSession(captureId) {
                            it.copy(syncStatus = SyncStatus.BLOCKED, syncMessage = err.message)
                        }
                    } else {
                        // Queue reliable WorkManager retry with exponential backoff
                        SyncStateStore.write(
                            dir,
                            PersistedSyncState(
                                status = SyncStatus.QUEUED.name,
                                server = targetServer,
                                lastError = err.message
                            )
                        )
                        CaptureUploadWorker.enqueueUpload(getApplication(), session, cfg)
                        observeUploadWorker(captureId, dir)
                        updateSession(captureId) {
                            it.copy(
                                syncStatus = SyncStatus.QUEUED,
                                syncMessage = "Na fila (retry automático): ${err.message ?: "sem conexão"}"
                            )
                        }
                    }
                }
            )
        }
    }

    /** Sends all pending sessions via POST /api/captures/upload-batch (fallback to single uploads). */
    fun uploadAllPendingSessions() {
        if (_isBatchUploading.value) return
        val pending = _sessions.value.filter {
            it.syncStatus == SyncStatus.LOCAL_ONLY ||
                it.syncStatus == SyncStatus.FAILED ||
                it.syncStatus == SyncStatus.QUEUED ||
                it.syncStatus == SyncStatus.BLOCKED
        }
        if (pending.isEmpty()) return
        val cfg = _syncConfig.value
        val targetServer = observatoryRepo.effectiveBaseUrl(cfg)

        viewModelScope.launch {
            _isBatchUploading.value = true
            pending.forEach { s ->
                updateSession(s.captureId) {
                    it.copy(syncStatus = SyncStatus.UPLOADING, syncMessage = "Enviando lote...")
                }
            }
            try {
                val res = observatoryRepo.uploadBatch(cfg, pending)
                refreshSecurityStateForCurrentHost()
                res.fold(
                    onSuccess = { resultsMap ->
                        for (s in pending) {
                            val itemRes = resultsMap[s.captureId]
                            val dir = File(s.sessionDirPath)
                            if (itemRes != null && itemRes.isSuccess) {
                                val acc = itemRes.getOrThrow()
                                SyncStateStore.write(
                                    dir,
                                    PersistedSyncState(
                                        status = SyncStatus.UPLOADED.name,
                                        captureId = acc.serverCaptureId,
                                        server = acc.serverBaseUrl
                                    )
                                )
                                updateSession(s.captureId) {
                                    it.copy(
                                        syncStatus = SyncStatus.UPLOADED,
                                        serverCaptureId = acc.serverCaptureId,
                                        syncMessage = acc.statusText
                                    )
                                }
                                startPollingCaptureStatus(s.captureId, acc.serverCaptureId)
                            } else {
                                val errMsg = itemRes?.exceptionOrNull()?.message ?: "Erro no envio em lote"
                                SyncStateStore.write(
                                    dir,
                                    PersistedSyncState(
                                        status = SyncStatus.QUEUED.name,
                                        server = targetServer,
                                        lastError = errMsg
                                    )
                                )
                                CaptureUploadWorker.enqueueUpload(getApplication(), s, cfg)
                                observeUploadWorker(s.captureId, dir)
                                updateSession(s.captureId) {
                                    it.copy(syncStatus = SyncStatus.QUEUED, syncMessage = "Na fila: $errMsg")
                                }
                            }
                        }
                    },
                    onFailure = { err ->
                        val isSecurity = handleSecurityException(err) { uploadAllPendingSessions() }
                        val nextStatus = if (isSecurity) SyncStatus.BLOCKED else SyncStatus.QUEUED
                        for (s in pending) {
                            val dir = File(s.sessionDirPath)
                            SyncStateStore.write(
                                dir,
                                PersistedSyncState(
                                    status = nextStatus.name,
                                    server = targetServer,
                                    lastError = err.message
                                )
                            )
                            if (!isSecurity) {
                                CaptureUploadWorker.enqueueUpload(getApplication(), s, cfg)
                                observeUploadWorker(s.captureId, dir)
                            }
                            updateSession(s.captureId) {
                                it.copy(syncStatus = nextStatus, syncMessage = err.message ?: "Erro no lote")
                            }
                        }
                    }
                )
            } finally {
                _isBatchUploading.value = false
            }
        }
    }

    private fun observeUploadWorker(captureId: String, sessionDir: File) {
        val wm = WorkManager.getInstance(getApplication())
        viewModelScope.launch {
            wm.getWorkInfosForUniqueWorkFlow(CaptureUploadWorker.uniqueWorkName(captureId))
                .collect { infos ->
                    val info = infos.firstOrNull() ?: return@collect
                    when (info.state) {
                        WorkInfo.State.SUCCEEDED -> {
                            val persisted = SyncStateStore.read(sessionDir)
                            val srvId = persisted?.captureId ?: captureId
                            updateSession(captureId) {
                                it.copy(
                                    syncStatus = SyncStatus.UPLOADED,
                                    serverCaptureId = srvId,
                                    syncMessage = "Enviado em segundo plano — aguardando plate-solve"
                                )
                            }
                            startPollingCaptureStatus(captureId, srvId)
                        }
                        WorkInfo.State.FAILED -> {
                            val persisted = SyncStateStore.read(sessionDir)
                            val st = persisted?.syncStatusEnum() ?: SyncStatus.FAILED
                            updateSession(captureId) {
                                it.copy(syncStatus = st, syncMessage = persisted?.lastError ?: "Falha no envio")
                            }
                        }
                        else -> Unit
                    }
                }
        }
    }

    /** Polls GET /api/captures/{id} until COMPLETED or FAILED, updates quality metrics & compass calibration. */
    fun startPollingCaptureStatus(localCaptureId: String, serverCaptureId: String) {
        if (pollingJobs[localCaptureId]?.isActive == true) return
        pollingJobs[localCaptureId] = viewModelScope.launch {
            val cfg = _syncConfig.value
            val maxAttempts = 180 // ~12 minutes
            for (attempt in 0 until maxAttempts) {
                if (!isActive) break
                val res = observatoryRepo.fetchCaptureStatus(cfg, serverCaptureId)
                val info = res.getOrNull()
                if (info != null) {
                    val statusUpper = info.status?.uppercase(Locale.US) ?: ""
                    val session = _sessions.value.firstOrNull { it.captureId == localCaptureId } ?: break
                    val dir = File(session.sessionDirPath)

                    when (statusUpper) {
                        "COMPLETED" -> {
                            var calApplied = session.calibrationApplied
                            if (!calApplied && info.solvedRaDeg != null && info.solvedDecDeg != null) {
                                calApplied = compassCalibrationStore.recordFromPlateSolve(
                                    captureId = serverCaptureId,
                                    solvedRaDeg = info.solvedRaDeg,
                                    solvedDecDeg = info.solvedDecDeg,
                                    solvedRotationDeg = info.solvedRotationDeg,
                                    telemetry = session.telemetry
                                )
                            }
                            val qualitySummary = buildQualityBadge(info)
                            SyncStateStore.write(
                                dir,
                                PersistedSyncState(
                                    status = SyncStatus.SOLVED.name,
                                    captureId = serverCaptureId,
                                    server = observatoryRepo.effectiveBaseUrl(cfg),
                                    serverInfo = PersistedServerInfo.fromModel(info),
                                    calibrationApplied = calApplied
                                )
                            )
                            updateSession(localCaptureId) {
                                it.copy(
                                    syncStatus = SyncStatus.SOLVED,
                                    serverCaptureId = serverCaptureId,
                                    serverInfo = info,
                                    calibrationApplied = calApplied,
                                    syncMessage = qualitySummary
                                )
                            }
                            break
                        }

                        "FAILED", "ERROR" -> {
                            val errMsg = info.errorMessage ?: "Plate-solve falhou no servidor"
                            SyncStateStore.write(
                                dir,
                                PersistedSyncState(
                                    status = SyncStatus.SOLVE_FAILED.name,
                                    captureId = serverCaptureId,
                                    server = observatoryRepo.effectiveBaseUrl(cfg),
                                    lastError = errMsg,
                                    serverInfo = PersistedServerInfo.fromModel(info)
                                )
                            )
                            updateSession(localCaptureId) {
                                it.copy(
                                    syncStatus = SyncStatus.SOLVE_FAILED,
                                    serverCaptureId = serverCaptureId,
                                    serverInfo = info,
                                    syncMessage = errMsg
                                )
                            }
                            break
                        }

                        else -> {
                            val label = statusUpper.ifBlank { "PROCESSANDO" }
                            updateSession(localCaptureId) {
                                it.copy(
                                    syncStatus = SyncStatus.UPLOADED,
                                    serverCaptureId = serverCaptureId,
                                    serverInfo = info,
                                    syncMessage = "Servidor: $label…"
                                )
                            }
                        }
                    }
                }
                delay(4000L)
            }
            pollingJobs.remove(localCaptureId)
        }
    }

    private fun buildQualityBadge(info: ServerCaptureInfo): String {
        val parts = mutableListOf("Plate-solve OK")
        info.qualityScore?.let { parts.add(String.format(Locale.US, "Q=%.0f", it)) }
        info.limitingMag?.let { parts.add(String.format(Locale.US, "Vlim %.1f", it)) }
        info.fwhmArcsec?.let { parts.add(String.format(Locale.US, "FWHM %.1f\"", it)) }
        return parts.joinToString(" • ")
    }

    fun resetCompassCalibration() {
        compassCalibrationStore.reset()
    }

    // -------------------------------------------------------------------------
    // Guided Capture (uncovered sky) & Automatic Mosaic Planner
    // -------------------------------------------------------------------------

    fun toggleGuidedCapture(enabled: Boolean) {
        if (!enabled) {
            _skyGuidance.value = SkyGuidanceState(enabled = false)
            return
        }
        _skyGuidance.update { it.copy(enabled = true, error = null) }
        refreshCoverageGrid()
    }

    fun refreshCoverageGrid() {
        val cfg = _syncConfig.value
        viewModelScope.launch {
            _skyGuidance.update { it.copy(enabled = true, isLoading = true, error = null) }
            val res = observatoryRepo.fetchCoverageGrid(cfg)
            refreshSecurityStateForCurrentHost()
            res.fold(
                onSuccess = { grid ->
                    cachedCoverageGrid = grid
                    updateGuidanceSnapshot()
                },
                onFailure = { err ->
                    handleSecurityException(err) { refreshCoverageGrid() }
                    _skyGuidance.update {
                        it.copy(
                            isLoading = false,
                            error = err.message ?: "Não foi possível obter cobertura do servidor"
                        )
                    }
                }
            )
        }
    }

    fun startMosaicPlan(mode: MosaicPlanMode) {
        val caps = _capabilities.value
        val fovH = caps?.let {
            CelestialTelemetryCollector.computeFovDeg(it.sensorWidthMm.toDouble(), it.focalLengthMm.toDouble())
        } ?: 45.0
        val fovV = caps?.let {
            CelestialTelemetryCollector.computeFovDeg(it.sensorHeightMm.toDouble(), it.focalLengthMm.toDouble())
        } ?: 34.0
        val plan = SkyGuidanceEngine.generateMosaicPlan(
            mode = mode,
            pointing = livePointing.value,
            fovHDeg = fovH,
            fovVDeg = fovV,
            grid = cachedCoverageGrid
        )
        _mosaicPlan.value = plan
    }

    fun stopMosaicPlan() {
        _mosaicPlan.value = MosaicPlanState()
    }

    fun toggleMosaicAutoTrigger(enabled: Boolean) {
        _mosaicPlan.update { it.copy(autoTriggerEnabled = enabled, steadyHoldSec = 0f) }
    }

    fun skipCurrentMosaicTile() {
        _mosaicPlan.update { plan ->
            if (!plan.active || plan.tiles.isEmpty()) return@update plan
            val nextIdx = (plan.currentTileIndex + 1 until plan.tiles.size).firstOrNull { !plan.tiles[it].captured }
                ?: plan.tiles.indexOfFirst { !it.captured }.takeIf { it >= 0 }
                ?: plan.currentTileIndex
            plan.copy(currentTileIndex = nextIdx, steadyHoldSec = 0f)
        }
    }

    private fun markCurrentMosaicTileCaptured(captureId: String) {
        _mosaicPlan.update { plan ->
            if (!plan.active) return@update plan
            val idx = plan.currentTileIndex
            val updatedTiles = plan.tiles.mapIndexed { i, tile ->
                if (i == idx) tile.copy(captured = true, captureId = captureId) else tile
            }
            val nextIdx = (idx + 1 until updatedTiles.size).firstOrNull { !updatedTiles[it].captured }
                ?: updatedTiles.indexOfFirst { !it.captured }
            if (nextIdx < 0) {
                plan.copy(tiles = updatedTiles, steadyHoldSec = 0f, autoTriggerEnabled = false)
            } else {
                plan.copy(tiles = updatedTiles, currentTileIndex = nextIdx, steadyHoldSec = 0f)
            }
        }
    }

    private fun startGuidanceAndMosaicLoop() {
        viewModelScope.launch {
            var tick = 0
            while (isActive) {
                delay(200L)
                tick++

                // Update uncovered sky guidance at ~2 Hz when active
                if (_skyGuidance.value.enabled && cachedCoverageGrid != null && tick % 2 == 0) {
                    updateGuidanceSnapshot()
                }

                // Mosaic auto-trigger check (5 Hz): requires pointing within tolerance & gyro steady for ~2s
                val plan = _mosaicPlan.value
                if (plan.active && plan.autoTriggerEnabled && !intervalometerState.value.phase.isBusy) {
                    val tile = plan.currentTile
                    if (tile != null && !tile.captured && lastSurfaceTexture != null) {
                        val pointing = livePointing.value
                        val errDeg = SkyGuidanceEngine.errorToTileDeg(pointing, tile)
                        if (errDeg <= plan.toleranceDeg && pointing.isSteady) {
                            val nextHold = (plan.steadyHoldSec + 0.2f).coerceAtMost(2.0f)
                            _mosaicPlan.value = plan.copy(steadyHoldSec = nextHold)
                            if (nextHold >= 2.0f) {
                                _mosaicPlan.value = plan.copy(steadyHoldSec = 0f)
                                startCaptureSequence(fromMosaicAutoTrigger = true)
                            }
                        } else if (plan.steadyHoldSec > 0f) {
                            _mosaicPlan.value = plan.copy(steadyHoldSec = 0f)
                        }
                    }
                }
            }
        }
    }

    private fun updateGuidanceSnapshot() {
        val caps = _capabilities.value
        val fovH = caps?.let {
            CelestialTelemetryCollector.computeFovDeg(it.sensorWidthMm.toDouble(), it.focalLengthMm.toDouble())
        } ?: 45.0
        val fovV = caps?.let {
            CelestialTelemetryCollector.computeFovDeg(it.sensorHeightMm.toDouble(), it.focalLengthMm.toDouble())
        } ?: 34.0
        _skyGuidance.value = SkyGuidanceEngine.computeGuidance(
            grid = cachedCoverageGrid,
            pointing = livePointing.value,
            fovH = fovH,
            fovV = fovV
        )
    }

    // -------------------------------------------------------------------------
    // Local Export / Gallery / Delete / Load Sessions
    // -------------------------------------------------------------------------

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
        pollingJobs.remove(captureId)?.cancel()

        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                localExporter.deleteFromGallery(session)
                val sessionDir = File(session.sessionDirPath)
                if (sessionDir.exists()) {
                    sessionDir.deleteRecursively()
                }
            }

            val remaining = _sessions.value.filterNot { it.captureId == captureId }
            _sessions.value = remaining
            if (_selectedSessionId.value == captureId) {
                _selectedSessionId.value = remaining.firstOrNull()?.captureId
            }
            recomputeMatchingDarkAndDisk()
        }
    }

    fun deleteIncompleteSession(captureId: String) {
        val target = _incompleteSessions.value.firstOrNull { it.captureId == captureId } ?: return
        viewModelScope.launch(Dispatchers.IO) {
            File(target.sessionDirPath).deleteRecursively()
            loadIncompleteSessions()
            recomputeMatchingDarkAndDisk()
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
                        val tel = TelemetryJson.reader.decodeFromString<AstroTelemetryPayload>(telFile.readText())
                        // Do NOT auto-publish to gallery at startup — only read existing gallery marker!
                        val galleryUri = if (localExporter.hasGalleryMarker(dir)) {
                            localExporter.readTrackedGalleryUri(dir)?.takeIf { localExporter.isGalleryEntryPresent(it) }
                        } else {
                            null
                        }
                        val persistedSync = SyncStateStore.read(dir)
                        val syncStatus = persistedSync?.syncStatusEnum() ?: SyncStatus.LOCAL_ONLY
                        val srvInfo = persistedSync?.serverInfo?.toModel()
                        val syncMsg = when (syncStatus) {
                            SyncStatus.SOLVED -> srvInfo?.let { buildQualityBadge(it) } ?: "Plate-solve concluído"
                            SyncStatus.UPLOADED -> "Enviado — aguardando plate-solve"
                            SyncStatus.QUEUED -> persistedSync?.lastError ?: "Na fila de envio"
                            SyncStatus.FAILED, SyncStatus.SOLVE_FAILED, SyncStatus.BLOCKED -> persistedSync?.lastError
                            else -> null
                        }
                        val starCount = tel.stackInfo.starCount
                        val fwhm = tel.stackInfo.fwhmPx
                        val qWarn = when {
                            starCount != null && starCount < 5 -> "Poucas estrelas ($starCount) — verifique nuvens/exposição."
                            fwhm != null && fwhm > 6.5 -> String.format(Locale.US, "FWHM alto (%.1f px) — verifique o foco.", fwhm)
                            else -> null
                        }
                        CaptureSessionRecord(
                            captureId = tel.captureId,
                            sessionDirPath = dir.absolutePath,
                            tiffPath = tiff.absolutePath,
                            previewJpgPath = jpg.absolutePath,
                            telemetryJsonPath = telFile.absolutePath,
                            telemetry = tel,
                            alignedFrames = tel.stackInfo.framesAligned ?: tel.stackInfo.frameCount,
                            skippedFrames = tel.stackInfo.framesSkipped ?: 0,
                            syncStatus = syncStatus,
                            syncMessage = syncMsg,
                            galleryUri = galleryUri,
                            previewVersion = jpg.lastModified(),
                            serverCaptureId = persistedSync?.captureId,
                            serverInfo = srvInfo,
                            qualityWarning = qWarn,
                            calibrationApplied = persistedSync?.calibrationApplied == true
                        )
                    }.getOrNull()
                } ?: emptyList()

            _sessions.value = loaded
            if (_selectedSessionId.value == null) {
                _selectedSessionId.value = loaded.firstOrNull()?.captureId
            }

            // Resume status polling for any already-uploaded captures
            loaded.filter { it.syncStatus == SyncStatus.UPLOADED }.forEach { s ->
                startPollingCaptureStatus(s.captureId, s.serverCaptureId ?: s.captureId)
            }

            loadIncompleteSessions()
        }
    }

    private fun loadIncompleteSessions() {
        viewModelScope.launch(Dispatchers.IO) {
            val root = File(getApplication<Application>().filesDir, "sessions")
            if (!root.exists()) {
                _incompleteSessions.value = emptyList()
                return@launch
            }
            val list = root.listFiles()
                ?.filter { it.isDirectory }
                ?.mapNotNull { dir ->
                    val tiff = File(dir, "stacked_linear.tiff")
                    val rawDir = File(dir, "raw")
                    if (tiff.exists() || !rawDir.exists()) return@mapNotNull null
                    val rawCount = rawDir.listFiles { f -> f.name.endsWith(".raw16") }?.size ?: 0
                    if (rawCount <= 0) return@mapNotNull null
                    val marker = File(dir, "incomplete.txt")
                    val reason = runCatching {
                        if (marker.exists()) marker.readText().substringAfter('|', "Sessão interrompida")
                        else "RAWs preservados"
                    }.getOrDefault("RAWs preservados")
                    IncompleteSessionInfo(
                        captureId = dir.name,
                        sessionDirPath = dir.absolutePath,
                        frameCount = rawCount,
                        reason = reason
                    )
                } ?: emptyList()
            _incompleteSessions.value = list
        }
    }

    override fun onCleared() {
        super.onCleared()
        pollingJobs.values.forEach { it.cancel() }
        stopSensors()
        cameraController.close("ViewModel encerrado")
    }
}
