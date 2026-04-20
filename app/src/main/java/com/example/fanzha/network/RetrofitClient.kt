package com.example.fanzha.network

import android.content.Context
import com.example.fanzha.config.AppConfigManager
import com.example.fanzha.coordinator.AnalysisRequest
import com.example.fanzha.coordinator.AnalysisResponse
import com.example.fanzha.coordinator.AntiFraudApiService
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import okhttp3.MultipartBody
import okhttp3.RequestBody
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part
import retrofit2.http.Query
import java.util.concurrent.TimeUnit

/**
 * Retrofit 客户端
 * 提供网络请求能力，支持动态 BaseUrl
 */
class RetrofitClient private constructor(
    private val context: Context
) {
    
    companion object {
        @Volatile
        private var instance: RetrofitClient? = null
        private val INSTANCE_LOCK = Any()
        
        fun getInstance(context: Context): RetrofitClient {
            return instance ?: synchronized(INSTANCE_LOCK) {
                instance ?: RetrofitClient(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
    
    /** OkHttpClient */
    private val okHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .addInterceptor(
                HttpLoggingInterceptor().apply {
                    level = HttpLoggingInterceptor.Level.BODY
                }
            )
            .build()
    }
    
    /** Retrofit 实例 */
    private val retrofit by lazy {
        val baseUrl = AppConfigManager.getInstance(context).getApiBaseUrl()
        Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }
    
    /** API 服务 */
    val apiService: AntiFraudApiService by lazy {
        retrofit.create(AntiFraudApiService::class.java)
    }
    
    /** 健康检查服务 */
    val healthService: HealthApiService by lazy {
        retrofit.create(HealthApiService::class.java)
    }
}

/**
 * 反诈核心 API 服务（原有接口 + 新增安全报告接口）
 */
interface AntiFraudApiService {
    // 原有接口
    @POST("api/analyze")
    suspend fun analyze(@Body request: AnalysisRequest): AnalysisResponse

    @Multipart
    @POST("api/vision/analyze_image")
    suspend fun analyzeImage(
        @Part file: MultipartBody.Part,
        @Part("userProfile") userProfile: RequestBody
    ): ImageAnalysisResponse

    // ===================== 【新增】安全报告接口 =====================
    @GET("api/report/security")
    suspend fun getSecurityReport(@Query("user_phone") userPhone: String): SecurityReportResponse
}

/**
 * 健康检查 API 服务
 */
interface HealthApiService {
    @GET("api/health")
    suspend fun healthCheck(): HealthResponse
}

/**
 * 健康检查响应
 */
data class HealthResponse(
    val status: String? = null,
    val message: String? = null,
    val timestamp: Long? = null
)

/**
 * 截图分析响应
 */
data class ImageAnalysisResponse(
    val is_true: Boolean,
    val risk_level: String,
    val reason: String
)

// ===================== 【新增】安全报告响应实体类 =====================
data class SecurityReportResponse(
    val code: Int,
    val username: String,
    val report_time: String,
    val content: String,
    val risk_count: Int,
    val safe_tips: String
)
