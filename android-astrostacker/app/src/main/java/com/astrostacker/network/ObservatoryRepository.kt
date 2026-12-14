package com.astrostacker.network

import com.astrostacker.data.model.CaptureSessionRecord
import com.astrostacker.data.model.SyncConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.asRequestBody
import retrofit2.Retrofit
import java.io.File
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class ObservatoryRepository {

    private val selfSignedTrustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            require(!chain.isNullOrEmpty()) { "Certificado TLS ausente do servidor." }
            chain[0].checkValidity()
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val okHttpClient: OkHttpClient by lazy {
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(selfSignedTrustManager), SecureRandom())
        }
        OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, selfSignedTrustManager)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .build()
    }

    private fun createApi(baseUrl: String): ObservatoryApi {
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(okHttpClient)
            .build()
            .create(ObservatoryApi::class.java)
    }

    private suspend fun <T> withProtocolFallback(
        config: SyncConfig,
        call: suspend (ObservatoryApi) -> T
    ): T {
        return try {
            call(createApi(config.baseUrl))
        } catch (tlsErr: SSLException) {
            val fallback = config.fallbackHttpBaseUrl ?: throw tlsErr
            call(createApi(fallback))
        }
    }

    suspend fun testConnection(config: SyncConfig): Result<String> = runCatching {
        val response = withProtocolFallback(config) { api -> api.checkHealth() }
        if (!response.isSuccessful) {
            error("Servidor respondeu HTTP ${response.code()}")
        }
        response.body()?.string()?.takeIf { it.isNotBlank() } ?: "Observatório online (HTTPS)"
    }

    suspend fun uploadSession(config: SyncConfig, session: CaptureSessionRecord): Result<String> = runCatching {
        val tiffFile = File(session.tiffPath)
        val previewFile = File(session.previewJpgPath)
        val telemetryFile = File(session.telemetryJsonPath)

        require(tiffFile.exists()) { "Arquivo stacked_linear.tiff não encontrado" }
        require(previewFile.exists()) { "Arquivo preview_stretched.jpg não encontrado" }
        require(telemetryFile.exists()) { "Arquivo telemetry.json não encontrado" }

        val response = withProtocolFallback(config) { api ->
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
            api.uploadCapturePackage(tiffPart, previewPart, telemetryPart)
        }

        if (!response.isSuccessful) {
            val err = response.errorBody()?.string() ?: "HTTP ${response.code()}"
            error("Falha no envio: $err")
        }
        response.body()?.string() ?: "Enviado com sucesso"
    }
}
