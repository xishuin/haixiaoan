package com.antifraud.coordinator

import android.content.Context
import android.util.LruCache
import com.antifraud.alert.AlertWindowManager
import com.antifraud.api.AntiFraudApiService
import com.antifraud.api.AnalyzeRequest
import com.antifraud.api.AnalyzeResponse
import com.antifraud.config.AppConfigManager
import com.antifraud.stt.ILocalSttManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.util.LinkedList
import java.util.concurrent.TimeUnit

/**
 * 上下文协调器（全局单例）
 * 
 * 核心职责：
 * 1. 订阅 STT 和 Accessibility 的双数据源
 * 2. 并发安全：Mutex 保护核心队列操作
 * 3. 指纹去重：SHA-256 + LruCache
 * 4. 脱敏处理：正则替换敏感信息
 * 5. 高危词触发：命中后防抖请求 API
 */
class ContextCoordinator private constructor(
    private val context: Context,
    private val coroutineScope: CoroutineScope,
    private val apiService: AntiFraudApiService,
    private val alertManager: AlertWindowManager
) {
    
    companion object {
        @Volatile
        private var instance: ContextCoordinator? = null
        private val INSTANCE_LOCK = Any()
        
        /** 上下文队列最大长度 */
        private const val MAX_CONTEXT_SIZE = 15
        
        /** LruCache 容量（指纹去重） */
        private const val FINGERPRINT_CACHE_SIZE = 100
        
        /** 指纹过期时间（毫秒） */
        private const val FINGERPRINT_EXPIRE_MS = 60000L // 1分钟
        
        /** API 请求防抖时间（毫秒） */
        private const val API_DEBOUNCE_MS = 1000L
        
        /** 高危词集合 */
        private val HIGH_RISK_KEYWORDS = setOf(
            "转账", "汇款", "共享屏幕", "安全账户", "验证码",
            "密码", "银行卡号", "身份证", "涉嫌违法", "冻结账户",
            "公安机关", "检察院", "法院", "通缉令", "逮捕令"
        )
        
        fun getInstance(
            context: Context,
            scope: CoroutineScope,
            apiService: AntiFraudApiService,
            alertManager: AlertWindowManager
        ): ContextCoordinator {
            return instance ?: synchronized(INSTANCE_LOCK) {
                instance ?: ContextCoordinator(
                    context.applicationContext,
                    scope,
                    apiService,
                    alertManager
                ).also { instance = it }
            }
        }
        
        fun destroy() {
            instance = null
        }
    }
    
    // ==================== 并发控制 ====================
    
    /** 核心操作互斥锁（所有队列操作必须通过此锁） */
    private val coreMutex = Mutex()
    
    // ==================== 数据源订阅 ====================
    
    private var sttManager: ILocalSttManager? = null
    private var accessibilityFlow: SharedFlow<String>? = null
    
    private var sttJob: Job? = null
    private var accessibilityJob: Job? = null
    
    // ==================== 核心队列 ====================
    
    /** 上下文消息队列（Mutex保护） */
    private val contextQueue = LinkedList<ContextMessage>()
    
    /** 指纹去重缓存：SHA-256 -> 时间戳 */
    private val fingerprintCache = LruCache<String, Long>(FINGERPRINT_CACHE_SIZE)
    
    // ==================== 防抖控制 ====================
    
    /** API 请求防抖 Job */
    private var apiDebounceJob: Job? = null
    
    // ==================== 状态流 ====================
    
    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    
    // ==================== 数据类 ====================
    
    data class ContextMessage(
        val source: Source,
        val rawText: String,
        val sanitizedText: String,
        val fingerprint: String,
        val timestamp: Long = System.currentTimeMillis()
    ) {
        enum class Source { STT, ACCESSIBILITY }
    }
    
    // ==================== 生命周期 ====================
    
    /**
     * 启动协调器，订阅数据源
     */
    fun start(sttManager: ILocalSttManager, accessibilityFlow: SharedFlow<String>) {
        if (_isRunning.value) return
        
        this.sttManager = sttManager
        this.accessibilityFlow = accessibilityFlow
        
        // 订阅 STT 数据流
        sttJob = coroutineScope.launch {
            sttManager.sentenceFlow
                .catch { e -> 
                    // 异常隔离：记录但不中断
                    e.printStackTrace()
                }
                .collect { text ->
                    processIncomingText(text, ContextMessage.Source.STT)
                }
        }
        
        // 订阅 Accessibility 数据流
        accessibilityJob = coroutineScope.launch {
            accessibilityFlow
                .catch { e ->
                    e.printStackTrace()
                }
                .collect { text ->
                    processIncomingText(text, ContextMessage.Source.ACCESSIBILITY)
                }
        }
        
        _isRunning.value = true
    }
    
    /**
     * 停止协调器
     */
    suspend fun stop() {
        sttJob?.cancelAndJoin()
        accessibilityJob?.cancelAndJoin()
        sttJob = null
        accessibilityJob = null
        
        coreMutex.withLock {
            contextQueue.clear()
            fingerprintCache.evictAll()
        }
        
        _isRunning.value = false
    }
    
    // ==================== 核心处理逻辑 ====================
    
    /**
     * 处理输入文本（并发安全）
     */
    private suspend fun processIncomingText(
        rawText: String,
        source: ContextMessage.Source
    ) = coreMutex.withLock {
        try {
            // 1. 计算指纹
            val fingerprint = calculateFingerprint(rawText)
            
            // 2. 去重检查
            if (isDuplicate(fingerprint)) {
                return@withLock // 重复内容，丢弃
            }
            
            // 3. 脱敏处理
            val sanitizedText = sanitizeSensitiveInfo(rawText)
            
            // 4. 构建消息对象
            val message = ContextMessage(
                source = source,
                rawText = rawText,
                sanitizedText = sanitizedText,
                fingerprint = fingerprint
            )
            
            // 5. 存入指纹缓存
            fingerprintCache.put(fingerprint, System.currentTimeMillis())
            
            // 6. 维护队列（最大15条）
            contextQueue.addLast(message)
            while (contextQueue.size > MAX_CONTEXT_SIZE) {
                contextQueue.removeFirst()
            }
            
            // 7. 高危词检测与触发
            if (containsHighRiskKeyword(sanitizedText)) {
                triggerApiAnalysis()
            }
            
        } catch (e: Exception) {
            // 异常隔离：核心逻辑崩溃不扩散
            e.printStackTrace()
        }
    }
    
    // ==================== 指纹与去重 ====================
    
    /**
     * 计算 SHA-256 指纹
     */
    private fun calculateFingerprint(text: String): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(text.toByteArray(Charsets.UTF_8))
            hash.joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            // 降级：使用简单哈希
            text.hashCode().toString()
        }
    }
    
    /**
     * 检查是否重复
     */
    private fun isDuplicate(fingerprint: String): Boolean {
        val lastSeen = fingerprintCache.get(fingerprint)
        return if (lastSeen != null) {
            // 检查是否过期
            val expired = System.currentTimeMillis() - lastSeen > FINGERPRINT_EXPIRE_MS
            !expired // 未过期则视为重复
        } else {
            false
        }
    }
    
    // ==================== 脱敏处理 ====================
    
    /**
     * 正则脱敏敏感信息
     */
    private fun sanitizeSensitiveInfo(text: String): String {
        var result = text
        
        // 脱敏手机号（11位，1开头）
        result = result.replace(
            Regex("(1[3-9]\\d)\\d{4}(\\d{4})"),
            "$1****$2"
        )
        
        // 脱敏银行卡号（16-19位）
        result = result.replace(
            Regex("(\\d{4})\\d{8,13}(\\d{4})"),
            "$1************$2"
        )
        
        // 脱敏身份证号（18位）
        result = result.replace(
            Regex("(\\d{6})\\d{8}(\\d{4})"),
            "$1********$2"
        )
        
        return result
    }
    
    // ==================== 高危词检测 ====================
    
    /**
     * 检测是否包含高危词
     */
    private fun containsHighRiskKeyword(text: String): Boolean {
        return HIGH_RISK_KEYWORDS.any { keyword ->
            text.contains(keyword, ignoreCase = true)
        }
    }
    
    // ==================== API 触发与防抖 ====================
    
    /**
     * 触发 API 分析（带防抖）
     */
    private fun triggerApiAnalysis() {
        // 取消之前的防抖任务
        apiDebounceJob?.cancel()
        
        // 创建新的防抖任务
        apiDebounceJob = coroutineScope.launch {
            delay(API_DEBOUNCE_MS)
            
            // 防抖结束后执行请求
            performApiRequest()
        }
    }
    
    /**
     * 执行 API 请求
     */
    private suspend fun performApiRequest() {
        try {
            val request = buildAnalyzeRequest()
            
            val response = apiService.analyze(request)
            
            if (response.isSuccess && response.getOrNull()?.is_true == true) {
                // 触发警告弹窗
                val reason = response.getOrNull()?.reason ?: "检测到可疑内容"
                alertManager.showAlert(reason)
            }
            
        } catch (e: Exception) {
            // 异常隔离：API 失败不影响核心功能
            e.printStackTrace()
        }
    }
    
    /**
     * 构建 API 请求
     */
    private fun buildAnalyzeRequest(): AnalyzeRequest {
        // 获取当前队列的快照（已脱敏）
        val messages = contextQueue.map { it.sanitizedText }
        
        return AnalyzeRequest(
            device_id = getDeviceId(),
            app_package = getCurrentAppPackage(),
            context_messages = messages,
            user_profile = getUserProfile()
        )
    }
    
    // ==================== 工具方法 ====================
    
    private fun getDeviceId(): String {
        // 使用 Android ID 的哈希值（隐私保护）
        return try {
            val androidId = android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ANDROID_ID
            )
            calculateFingerprint(androidId).take(16)
        } catch (e: Exception) {
            "unknown"
        }
    }
    
    private fun getCurrentAppPackage(): String {
        // 获取当前前台应用包名（需 UsageStats 权限）
        return try {
            val usageStatsManager = context.getSystemService(Context.USAGE_STATS_SERVICE)
                as? android.app.usage.UsageStatsManager
            val endTime = System.currentTimeMillis()
            val startTime = endTime - 10000 // 10秒内
            val stats = usageStatsManager?.queryUsageStats(
                android.app.usage.UsageStatsManager.INTERVAL_DAILY,
                startTime,
                endTime
            )
            stats?.maxByOrNull { it.lastTimeUsed }?.packageName ?: "unknown"
        } catch (e: Exception) {
            "unknown"
        }
    }
    
    private fun getUserProfile(): String {
        // 从本地配置读取用户画像
        val prefs = context.getSharedPreferences("antifraud_settings", Context.MODE_PRIVATE)
        return prefs.getString("user_profile", "") ?: ""
    }
    
    /**
     * 获取当前上下文队列（调试用）
     */
    suspend fun getCurrentContext(): List<String> = coreMutex.withLock {
        contextQueue.map { it.sanitizedText }
    }
}
