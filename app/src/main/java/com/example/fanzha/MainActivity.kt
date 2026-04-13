package com.example.fanzha

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.example.fanzha.coordinator.AnalysisRequest
import com.example.fanzha.coordinator.AlertWindowManager
import com.example.fanzha.coordinator.ContextCoordinator
import com.example.fanzha.databinding.ActivityMainBinding
import com.example.fanzha.network.RetrofitClient
import com.example.fanzha.stt.LocalSttManager
import com.example.fanzha.utils.ActivityTracker
import com.example.fanzha.utils.FloatingScanButton
import com.example.fanzha.utils.ScreenshotUtils
import kotlinx.coroutines.*
import java.util.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding

    /** 协程作用域 */
    private val mainScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main
    )

    /** STT 管理器 */
    private val sttManager by lazy {
        LocalSttManager.getInstance(this, mainScope)
    }

    /** ContextCoordinator */
    private val contextCoordinator by lazy {
        ContextCoordinator.getInstance(
            this,
            sttManager,
            RetrofitClient.getInstance(this).apiService
        )
    }

    /** 悬浮扫描按钮 */
    private var floatingScanButton: FloatingScanButton? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 注册 Activity 跟踪器（用于后台截图获取当前 Activity）
        application.registerActivityLifecycleCallbacks(ActivityTracker)

        // 初始化截图工具
        ScreenshotUtils.initMediaProjectionManager(this)

        // 启动前台服务，提升进程优先级
        startAntiFraudForegroundService()

        // 检查设备类型，引导小米用户开启自启动
        checkDeviceAndRequestPermissions()

        // 初始化界面
        initUI()

        // 启动状态监听（实时刷新权限图标颜色）
        startStatusMonitoring()
    }

    /**
     * 启动防诈骗前台服务
     */
    private fun startAntiFraudForegroundService() {
        val intent = Intent(this, com.example.fanzha.service.AntiFraudForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    /**
     * 检查设备类型，引导小米用户开启自启动
     */
    private fun checkDeviceAndRequestPermissions() {
        if (Build.MANUFACTURER.lowercase() == "xiaomi") {
            // 可以在这里添加提示，引导用户开启自启动
            // 例如显示一个对话框，提示用户开启自启动权限
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // 处理媒体投影（截屏）请求结果
        ScreenshotUtils.onActivityResult(requestCode, resultCode, data)
    }

    private fun initUI() {
        // 无障碍服务状态（顶部大按钮）
        binding.btnEnableAccessibility.setOnClickListener {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            startActivity(intent)
        }

        // 语音监控开关
        binding.voiceMonitorSwitch.setOnCheckedChangeListener { _, isChecked ->
            handleVoiceMonitorToggle(isChecked)
        }

        // 用户画像下拉菜单配置
        val profiles = arrayOf("学生", "职场人", "老人", "其他")
        val adapter = android.widget.ArrayAdapter<String>(
            this,
            android.R.layout.simple_dropdown_item_1line,
            profiles
        )
        binding.userProfileAutoComplete.setAdapter(adapter)
        
        // 核心修复：设置点击监听，确保下拉菜单可以弹出
        binding.userProfileAutoComplete.setOnClickListener {
            binding.userProfileAutoComplete.showDropDown()
        }

        // 用户画像选择监听
        binding.userProfileAutoComplete.setOnItemClickListener {
                _, _, position, _ ->
            val selectedProfile = profiles[position]
            contextCoordinator.saveUserProfile(selectedProfile)
            Toast.makeText(this, "用户画像已设置为: $selectedProfile", Toast.LENGTH_SHORT).show()
        }

        // 测试服务器连通性 (Health Check)
        binding.btnTestConnectivity.setOnClickListener {
            testConnectivity()
        }

        // 测试发送多模态数据（文本+截图）到服务器
        binding.btnSendTestData.setOnClickListener {
            sendTestData()
        }

        // 测试弹窗功能
        binding.btnTestAlert.setOnClickListener {
            // 检查悬浮窗权限
            if (!checkOverlayPermission()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                    startActivity(intent)
                }
                Toast.makeText(this, "请先开启悬浮窗权限", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AlertWindowManager.getInstance(this).showAlert("这是一次暴力弹窗测试！")
        }

        // 悬浮窗扫描按钮开关
        binding.btnToggleFloatingButton.setOnClickListener {
            toggleFloatingScanButton()
        }

        // --- 权限列表点击跳转与检查逻辑 ---

        binding.layoutRecordPermission.setOnClickListener {
            if (!checkRecordPermission()) requestRecordPermission()
            else Toast.makeText(this, "录音权限已开启", Toast.LENGTH_SHORT).show()
        }

        binding.layoutOverlayPermission.setOnClickListener {
            if (!checkOverlayPermission()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                    startActivity(intent)
                }
            } else Toast.makeText(this, "悬浮窗权限已开启", Toast.LENGTH_SHORT).show()
        }

        // 核心修复点：点击跳转并申请存储权限
        binding.layoutStoragePermission.setOnClickListener {
            if (!checkStoragePermission()) {
                ScreenshotUtils.requestStoragePermission(this)
            } else {
                Toast.makeText(this, "存储权限已开启", Toast.LENGTH_SHORT).show()
            }
        }

        binding.layoutAccessibilityPermission.setOnClickListener {
            if (!checkAccessibilityServiceEnabled()) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } else Toast.makeText(this, "无障碍服务已开启", Toast.LENGTH_SHORT).show()
        }

        // 初始化所有权限的视觉状态
        updatePermissionStatus()
    }

    /**
     * 切换悬浮扫描按钮的显示/隐藏
     */
    private fun toggleFloatingScanButton() {
        if (floatingScanButton == null) {
            if (checkOverlayPermission()) {
                floatingScanButton = FloatingScanButton(this)
                floatingScanButton?.show()
                binding.btnToggleFloatingButton.text = "关闭悬浮扫描按钮"
                Toast.makeText(this, "悬浮扫描按钮已开启", Toast.LENGTH_SHORT).show()
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                    startActivity(intent)
                }
                Toast.makeText(this, "请先开启悬浮窗权限", Toast.LENGTH_SHORT).show()
            }
        } else {
            floatingScanButton?.hide()
            floatingScanButton = null
            binding.btnToggleFloatingButton.text = "开启悬浮扫描按钮"
            Toast.makeText(this, "悬浮扫描按钮已关闭", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleVoiceMonitorToggle(isEnabled: Boolean) {
        mainScope.launch {
            try {
                if (isEnabled) {
                    if (!checkRecordPermission()) {
                        requestRecordPermission()
                        binding.voiceMonitorSwitch.isChecked = false
                        return@launch
                    }
                    binding.voiceMonitorSwitch.isEnabled = false
                    Toast.makeText(this@MainActivity, "正在初始化语音引擎...", Toast.LENGTH_SHORT).show()
                    sttManager.initialize()
                    sttManager.startListening()
                    Toast.makeText(this@MainActivity, "语音监控已开启", Toast.LENGTH_SHORT).show()
                } else {
                    sttManager.stopListening()
                    Toast.makeText(this@MainActivity, "语音监控已关闭", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                binding.voiceMonitorSwitch.isChecked = false
            } finally {
                binding.voiceMonitorSwitch.isEnabled = true
            }
        }
    }

    private fun testConnectivity() {
        mainScope.launch {
            try {
                binding.btnTestConnectivity.isEnabled = false
                val response = withContext(Dispatchers.IO) {
                    RetrofitClient.getInstance(this@MainActivity).healthService.healthCheck()
                }
                Toast.makeText(this@MainActivity, "服务器连接正常: ${response.status}", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "连接失败: ${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                binding.btnTestConnectivity.isEnabled = true
            }
        }
    }

    private fun sendTestData() {
        mainScope.launch {
            try {
                binding.btnSendTestData.isEnabled = false
                Toast.makeText(this@MainActivity, "正在准备测试数据...", Toast.LENGTH_SHORT).show()

                // 1. 检查存储权限
                if (!checkStoragePermission()) {
                    ScreenshotUtils.requestStoragePermission(this@MainActivity)
                    Toast.makeText(this@MainActivity, "请先授予存储权限", Toast.LENGTH_SHORT).show()
                    return@launch
                }

                // 2. 截取当前屏幕
                val bitmap = ScreenshotUtils.captureActivityScreen(this@MainActivity)
                if (bitmap == null) {
                    Toast.makeText(this@MainActivity, "截图失败", Toast.LENGTH_SHORT).show()
                    return@launch
                }

                // 3. 保存截图到文件
                val imageFile = ScreenshotUtils.saveScreenshotToFile(bitmap, this@MainActivity)
                if (imageFile == null) {
                    Toast.makeText(this@MainActivity, "保存截图失败", Toast.LENGTH_SHORT).show()
                    return@launch
                }

                // 4. 构建测试数据
                val testMessages = listOf(
                    "[模拟提取]：您的账户存在异常，需要立即转账到安全账户",
                    "[语音转录]：请提供您的银行卡号和验证码"
                )

                val request = AnalysisRequest(
                    deviceId = UUID.randomUUID().toString(),
                    appPackage = packageName,
                    appName = "反诈卫士测试版",
                    permissions = listOf("RECORD_AUDIO", "ACCESSIBILITY", "SYSTEM_ALERT_WINDOW"),
                    networkConnections = emptyList(),
                    suspiciousBehavior = listOf("模拟提取敏感词"),
                    contextMessages = testMessages,
                    userProfile = "测试用户"
                )

                // 5. 发送文本分析请求 (Agent 1 & 2)
                val textResponse = withContext(Dispatchers.IO) {
                    RetrofitClient.getInstance(this@MainActivity).apiService.analyze(request)
                }

                // 6. 发送截图分析请求 (Agent 3 - 视觉专家)
                val requestBody = imageFile.asRequestBody("image/jpeg".toMediaTypeOrNull())
                val filePart = MultipartBody.Part.createFormData("file", imageFile.name, requestBody)
                val userProfileBody = "测试用户".toRequestBody("text/plain".toMediaTypeOrNull())

                val imageResponse = withContext(Dispatchers.IO) {
                    RetrofitClient.getInstance(this@MainActivity).apiService.analyzeImage(
                        file = filePart,
                        userProfile = userProfileBody
                    )
                }

                // 7. 核心修复：在这里引爆弹窗！
                runOnUiThread {
                    // 如果文本分析是 high
                    if (textResponse.riskLevel == "high") {
                        // 调用我们之前准备好的悬浮窗管理类
                        AlertWindowManager.getInstance(this@MainActivity).showAlert(
                            reason = textResponse.explanation // 使用后端给出的那段精辟分析
                        )
                        Toast.makeText(this@MainActivity, "⚠️ 发现高危诈骗，弹窗已触发！", Toast.LENGTH_SHORT).show()
                    } else {
                        // 如果只是低风险，那就只展示一个普通的对话框或 Toast
                        Toast.makeText(this@MainActivity, "研判通过：${textResponse.riskLevel}", Toast.LENGTH_SHORT).show()
                    }
                }

            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "发送失败: ${e.message}", Toast.LENGTH_SHORT).show()
                e.printStackTrace()
            } finally {
                binding.btnSendTestData.isEnabled = true
            }
        }
    }

    // --- 权限检查辅助函数区域 ---

    private fun checkRecordPermission() = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestRecordPermission() = ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 1001)

    private fun checkOverlayPermission() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(this) else true

    /**
     * 核心修复：定义存储权限检查函数，转发给 Utils
     */
    private fun checkStoragePermission() = ScreenshotUtils.checkStoragePermission(this)

    /**
     * 检查反诈无障碍服务是否真正运行中
     */
    private fun checkAccessibilityServiceEnabled(): Boolean {
        val expected = ComponentName(this, "com.example.fanzha.service.AntiFraudAccessibilityService")
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_GENERIC)

        for (service in enabledServices) {
            val enabled = ComponentName.unflattenFromString(service.id)
            if (enabled == expected) return true
        }
        return false
    }

    /**
     * 更新权限界面的 UI 状态（颜色反馈）
     */
    private fun updatePermissionStatus() {
        val isAccEnabled = checkAccessibilityServiceEnabled()
        val primaryColor = ContextCompat.getColor(this, R.color.m3_sys_color_primary)
        val errorColor = ContextCompat.getColor(this, R.color.m3_sys_color_error)

        // 更新顶部无障碍状态卡片
        if (isAccEnabled) {
            binding.accessibilityStatus.text = "已开启"
            binding.accessibilityDesc.text = "防诈骗引擎正在实时运行中"
            binding.statusIndicator.setBackgroundColor(primaryColor)
            binding.btnEnableAccessibility.text = "已开启"
            binding.btnEnableAccessibility.isEnabled = false
        } else {
            binding.accessibilityStatus.text = "未开启"
            binding.accessibilityDesc.text = "请点击开启以启用防诈监控"
            binding.statusIndicator.setBackgroundColor(errorColor)
            binding.btnEnableAccessibility.text = "立即开启"
            binding.btnEnableAccessibility.isEnabled = true
        }

        // 下方权限列表图标颜色实时反馈
        binding.permissionRecordStatus.setColorFilter(if (checkRecordPermission()) primaryColor else errorColor)
        binding.permissionOverlayStatus.setColorFilter(if (checkOverlayPermission()) primaryColor else errorColor)
        binding.permissionStorageStatus.setColorFilter(if (checkStoragePermission()) primaryColor else errorColor)
        binding.permissionAccessibilityStatus.setColorFilter(if (isAccEnabled) primaryColor else errorColor)
    }

    private fun startStatusMonitoring() {
        mainScope.launch {
            while (isActive) {
                updatePermissionStatus()
                delay(3000) // 每 3 秒自动刷新一次状态
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // 隐藏悬浮扫描按钮
        floatingScanButton?.hide()
        mainScope.launch {
            try {
                sttManager.release()
                contextCoordinator.release()
            } finally { cancel() }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
            // 主动清理不必要的缓存，例如图片缓存或 LruCache
            contextCoordinator.clearFingerprintCache()
            System.gc()
        }
    }
}
