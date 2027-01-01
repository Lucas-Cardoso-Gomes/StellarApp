package com.astrostacker.network

import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part
import retrofit2.http.Path
import retrofit2.http.Query

interface ObservatoryApi {
    @GET("api/health")
    suspend fun checkHealth(): Response<ResponseBody>

    @GET("api/auth/status")
    suspend fun getAuthStatus(): Response<ResponseBody>

    @POST("api/auth/login")
    suspend fun loginAdmin(
        @Body body: RequestBody
    ): Response<ResponseBody>

    @POST("api/auth/logout")
    suspend fun logoutAdmin(): Response<ResponseBody>

    @Multipart
    @POST("api/captures/upload")
    suspend fun uploadCapturePackage(
        @Part tiffFile: MultipartBody.Part,
        @Part previewJpgFile: MultipartBody.Part,
        @Part telemetryJsonFile: MultipartBody.Part
    ): Response<ResponseBody>

    @Multipart
    @POST("api/captures/upload-batch")
    suspend fun uploadBatch(
        @Part files: List<MultipartBody.Part>
    ): Response<ResponseBody>

    @GET("api/captures/{id}")
    suspend fun getCapture(
        @Path("id") captureId: String
    ): Response<ResponseBody>

    @GET("api/captures")
    suspend fun listCaptures(): Response<ResponseBody>

    @GET("api/coverage/grid")
    suspend fun getCoverageGrid(
        @Query("raCells") raCells: Int = 72,
        @Query("decCells") decCells: Int = 36
    ): Response<ResponseBody>
}
