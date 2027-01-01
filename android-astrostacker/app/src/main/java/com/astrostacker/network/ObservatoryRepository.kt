package com.astrostacker.network

import android.content.Context
import com.astrostacker.astro.SkyCoverageGrid
import com.astrostacker.data.model.CaptureSessionRecord
import com.astrostacker.data.model.ServerCaptureInfo
import com.astrostacker.data.model.SyncConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.Retrofit
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManager
import kotlin.math.abs
import kotlin.math.cos

data class UploadAcceptedResult(
    val serverCaptureId: String,
    val statusText: String,
    val serverBaseUrl: String
)

class ObservatoryRepository(context: Context) {

    val tofuStore = TofuTrustStore(context.applicationContext)
    val authStore = ObservatoryAuthStore(context.applicationContext)
    private val json = Json { ignoreUnknownKeys = true }

    private fun buildClientForHost(hostKey: String, useHttps: Boolean): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .cookieJar(authStore.createCookieJar(hostKey))
        if (useHttps) {
            val tm = tofuStore.createTrustManager(hostKey)
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(tm), SecureRandom())
            }
            builder
                .sslSocketFactory(sslContext.socketFactory, tm)
                // Self-signed LAN certs are authenticated by TOFU SHA-256 certificate pin above
                .hostnameVerifier { _, _ -> true }
        }
        return builder.build()
    }

    private fun createApi(baseUrl: String, hostKey: String): ObservatoryApi {
        val useHttps = baseUrl.startsWith("https://", ignoreCase = true)
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(buildClientForHost(hostKey, useHttps))
            .build()
            .create(ObservatoryApi::class.java)
    }

    /**
     * Resolves the effective base URL respecting explicit scheme and explicit per-host HTTP consent.
     * NEVER falls back silently from HTTPS to HTTP.
     */
    fun effectiveBaseUrl(config: SyncConfig): String {
        return when {
            config.explicitScheme == "http" -> config.httpBaseUrl
            config.explicitScheme == "https" -> config.baseUrl
            tofuStore.isHttpAllowed(config.hostKey) -> config.httpBaseUrl
            else -> config.baseUrl
        }
    }

    private suspend fun <T> executeWithSecurityPolicy(
        config: SyncConfig,
        call: suspend (ObservatoryApi, String) -> T
    ): T {
        val baseUrl = effectiveBaseUrl(config)
        val useHttps = baseUrl.startsWith("https://", ignoreCase = true)
        return try {
            call(createApi(baseUrl, config.hostKey), baseUrl)
        } catch (t: Throwable) {
            // Certificate mismatch must ALWAYS surface clearly (never downgrade to HTTP)
            TofuTrustStore.findTofuMismatch(t)?.let { throw it }

            // If HTTPS failed due to TLS/SSL handshake (e.g. server only serves HTTP),
            // require explicit user consent before falling back to HTTP.
            if (useHttps && isSslFailure(t) && config.explicitScheme == null) {
                throw HttpConsentRequiredException(config.hostKey, config.httpBaseUrl)
            }
            throw t
        }
    }

    private fun isSslFailure(t: Throwable?): Boolean {
        var cur = t
        val seen = HashSet<Throwable>()
        while (cur != null && seen.add(cur)) {
            if (cur is SSLException) return true
            cur = cur.cause
        }
        return false
    }

    private fun parseErrorMessage(rawBody: String?, fallback: String): String {
        if (rawBody.isNullOrBlank()) return fallback
        val parsed = runCatching {
            json.parseToJsonElement(rawBody).jsonObject.str("error")
        }.getOrNull()
        return parsed?.takeIf { it.isNotBlank() } ?: rawBody.take(240)
    }

    private suspend fun performLoginRequest(api: ObservatoryApi, password: String): Pair<Boolean, String> {
        val payload = buildJsonObject { put("password", password) }.toString()
        val body = payload.toRequestBody("application/json; charset=utf-8".toMediaType())
        val resp = api.loginAdmin(body)
        if (resp.isSuccessful) {
            return true to "Autenticado como administrador ✓"
        }
        val errText = parseErrorMessage(resp.errorBody()?.string(), "HTTP ${resp.code()}")
        return false to errText
    }

    /**
     * Ensures a valid session cookie is present when the user saved a password for this host.
     * Returns true if a fresh login succeeded.
     */
    private suspend fun tryLoginWithSavedPassword(api: ObservatoryApi, hostKey: String): Boolean {
        val savedPwd = authStore.getSavedPassword(hostKey) ?: return false
        val (ok, _) = runCatching { performLoginRequest(api, savedPwd) }.getOrDefault(false to "")
        return ok
    }

    suspend fun loginAdmin(
        config: SyncConfig,
        password: String,
        rememberPassword: Boolean = true
    ): Result<String> = runCatching {
        require(password.isNotEmpty()) { "Informe a senha de administrador do Observatório." }
        executeWithSecurityPolicy(config) { api, _ ->
            val (ok, msg) = performLoginRequest(api, password)
            if (!ok) {
                error(msg)
            }
            if (rememberPassword) {
                authStore.savePassword(config.hostKey, password)
            } else {
                authStore.clearSavedPassword(config.hostKey)
            }
            msg
        }
    }

    suspend fun logoutAdmin(config: SyncConfig): Result<Unit> = runCatching {
        runCatching {
            executeWithSecurityPolicy(config) { api, _ ->
                api.logoutAdmin()
            }
        }
        authStore.clearAllForHost(config.hostKey)
    }

    suspend fun checkAuthStatus(config: SyncConfig): Result<ServerAuthStatus> = runCatching {
        executeWithSecurityPolicy(config) { api, _ ->
            val resp = api.getAuthStatus()
            if (!resp.isSuccessful) {
                error("HTTP ${resp.code()} ao consultar autenticação")
            }
            val body = resp.body()?.string().orEmpty()
            val obj = json.parseToJsonElement(body).jsonObject
            ServerAuthStatus(
                setupRequired = obj.bool("setupRequired") == true,
                isAdmin = obj.bool("isAdmin") == true,
                setupTokenRequired = obj.bool("setupTokenRequired") == true
            )
        }
    }

    suspend fun testConnection(config: SyncConfig): Result<String> = runCatching {
        executeWithSecurityPolicy(config) { api, baseUrl ->
            val response = api.checkHealth()
            if (!response.isSuccessful) {
                error("Servidor respondeu HTTP ${response.code()}")
            }
            val proto = if (baseUrl.startsWith("https://")) {
                val pin = tofuStore.getPinnedFingerprint(config.hostKey)?.take(14) ?: "TOFU"
                "HTTPS (SHA-256: $pin…)"
            } else {
                "HTTP (sem criptografia)"
            }
            val authNote = runCatching {
                val stResp = api.getAuthStatus()
                if (!stResp.isSuccessful) return@runCatching ""
                val obj = json.parseToJsonElement(stResp.body()?.string().orEmpty()).jsonObject
                val setupReq = obj.bool("setupRequired") == true
                var isAdmin = obj.bool("isAdmin") == true
                if (!isAdmin && !setupReq && authStore.hasSavedPassword(config.hostKey)) {
                    isAdmin = tryLoginWithSavedPassword(api, config.hostKey)
                }
                when {
                    isAdmin -> " • Admin autenticado ✓"
                    setupReq -> " • Configure a senha inicial no navegador"
                    else -> " • Faça login com a senha para enviar"
                }
            }.getOrDefault("")
            "Conectado ao Observatório via $proto$authNote"
        }
    }

    suspend fun uploadSession(
        config: SyncConfig,
        session: CaptureSessionRecord
    ): Result<UploadAcceptedResult> = runCatching {
        val tiffFile = File(session.tiffPath)
        val previewFile = File(session.previewJpgPath)
        val telemetryFile = File(session.telemetryJsonPath)

        require(tiffFile.exists()) { "Arquivo stacked_linear.tiff não encontrado" }
        require(previewFile.exists()) { "Arquivo preview_stretched.jpg não encontrado" }
        require(telemetryFile.exists()) { "Arquivo telemetry.json não encontrado" }

        executeWithSecurityPolicy(config) { api, baseUrl ->
            if (!authStore.hasSession(config.hostKey) && authStore.hasSavedPassword(config.hostKey)) {
                tryLoginWithSavedPassword(api, config.hostKey)
            }

            fun buildParts(): Triple<MultipartBody.Part, MultipartBody.Part, MultipartBody.Part> = Triple(
                MultipartBody.Part.createFormData(
                    "stacked_linear.tiff",
                    "stacked_linear.tiff",
                    tiffFile.asRequestBody("image/tiff".toMediaType())
                ),
                MultipartBody.Part.createFormData(
                    "preview_stretched.jpg",
                    "preview_stretched.jpg",
                    previewFile.asRequestBody("image/jpeg".toMediaType())
                ),
                MultipartBody.Part.createFormData(
                    "telemetry.json",
                    "telemetry.json",
                    telemetryFile.asRequestBody("application/json".toMediaType())
                )
            )

            var (tiffPart, previewPart, telemetryPart) = buildParts()
            var response = api.uploadCapturePackage(tiffPart, previewPart, telemetryPart)

            if (response.code() == 401) {
                authStore.clearSessionCookie(config.hostKey)
                if (tryLoginWithSavedPassword(api, config.hostKey)) {
                    val retryParts = buildParts()
                    response = api.uploadCapturePackage(retryParts.first, retryParts.second, retryParts.third)
                }
            }

            if (response.code() == 401) {
                authStore.clearSessionCookie(config.hostKey)
                val err = parseErrorMessage(
                    response.errorBody()?.string(),
                    "Senha de administrador necessária para enviar ao Observatório."
                )
                throw AdminAuthRequiredException(config.hostKey, err)
            }

            if (!response.isSuccessful) {
                val err = parseErrorMessage(response.errorBody()?.string(), "HTTP ${response.code()}")
                error("Falha no envio (${response.code()}): $err")
            }
            val bodyStr = response.body()?.string().orEmpty()
            val parsedId = parseCaptureIdFromJson(bodyStr) ?: session.captureId
            UploadAcceptedResult(
                serverCaptureId = parsedId,
                statusText = if (response.code() == 202) "Aceito (202) — aguardando plate-solve" else "Enviado (${response.code()})",
                serverBaseUrl = baseUrl
            )
        }
    }

    /**
     * Uploads a batch of sessions using POST /api/captures/upload-batch, with automatic fallback
     * to individual single uploads if the server does not support batch upload.
     */
    suspend fun uploadBatch(
        config: SyncConfig,
        sessions: List<CaptureSessionRecord>
    ): Result<Map<String, Result<UploadAcceptedResult>>> = runCatching {
        if (sessions.isEmpty()) return@runCatching emptyMap()
        if (sessions.size == 1) {
            val s = sessions.first()
            val singleRes = uploadSession(config, s)
            singleRes.exceptionOrNull()?.let { ex ->
                if (ex is TofuCertificateMismatchException ||
                    ex is HttpConsentRequiredException ||
                    ex is AdminAuthRequiredException
                ) {
                    throw ex
                }
            }
            return@runCatching mapOf(s.captureId to singleRes)
        }

        val validSessions = sessions.filter {
            File(it.tiffPath).exists() && File(it.telemetryJsonPath).exists()
        }
        if (validSessions.isEmpty()) return@runCatching emptyMap()

        val batchAttempt = runCatching {
            executeWithSecurityPolicy(config) { api, baseUrl ->
                if (!authStore.hasSession(config.hostKey) && authStore.hasSavedPassword(config.hostKey)) {
                    tryLoginWithSavedPassword(api, config.hostKey)
                }

                val stemToLocalId = mutableMapOf<String, String>()
                fun buildBatchParts(): List<MultipartBody.Part> {
                    val parts = mutableListOf<MultipartBody.Part>()
                    stemToLocalId.clear()
                    for (s in validSessions) {
                        val stem = s.captureId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
                        stemToLocalId["$stem.tiff"] = s.captureId
                        val tiffFile = File(s.tiffPath)
                        val telFile = File(s.telemetryJsonPath)
                        parts.add(
                            MultipartBody.Part.createFormData(
                                "files",
                                "$stem.tiff",
                                tiffFile.asRequestBody("image/tiff".toMediaType())
                            )
                        )
                        parts.add(
                            MultipartBody.Part.createFormData(
                                "files",
                                "$stem.json",
                                telFile.asRequestBody("application/json".toMediaType())
                            )
                        )
                    }
                    return parts
                }

                var response = api.uploadBatch(buildBatchParts())
                if (response.code() == 401) {
                    authStore.clearSessionCookie(config.hostKey)
                    if (tryLoginWithSavedPassword(api, config.hostKey)) {
                        response = api.uploadBatch(buildBatchParts())
                    }
                }
                if (response.code() == 401) {
                    authStore.clearSessionCookie(config.hostKey)
                    val err = parseErrorMessage(
                        response.errorBody()?.string(),
                        "Senha de administrador necessária para envio em lote."
                    )
                    throw AdminAuthRequiredException(config.hostKey, err)
                }
                if (response.code() == 404 || response.code() == 405 || response.code() == 501) {
                    error("BATCH_UNSUPPORTED")
                }
                if (!response.isSuccessful) {
                    val err = parseErrorMessage(response.errorBody()?.string(), "HTTP ${response.code()}")
                    error("Falha no envio em lote (${response.code()}): $err")
                }

                val body = response.body()?.string().orEmpty()
                val outMap = mutableMapOf<String, Result<UploadAcceptedResult>>()
                val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                val resultsArr = (root?.get("items") as? JsonArray) ?: (root?.get("results") as? JsonArray)
                if (resultsArr != null) {
                    for (item in resultsArr) {
                        val obj = item as? JsonObject ?: continue
                        val fileName = obj.str("file_name") ?: obj.str("fileName") ?: continue
                        val localId = stemToLocalId[fileName] ?: continue
                        val err = obj.str("error")
                        val srvId = obj.str("captureId") ?: obj.str("capture_id")
                        if (!err.isNullOrBlank()) {
                            outMap[localId] = Result.failure(IllegalStateException(err))
                        } else if (!srvId.isNullOrBlank()) {
                            outMap[localId] = Result.success(
                                UploadAcceptedResult(
                                    serverCaptureId = srvId,
                                    statusText = "Enviado em lote — aguardando plate-solve",
                                    serverBaseUrl = baseUrl
                                )
                            )
                        }
                    }
                }
                // Fill any session omitted from results
                for (s in validSessions) {
                    if (!outMap.containsKey(s.captureId)) {
                        outMap[s.captureId] = Result.success(
                            UploadAcceptedResult(
                                serverCaptureId = s.captureId,
                                statusText = "Enviado em lote",
                                serverBaseUrl = baseUrl
                            )
                        )
                    }
                }
                outMap.toMap()
            }
        }

        // Propagate security & auth prompts directly; fall back to single uploads only on batch incompatibility
        batchAttempt.exceptionOrNull()?.let { ex ->
            if (ex is TofuCertificateMismatchException ||
                ex is HttpConsentRequiredException ||
                ex is AdminAuthRequiredException
            ) {
                throw ex
            }
        }

        batchAttempt.getOrElse {
            // Fallback to individual single uploads
            val fallbackResults = mutableMapOf<String, Result<UploadAcceptedResult>>()
            for (s in validSessions) {
                val r = uploadSession(config, s)
                r.exceptionOrNull()?.let { ex ->
                    if (ex is TofuCertificateMismatchException ||
                        ex is HttpConsentRequiredException ||
                        ex is AdminAuthRequiredException
                    ) {
                        throw ex
                    }
                }
                fallbackResults[s.captureId] = r
            }
            fallbackResults
        }
    }

    suspend fun fetchCaptureStatus(
        config: SyncConfig,
        serverCaptureId: String
    ): Result<ServerCaptureInfo> = runCatching {
        executeWithSecurityPolicy(config) { api, _ ->
            if (!authStore.hasSession(config.hostKey) && authStore.hasSavedPassword(config.hostKey)) {
                tryLoginWithSavedPassword(api, config.hostKey)
            }
            val response = api.getCapture(serverCaptureId)
            if (!response.isSuccessful) {
                error("HTTP ${response.code()} ao consultar status de $serverCaptureId")
            }
            val body = response.body()?.string().orEmpty()
            val obj = json.parseToJsonElement(body).jsonObject
            parseServerCaptureInfo(obj)
        }
    }

    /**
     * Fetches the sky coverage grid from GET /api/coverage/grid (contract §5).
     * Falls back to GET /api/captures and local rasterization if /api/coverage/grid is unavailable.
     */
    suspend fun fetchCoverageGrid(
        config: SyncConfig,
        raCells: Int = 72,
        decCells: Int = 36
    ): Result<SkyCoverageGrid> = runCatching {
        executeWithSecurityPolicy(config) { api, _ ->
            val gridResp = runCatching { api.getCoverageGrid(raCells, decCells) }.getOrNull()
            if (gridResp != null && gridResp.isSuccessful) {
                val body = gridResp.body()?.string().orEmpty()
                val obj = json.parseToJsonElement(body).jsonObject
                val rCells = obj.int("raCells") ?: obj.int("ra_cells") ?: raCells
                val dCells = obj.int("decCells") ?: obj.int("dec_cells") ?: decCells
                val arr = obj["cells"]?.jsonArray
                if (arr != null && arr.size == rCells * dCells) {
                    val values = FloatArray(arr.size) { i ->
                        arr[i].jsonPrimitive.floatOrNull ?: 0f
                    }
                    return@executeWithSecurityPolicy SkyCoverageGrid(
                        raCells = rCells,
                        decCells = dCells,
                        cells = values,
                        fetchedAtMs = System.currentTimeMillis(),
                        fromFallback = false
                    )
                }
            }

            // Fallback: build coverage grid locally from GET /api/captures
            val listResp = api.listCaptures()
            if (!listResp.isSuccessful) {
                error("HTTP ${listResp.code()} ao obter cobertura do céu")
            }
            val body = listResp.body()?.string().orEmpty()
            val root = json.parseToJsonElement(body)
            val items = when (root) {
                is JsonArray -> root
                is JsonObject -> (root["captures"] as? JsonArray) ?: (root["items"] as? JsonArray) ?: JsonArray(emptyList())
                else -> JsonArray(emptyList())
            }
            rasterizeCapturesToGrid(items, raCells, decCells)
        }
    }

    private fun rasterizeCapturesToGrid(items: JsonArray, raCells: Int, decCells: Int): SkyCoverageGrid {
        val cells = FloatArray(raCells * decCells)
        val raStep = 360.0 / raCells
        val decStep = 180.0 / decCells

        for (el in items) {
            val obj = el as? JsonObject ?: continue
            val status = obj.str("status") ?: ""
            if (!status.equals("COMPLETED", ignoreCase = true)) continue
            val ra = obj.dbl("solvedRaDeg") ?: obj.dbl("solved_ra_deg") ?: continue
            val dec = obj.dbl("solvedDecDeg") ?: obj.dbl("solved_dec_deg") ?: continue
            val fovH = obj.dbl("solvedFovHorizontalDeg") ?: obj.dbl("fovHorizontalDeg") ?: 30.0
            val fovV = obj.dbl("solvedFovVerticalDeg") ?: obj.dbl("fovVerticalDeg") ?: 22.0
            val expSec = (obj.dbl("totalIntegrationSec") ?: obj.dbl("total_integration_sec") ?: 10.0).toFloat()
            val radiusDeg = maxOf(fovH, fovV) * 0.55

            for (row in 0 until decCells) {
                val cellDec = 90.0 - (row + 0.5) * decStep
                if (abs(cellDec - dec) > radiusDeg) continue
                val cosDec = cos(Math.toRadians(cellDec)).coerceAtLeast(0.1)
                for (col in 0 until raCells) {
                    val cellRa = (col + 0.5) * raStep
                    var dRa = abs(cellRa - ra)
                    if (dRa > 180.0) dRa = 360.0 - dRa
                    val ang = kotlin.math.hypot(dRa * cosDec, cellDec - dec)
                    if (ang <= radiusDeg) {
                        cells[row * raCells + col] += expSec.coerceAtLeast(1f)
                    }
                }
            }
        }
        return SkyCoverageGrid(
            raCells = raCells,
            decCells = decCells,
            cells = cells,
            fetchedAtMs = System.currentTimeMillis(),
            fromFallback = true
        )
    }

    private fun parseCaptureIdFromJson(rawBody: String): String? {
        if (rawBody.isBlank()) return null
        val obj = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull() ?: return null
        return obj.str("captureId") ?: obj.str("capture_id") ?: obj.str("id")
    }

    private fun parseServerCaptureInfo(obj: JsonObject): ServerCaptureInfo {
        return ServerCaptureInfo(
            status = obj.str("status"),
            solvedRaDeg = obj.dbl("solvedRaDeg") ?: obj.dbl("solved_ra_deg"),
            solvedDecDeg = obj.dbl("solvedDecDeg") ?: obj.dbl("solved_dec_deg"),
            solvedRotationDeg = obj.dbl("solvedRotationDeg") ?: obj.dbl("solved_rotation_deg"),
            solvedFovHorizontalDeg = obj.dbl("solvedFovHorizontalDeg") ?: obj.dbl("solved_fov_horizontal_deg"),
            solvedFovVerticalDeg = obj.dbl("solvedFovVerticalDeg") ?: obj.dbl("solved_fov_vertical_deg"),
            rmsErrorArcsec = obj.dbl("rmsErrorArcsec") ?: obj.dbl("rms_error_arcsec"),
            matchedStars = obj.int("matchedStars") ?: obj.int("matched_stars"),
            limitingMag = obj.dbl("limitingMag") ?: obj.dbl("limiting_mag"),
            skyBrightnessMagArcsec2 = obj.dbl("skyBrightnessMagArcsec2") ?: obj.dbl("sky_brightness_mag_arcsec2"),
            photometricZeroPoint = obj.dbl("photometricZeroPoint") ?: obj.dbl("photometric_zero_point"),
            fwhmArcsec = obj.dbl("fwhmArcsec") ?: obj.dbl("fwhm_arcsec"),
            elongation = obj.dbl("elongation"),
            qualityScore = obj.dbl("qualityScore") ?: obj.dbl("quality_score"),
            detectedStars = obj.int("detectedStars") ?: obj.int("detected_stars"),
            errorMessage = obj.str("errorMessage") ?: obj.str("error_message")
        )
    }

    private fun JsonObject.str(key: String): String? {
        val el: JsonElement = this[key] ?: return null
        val p = el as? JsonPrimitive ?: return null
        return if (p.isString) p.content else p.content.takeIf { it != "null" }
    }

    private fun JsonObject.dbl(key: String): Double? =
        (this[key] as? JsonPrimitive)?.doubleOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
