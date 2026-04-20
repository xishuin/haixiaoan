package com.example.fanzha.coordinator

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.util.LruCache
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import com.example.fanzha.model.EmergencyContact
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
            // 基础金钱动作
            "转账", "打款", "汇款", "保证金", "手续费", "解冻费", "工本费",
            // 诱导行为
            "共享屏幕", "录屏", "投屏", "资产清查", "笔录", "安全账户", "指定账户",
            // 敏感身份信息
            "验证码", "校验码", "动态码", "身份证号", "手持身份证", "银行卡号",
            // 诈骗场景：刷单返利
            "刷单", "兼职", "佣金", "返利", "日结", "任务包", "垫付", "代付",
            // 诈骗场景：公检法
            "逮捕令", "通缉令", "洗钱", "涉案", "刑事", "侦查", "公安局", "检察院",
            // 诈骗场景：金融理财
            "理财", "内幕", "漏洞", "带路", "高收益", "虚拟币", "USDT", "贷款", "征信", "黑名单"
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

            // 核心修复：提取敏感词上下文的500字
            val contextMessages = extractHighRiskContext(messages)

            val request = AnalysisRequest(
                deviceId = getDeviceId(),
                appPackage = appContext.packageName,
                appName = "反诈卫士测试版",
                permissions = listOf("RECORD_AUDIO", "ACCESSIBILITY", "SYSTEM_ALERT_WINDOW"),
                networkConnections = emptyList(),
                suspiciousBehavior = listOf("检测到高危词"),
                contextMessages = contextMessages,
                userProfile = getUserProfile(),
                emergency_contact = emergencyContact
            )

            val response = apiService.analyze(request)
            if (response.riskLevel == "high") {
                performImageAnalysis()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            // 核心修复：请求发完后，彻底清空消息队列，迎接下一次抓取！
            queueMutex.withLock {
                messageQueue.clear()
            }
        }
    }

    /**
     * 提取敏感词上下文的500字
     * 当检测到敏感词时，只发送敏感词周围的上下文，提高服务器判断效率
     */
    private fun extractHighRiskContext(messages: List<String>): List<String> {
        // 将所有消息合并成一个字符串
        val fullText = messages.joinToString(separator = " ")
        
        // 查找所有敏感词的位置
        val highRiskPositions = mutableListOf<Int>()
        for (word in HIGH_RISK_WORDS) {
            var index = fullText.indexOf(word)
            while (index != -1) {
                highRiskPositions.add(index)
                index = fullText.indexOf(word, index + word.length)
            }
        }
        
        if (highRiskPositions.isEmpty()) {
            // 如果没有敏感词，返回一个合理长度的消息（最多5000字）
            val limitedText = fullText.take(5000)
            return listOf(limitedText)
        }
        
        // 排序敏感词位置
        highRiskPositions.sort()
        
        // 提取敏感词上下文
        val contextLength = 5000
        
        // 计算覆盖所有敏感词的最小范围
        val firstPosition = highRiskPositions[0]
        val lastPosition = highRiskPositions.last()
        
        // 计算起始位置，确保不小于0
        var start = maxOf(0, firstPosition - contextLength / 2)
        // 计算结束位置，确保不超过文本长度
        var end = minOf(fullText.length, lastPosition + contextLength / 2)
        
        // 确保提取的上下文长度不超过500字
        if (end - start > contextLength) {
            // 如果范围超过500字，以第一个敏感词为中心
            start = maxOf(0, firstPosition - contextLength / 2)
            end = minOf(fullText.length, start + contextLength)
        }
        
        // 提取上下文
        val contextText = fullText.substring(start, end)
        
        // 包装成列表返回
        return listOf(contextText)
    }

    private suspend fun performImageAnalysis() {
        try {
            if (!ScreenshotUtils.checkStoragePermission(appContext)) return

            // 核心修复：使用无障碍服务的物理截图
            val accService = com.example.fanzha.service.AntiFraudAccessibilityService.getInstance()
            
            if (accService == null) {
                // 无障碍服务没开，没法物理截图
                return
            }

            // 调用无障碍服务的物理截图
            accService.takeScreenshot(object : com.example.fanzha.service.AntiFraudAccessibilityService.Companion.ScreenshotCallback {
                override fun onScreenshotSuccess(bitmap: android.graphics.Bitmap) {
                    // 截图成功！这是真正的当前屏幕（比如微信聊天界面）
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        try {
                            // 1. 保存这张物理截图
                            val screenshotFile = com.example.fanzha.utils.ScreenshotUtils.saveScreenshotToFile(bitmap, appContext)
                            
                            if (screenshotFile != null) {
                                // 2. 调用公开方法处理图片分析
                                performImageAnalysis(screenshotFile)
                            }
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }
                }

                override fun onScreenshotFailed(error: String) {
                    // 截图失败的日志记录
                    android.util.Log.e("ContextCoordinator", "自动物理截屏失败: $error")
                }
            })
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // ==================== 新增：供外部（悬浮窗）手动调用的图像分析 ====================
    
    /**
     * 接收外部传入的截图文件进行手动研判
     * 注意：这里没有 private，所以外部可以访问
     */
    suspend fun performImageAnalysis(imageFile: File) {
        try {
            // 1. 构建图片请求体
            val requestBody = imageFile.asRequestBody("image/jpeg".toMediaTypeOrNull())
            val filePart = MultipartBody.Part.createFormData(
                "file",
                imageFile.name,
                requestBody
            )

            // 2. 构建用户画像请求体
            val userProfile = getUserProfile()
            val userProfileBody = userProfile.toRequestBody("text/plain".toMediaTypeOrNull())

            // 3. 发送网络请求
            val imageResponse = apiService.analyzeImage(
                file = filePart,
                userProfile = userProfileBody
            )

            // 4. 这里的逻辑可以跟之前一样，如果风险高就弹窗
            if (imageResponse.risk_level == "high") {
                // 注意：由于在协程中，如果有 UI 操作需要切换到主线程
                withContext(Dispatchers.Main) {
                    // 触发高风险弹窗
                    AlertWindowManager.getInstance(appContext).showAlert(
                        reason = imageResponse.reason
                    )
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            throw e // 抛出异常让悬浮窗的 catch 块能捕获并 Toast 提示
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

    /**
     * 清理指纹缓存，减轻内存压力
     */
    fun clearFingerprintCache() {
        synchronized(fingerprintCache) {
            fingerprintCache.evictAll()
        }
    }

    // ===================== 【只改这里】紧急联系人从 String 换成对象 =====================
    private var emergencyContact: EmergencyContact? = null

    fun setEmergencyContact(contact: EmergencyContact) {
        this.emergencyContact = contact
    }

}

// ==================== API 定义【只改这里】 ====================

data class AnalysisRequest(
    @SerializedName("device_id")          val deviceId: String,
    @SerializedName("app_package")         val appPackage: String,
    @SerializedName("app_name")             val appName: String,
    @SerializedName("permissions")          val permissions: List<String>,
    @SerializedName("network_connections")  val networkConnections: List<String>,
    @SerializedName("suspicious_behavior")  val suspiciousBehavior: List<String>,
    @SerializedName("context_messages")     val contextMessages: List<String>,
    @SerializedName("user_profile")         val userProfile: String,
    @SerializedName("emergency_contact")     val emergency_contact: EmergencyContact? = null
)

data class AnalysisResponse(
    @SerializedName("risk_level")   val riskLevel: String,
    @SerializedName("explanation")  val explanation: String,
    @SerializedName("risk_type")     val riskType: String? = null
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