package com.astrostacker.network

import okhttp3.MultipartBody
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part

interface ObservatoryApi {
    @GET("api/health")
    suspend fun checkHealth(): Response<ResponseBody>

    @Multipart
    @POST("api/captures/upload")
    suspend fun uploadCapturePackage(
        @Part tiffFile: MultipartBody.Part,
        @Part previewJpgFile: MultipartBody.Part,
        @Part telemetryJsonFile: MultipartBody.Part
    ): Response<ResponseBody>
}
