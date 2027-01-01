package com.astrostacker.network

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.astrostacker.data.model.AstroTelemetryPayload
import com.astrostacker.data.model.CaptureSessionRecord
import com.astrostacker.data.model.SyncConfig
import com.astrostacker.data.model.SyncStatus
import com.astrostacker.data.model.TelemetryJson
import com.astrostacker.storage.PersistedSyncState
import com.astrostacker.storage.SyncStateStore
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Reliable background upload worker with WorkManager exponential backoff and persisted sync.json
 * deduplication so sessions are never uploaded twice across restarts.
 */
class CaptureUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val captureId = inputData.getString(KEY_CAPTURE_ID) ?: return Result.failure()
        val sessionDirPath = inputData.getString(KEY_SESSION_DIR) ?: return Result.failure()
        val host = inputData.getString(KEY_SERVER_HOST) ?: return Result.failure()
        val port = inputData.getInt(KEY_SERVER_PORT, 5000)

        val sessionDir = File(sessionDirPath)
        if (!sessionDir.exists()) return Result.failure()

        val config = SyncConfig(serverHost = host, serverPort = port)
        val repo = ObservatoryRepository(applicationContext)
        val targetServer = repo.effectiveBaseUrl(config)

        // Skip if already uploaded/solved on the same server
        val existing = SyncStateStore.read(sessionDir)
        if (existing != null && existing.server == targetServer &&
            (existing.syncStatusEnum() == SyncStatus.UPLOADED || existing.syncStatusEnum() == SyncStatus.SOLVED)
        ) {
            return Result.success(
                workDataOf(
                    KEY_CAPTURE_ID to captureId,
                    KEY_SERVER_CAPTURE_ID to (existing.captureId ?: captureId)
                )
            )
        }

        val tiff = File(sessionDir, "stacked_linear.tiff")
        val jpg = File(sessionDir, "preview_stretched.jpg")
        val telFile = File(sessionDir, "telemetry.json")
        if (!tiff.exists() || !jpg.exists() || !telFile.exists()) {
            return Result.failure()
        }

        val telemetry = runCatching {
            TelemetryJson.reader.decodeFromString<AstroTelemetryPayload>(telFile.readText())
        }.getOrNull() ?: return Result.failure()

        val record = CaptureSessionRecord(
            captureId = captureId,
            sessionDirPath = sessionDir.absolutePath,
            tiffPath = tiff.absolutePath,
            previewJpgPath = jpg.absolutePath,
            telemetryJsonPath = telFile.absolutePath,
            telemetry = telemetry,
            alignedFrames = telemetry.stackInfo.frameCount,
            skippedFrames = telemetry.stackInfo.framesSkipped ?: 0
        )

        val res = repo.uploadSession(config, record)
        return res.fold(
            onSuccess = { accepted ->
                SyncStateStore.write(
                    sessionDir,
                    PersistedSyncState(
                        status = SyncStatus.UPLOADED.name,
                        captureId = accepted.serverCaptureId,
                        server = accepted.serverBaseUrl,
                        lastError = null
                    )
                )
                Result.success(
                    workDataOf(
                        KEY_CAPTURE_ID to captureId,
                        KEY_SERVER_CAPTURE_ID to accepted.serverCaptureId
                    )
                )
            },
            onFailure = { err ->
                when (err) {
                    is TofuCertificateMismatchException,
                    is HttpConsentRequiredException,
                    is AdminAuthRequiredException -> {
                        SyncStateStore.write(
                            sessionDir,
                            PersistedSyncState(
                                status = SyncStatus.BLOCKED.name,
                                captureId = existing?.captureId,
                                server = targetServer,
                                lastError = err.message
                            )
                        )
                        Result.failure()
                    }
                    else -> {
                        if (runAttemptCount >= MAX_RETRIES) {
                            SyncStateStore.write(
                                sessionDir,
                                PersistedSyncState(
                                    status = SyncStatus.FAILED.name,
                                    captureId = existing?.captureId,
                                    server = targetServer,
                                    lastError = err.message ?: "Falha após múltiplas tentativas"
                                )
                            )
                            Result.failure()
                        } else {
                            SyncStateStore.write(
                                sessionDir,
                                PersistedSyncState(
                                    status = SyncStatus.QUEUED.name,
                                    captureId = existing?.captureId,
                                    server = targetServer,
                                    lastError = "Tentativa ${runAttemptCount + 1}: ${err.message}"
                                )
                            )
                            Result.retry()
                        }
                    }
                }
            }
        )
    }

    companion object {
        const val KEY_CAPTURE_ID = "capture_id"
        const val KEY_SESSION_DIR = "session_dir"
        const val KEY_SERVER_HOST = "server_host"
        const val KEY_SERVER_PORT = "server_port"
        const val KEY_SERVER_CAPTURE_ID = "server_capture_id"
        private const val MAX_RETRIES = 6

        fun uniqueWorkName(captureId: String): String = "upload_$captureId"

        fun enqueueUpload(
            context: Context,
            session: CaptureSessionRecord,
            config: SyncConfig
        ) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<CaptureUploadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
                .setInputData(
                    workDataOf(
                        KEY_CAPTURE_ID to session.captureId,
                        KEY_SESSION_DIR to session.sessionDirPath,
                        KEY_SERVER_HOST to config.serverHost,
                        KEY_SERVER_PORT to config.serverPort
                    )
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                uniqueWorkName(session.captureId),
                ExistingWorkPolicy.REPLACE,
                req
            )
        }
    }
}
