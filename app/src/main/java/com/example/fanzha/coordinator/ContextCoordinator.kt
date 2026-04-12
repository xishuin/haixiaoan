package com.example.fanzha.coordinator

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.util.LruCache
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import com.example.fanzha.service.AntiFraudAccessibilityService
import com.example.fanzha.stt.ILocalSttManager
import com.example.fanzha.utils.ActivityTracker
import com.example.fanzha.utils.ScreenshotUtils
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part
import com.google.gson.annotations.SerializedName
import java.io.File
import java.security.MessageDigest
import java.util.*
import java.util.concurrent.TimeUnit
import retrofit2.http.Body
/**
 * 中央协调器
 * 系统核心：整合多模态数据，进行去重、脱敏、高危词检测
 */
class ContextCoordinator private constructor(
    context: Context,
    private val sttManager: ILocalSttManager?,
    private val apiService: AntiFraudApiService
) {

    private val appContext = context.applicationContext

    companion object {
        @Volatile
        private var instance: ContextCoordinator? = null
        private val INSTANCE_LOCK = Any()

        private const val CACHE_CAPACITY = 100
        private const val WINDOW_CAPACITY = 15
        private const val DEBOUNCE_MS = 1000L
        private val CACHE_EXPIRY_MS = TimeUnit.MINUTES.toMillis(5)

        private val HIGH_RISK_WORDS = setOf(
            "转账", "共享屏幕", "安全账户", "验证码", "银行卡", "密码",
            "打款", "汇款", "投资", "理财", "刷单", "兼职",
            "中奖", "领奖", "手续费", "保证金", "解冻", "账户异常"
        )

        fun getInstance(
            context: Context,
            sttManager: ILocalSttManager? = null,
            apiService: AntiFraudApiService
        ): ContextCoordinator {
            return instance ?: synchronized(INSTANCE_LOCK) {
                instance ?: ContextCoordinator(context.applicationContext, sttManager, apiService).also {
                    instance = it
                }
            }
        }
    }

    private val messageQueue = LinkedList<String>()
    private val queueMutex = Mutex()
    private val fingerprintCache = LruCache<String, Long>(CACHE_CAPACITY)
    private var debounceJob: Job? = null

    private val coordinatorScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e ->
            e.printStackTrace()
        }
    )

    private val sharedPreferences: SharedPreferences by lazy {
        PreferenceManager.getDefaultSharedPreferences(appContext)
    }

    init {
        startDataSubscription()
    }

    private fun startDataSubscription() {
        sttManager?.let { stt ->
            coordinatorScope.launch {
                stt.sentenceFlow.collect { text ->
                    processIncomingText(text)
                }
            }
        }

        coordinatorScope.launch {
            AntiFraudAccessibilityService.textFlow.collect { text ->
                processIncomingText(text)
            }
        }
    }

    private suspend fun processIncomingText(text: String) {
        try {
            if (isDuplicate(text)) return
            val sanitizedText = sanitizeText(text)

            queueMutex.withLock {
                if (messageQueue.size >= WINDOW_CAPACITY) {
                    messageQueue.removeFirst()
                }
                messageQueue.addLast(sanitizedText)
            }

            if (containsHighRiskWords(sanitizedText)) {
                triggerDebounceAnalysis()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun isDuplicate(text: String): Boolean {
        val fingerprint = generateFingerprint(text)
        val currentTime = System.currentTimeMillis()
        synchronized(fingerprintCache) {
            val lastSeen = fingerprintCache.get(fingerprint)
            if (lastSeen != null && currentTime - lastSeen < CACHE_EXPIRY_MS) {
                return true
            }
            fingerprintCache.put(fingerprint, currentTime)
        }
        return false
    }

    private fun generateFingerprint(text: String): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(text.toByteArray())
            hash.joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            text.hashCode().toString()
        }
    }

    private fun sanitizeText(text: String): String {
        var sanitized = text
        val phoneRegex = Regex("1[3-9]\\d{9}")
        sanitized = phoneRegex.replace(sanitized) { matchResult ->
            val phone = matchResult.value
            phone.take(3) + "****" + phone.takeLast(4)
        }
        val bankCardRegex = Regex("\\d{16,19}")
        sanitized = bankCardRegex.replace(sanitized) { matchResult ->
            val card = matchResult.value
            if (card.length >= 8) card.take(4) + "****" + card.takeLast(4) else card
        }
        return sanitized
    }

    private fun containsHighRiskWords(text: String): Boolean {
        return HIGH_RISK_WORDS.any { word -> text.contains(word) }
    }

    private fun triggerDebounceAnalysis() {
        debounceJob?.cancel()
        debounceJob = coordinatorScope.launch {
            delay(DEBOUNCE_MS)
            performAnalysis()
        }
    }

    private suspend fun performAnalysis() {
        try {
            val messages = queueMutex.withLock { messageQueue.toList() }
            if (messages.isEmpty()) return

            val request = AnalysisRequest(
                deviceId = getDeviceId(),
                appPackage = appContext.packageName,
                appName = "反诈卫士测试版",
                permissions = listOf("RECORD_AUDIO", "ACCESSIBILITY", "SYSTEM_ALERT_WINDOW"),
                networkConnections = emptyList(),
                suspiciousBehavior = listOf("检测到高危词"),
                contextMessages = messages,
                userProfile = getUserProfile()
            )

            val response = apiService.analyze(request)
            if (response.riskLevel == "high") {
                performImageAnalysis()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private suspend fun performImageAnalysis() {
        try {
            if (!ScreenshotUtils.checkStoragePermission(appContext)) return

            // --- 核心修复点：从跟踪器获取当前 Activity ---
            val currentAct = ActivityTracker.getCurrentActivity()
            if (currentAct == null) {
                // 如果拿不到 Activity（比如处于后台），则无法通过这种方式截图
                return
            }

            val bitmap = ScreenshotUtils.captureActivityScreen(currentAct)
            if (bitmap == null) return

            val imageFile = ScreenshotUtils.saveScreenshotToFile(bitmap, appContext)
            if (imageFile == null) return

            // --- 核心修复点：使用 OkHttp 4 扩展函数语法 ---
            val requestBody = imageFile.asRequestBody("image/jpeg".toMediaTypeOrNull())

            val filePart = MultipartBody.Part.createFormData(
                "file",
                imageFile.name,
                requestBody
            )

            val userProfile = getUserProfile()
            val userProfileBody = userProfile.toRequestBody("text/plain".toMediaTypeOrNull())

            val imageResponse = apiService.analyzeImage(
                file = filePart,
                userProfile = userProfileBody
            )

            if (imageResponse.risk_level == "high") {
                // 触发高风险弹窗
                AlertWindowManager.getInstance(appContext).showAlert(
                    reason = imageResponse.reason
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun getDeviceId(): String {
        return sharedPreferences.getString("device_id", null) ?: run {
            val deviceId = UUID.randomUUID().toString()
            sharedPreferences.edit { putString("device_id", deviceId) }
            deviceId
        }
    }

    private fun getUserProfile(): String {
        return sharedPreferences.getString("user_profile", "其他") ?: "其他"
    }

    fun saveUserProfile(profile: String) {
        sharedPreferences.edit { putString("user_profile", profile) }
    }

    fun release() {
        coordinatorScope.cancel()
        debounceJob?.cancel()
        instance = null
    }
}

// ==================== API 定义保持不变 ====================

data class AnalysisRequest(
    @SerializedName("device_id")
    val deviceId: String,
    
    @SerializedName("app_package")
    val appPackage: String,
    
    @SerializedName("app_name")
    val appName: String,
    
    @SerializedName("permissions")
    val permissions: List<String>,
    
    @SerializedName("network_connections")
    val networkConnections: List<String>,
    
    @SerializedName("suspicious_behavior")
    val suspiciousBehavior: List<String>,
    
    @SerializedName("context_messages")
    val contextMessages: List<String>,
    
    @SerializedName("user_profile")
    val userProfile: String
)

data class AnalysisResponse(
    @SerializedName("risk_level")
    val riskLevel: String,
    
    @SerializedName("explanation")
    val explanation: String,
    
    @SerializedName("risk_type")
    val riskType: String? = null
)

data class ImageAnalysisResponse(
    val is_true: Boolean,
    val risk_level: String,
    val reason: String
)

interface AntiFraudApiService {
    @POST("api/analyze")
    suspend fun analyze(@Body request: AnalysisRequest): AnalysisResponse

    @Multipart
    @POST("api/analyze_image")
    suspend fun analyzeImage(
        @Part file: MultipartBody.Part,
        @Part("user_profile") userProfile: okhttp3.RequestBody? = null
    ): ImageAnalysisResponse
}