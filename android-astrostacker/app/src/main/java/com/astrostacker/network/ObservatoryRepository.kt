package com.astrostacker.network

import com.astrostacker.data.model.CaptureSessionRecord
import com.astrostacker.data.model.SyncConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.asRequestBody
import retrofit2.Retrofit
import java.io.File
import java.util.concurrent.TimeUnit

class ObservatoryRepository {

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    private fun createApi(config: SyncConfig): ObservatoryApi {
        return Retrofit.Builder()
            .baseUrl(config.baseUrl)
            .client(okHttpClient)
            .build()
            .create(ObservatoryApi::class.java)
    }

    suspend fun testConnection(config: SyncConfig): Result<String> = runCatching {
        val response = createApi(config).checkHealth()
        if (!response.isSuccessful) {
            error("Servidor respondeu HTTP ${response.code()}")
        }
        response.body()?.string()?.takeIf { it.isNotBlank() } ?: "Observatório online"
    }

    suspend fun uploadSession(config: SyncConfig, session: CaptureSessionRecord): Result<String> = runCatching {
        val tiffFile = File(session.tiffPath)
        val previewFile = File(session.previewJpgPath)
        val telemetryFile = File(session.telemetryJsonPath)

        require(tiffFile.exists()) { "Arquivo stacked_linear.tiff não encontrado" }
        require(previewFile.exists()) { "Arquivo preview_stretched.jpg não encontrado" }
        require(telemetryFile.exists()) { "Arquivo telemetry.json não encontrado" }

        val tiffPart = MultipartBody.Part.createFormData(
            "stacked_linear.tiff",
            "stacked_linear.tiff",
            tiffFile.asRequestBody("image/tiff".toMediaType())
        )
        val previewPart = MultipartBody.Part.createFormData(
            "preview_stretched.jpg",
            "preview_stretched.jpg",
            previewFile.asRequestBody("image/jpeg".toMediaType())
        )
        val telemetryPart = MultipartBody.Part.createFormData(
            "telemetry.json",
            "telemetry.json",
            telemetryFile.asRequestBody("application/json".toMediaType())
        )

        val response = createApi(config).uploadCapturePackage(tiffPart, previewPart, telemetryPart)
        if (!response.isSuccessful) {
            val err = response.errorBody()?.string() ?: "HTTP ${response.code()}"
            error("Falha no envio: $err")
        }
        response.body()?.string() ?: "Enviado com sucesso"
    }
}
