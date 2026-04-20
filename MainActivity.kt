package com.example.fanzha

import com.example.fanzha.model.EmergencyContact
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

    private val mainScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main
    )

    private val sttManager by lazy {
        LocalSttManager.getInstance(this, mainScope)
    }

    private val contextCoordinator by lazy {
        ContextCoordinator.getInstance(
            this,
            sttManager,
            RetrofitClient.getInstance(this).apiService
        )
    }

    private var floatingScanButton: FloatingScanButton? = null
    var currentLoginPhone: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        currentLoginPhone = intent.getStringExtra("USER_PHONE") ?: ""

        application.registerActivityLifecycleCallbacks(ActivityTracker)
        ScreenshotUtils.initMediaProjectionManager(this)
        startAntiFraudForegroundService()
        checkDeviceAndRequestPermissions()
        initUI()
        startStatusMonitoring()
    }

    private fun startAntiFraudForegroundService() {
        val intent = Intent(this, com.example.fanzha.service.AntiFraudForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun checkDeviceAndRequestPermissions() {
        if (Build.MANUFACTURER.lowercase() == "xiaomi") {
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        ScreenshotUtils.onActivityResult(requestCode, resultCode, data)
    }

    private fun initUI() {
        binding.btnEnableAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.voiceMonitorSwitch.setOnCheckedChangeListener { _, isChecked ->
            handleVoiceMonitorToggle(isChecked)
        }

        val profiles = arrayOf("学生", "职场人", "老人", "其他")
        val adapter = android.widget.ArrayAdapter<String>(this, android.R.layout.simple_dropdown_1line, profiles)
        binding.userProfileAutoComplete.setAdapter(adapter)
        binding.userProfileAutoComplete.setOnClickListener {
            binding.userProfileAutoComplete.showDropDown()
        }
        binding.userProfileAutoComplete.setOnItemClickListener { _, _, position, _ ->
            val selectedProfile = profiles[position]
            contextCoordinator.saveUserProfile(selectedProfile)
            Toast.makeText(this, "用户画像已设置为: $selectedProfile", Toast.LENGTH_SHORT).show()
        }

        binding.btnTestConnectivity.setOnClickListener { testConnectivity() }
        binding.btnSendTestData.setOnClickListener { sendTestData() }
        binding.btnTestAlert.setOnClickListener {
            if (!checkOverlayPermission()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
                Toast.makeText(this, "请先开启悬浮窗权限", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AlertWindowManager.getInstance(this).showAlert("这是一次暴力弹窗测试！")
        }

        binding.btnToggleFloatingButton.setOnClickListener { toggleFloatingScanButton() }

        binding.layoutRecordPermission.setOnClickListener {
            if (!checkRecordPermission()) requestRecordPermission() else Toast.makeText(this, "录音权限已开启", Toast.LENGTH_SHORT).show()
        }
        binding.layoutOverlayPermission.setOnClickListener {
            if (!checkOverlayPermission()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
            } else Toast.makeText(this, "悬浮窗权限已开启", Toast.LENGTH_SHORT).show()
        }
        binding.layoutStoragePermission.setOnClickListener {
            if (!checkStoragePermission()) ScreenshotUtils.requestStoragePermission(this) else Toast.makeText(this, "存储权限已开启", Toast.LENGTH_SHORT).show()
        }
        binding.layoutAccessibilityPermission.setOnClickListener {
            if (!checkAccessibilityServiceEnabled()) startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) else Toast.makeText(this, "无障碍服务已开启", Toast.LENGTH_SHORT).show()
        }

        binding.btnDeepMemory.setOnClickListener {
            val intent = Intent(this, LoginActivity::class.java)
            startActivity(intent)
        }

        binding.btnSecurityReport.setOnClickListener {
            if (currentLoginPhone.isEmpty()) {
                Toast.makeText(this, "请先登录开启深度记忆", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            getSecurityReport()
        }

        updatePermissionStatus()

        loadEmergencyContactFromLocal()

        binding.emergencyNameInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) validateAndSaveEmergencyContact()
        }
        binding.emergencyPhoneInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) validateAndSaveEmergencyContact()
        }
        binding.emergencyEmailInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) validateAndSaveEmergencyContact()
        }
    }

    private fun loadEmergencyContactFromLocal() {
        val sp = getSharedPreferences("emergency_contact", MODE_PRIVATE)
        val name = sp.getString("name", "") ?: ""
        val phone = sp.getString("phone", "") ?: ""
        val email = sp.getString("email", "") ?: ""

        binding.emergencyNameInput.setText(name)
        binding.emergencyPhoneInput.setText(phone)
        binding.emergencyEmailInput.setText(email)
    }

    private fun validateAndSaveEmergencyContact(): Boolean {
        val name = binding.emergencyNameInput.text.toString().trim()
        val phone = binding.emergencyPhoneInput.text.toString().trim()
        val email = binding.emergencyEmailInput.text.toString().trim()

        binding.emergencyNameLayout.error = null
        binding.emergencyPhoneLayout.error = null
        binding.emergencyEmailLayout.error = null

        when {
            name.isEmpty() -> {
                binding.emergencyNameLayout.error = "请输入联系人姓名"
                return false
            }
            phone.isEmpty() -> {
                binding.emergencyPhoneLayout.error = "请输入联系人手机号"
                return false
            }
            !phone.matches(Regex("^1[3-9]\\d{9}$")) -> {
                binding.emergencyPhoneLayout.error = "手机号格式不正确"
                return false
            }
            email.isEmpty() -> {
                binding.emergencyEmailLayout.error = "请输入联系人邮箱"
                return false
            }
            !android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches() -> {
                binding.emergencyEmailLayout.error = "邮箱格式不正确"
                return false
            }
        }

        getSharedPreferences("emergency_contact", MODE_PRIVATE)
            .edit()
            .putString("name", name)
            .putString("phone", phone)
            .putString("email", email)
            .apply()

        // 【关键】把紧急联系人对象设置给 coordinator
        val contact = EmergencyContact(name, phone, email)
        contextCoordinator.setEmergencyContact(contact)

        return true
    }

    private fun checkEmergencyContactRequired(): Boolean {
        val valid = validateAndSaveEmergencyContact()
        if (!valid) {
            Toast.makeText(this, "请完善紧急联系人信息（必填）", Toast.LENGTH_SHORT).show()
        }
        return valid
    }

    private fun handleVoiceMonitorToggle(isEnabled: Boolean) {
        if (isEnabled) {
            if (!checkEmergencyContactRequired()) {
                binding.voiceMonitorSwitch.isChecked = false
                return
            }
        }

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

    private fun getSecurityReport() {
        mainScope.launch {
            try {
                val response = withContext(Dispatchers.IO) {
                    RetrofitClient.getInstance(this@MainActivity).apiService.getSecurityReport(currentLoginPhone)
                }
                runOnUiThread {
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle("安全报告")
                        .setMessage("${response["content"]}\n\n安全建议：${response["safe_tips"]}")
                        .setPositiveButton("确定", null)
                        .show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "获取报告失败：${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun toggleFloatingScanButton() {
        if (floatingScanButton == null) {
            if (checkOverlayPermission()) {
                floatingScanButton = FloatingScanButton(this)
                floatingScanButton?.show()
                binding.btnToggleFloatingButton.text = "关闭悬浮扫描按钮"
                Toast.makeText(this, "悬浮扫描按钮已开启", Toast.LENGTH_SHORT).show()
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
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
        if (!checkEmergencyContactRequired()) return

        mainScope.launch {
            try {
                binding.btnSendTestData.isEnabled = false
                Toast.makeText(this@MainActivity, "正在准备测试数据...", Toast.LENGTH_SHORT).show()

                if (!checkStoragePermission()) {
                    ScreenshotUtils.requestStoragePermission(this@MainActivity)
                    Toast.makeText(this@MainActivity, "请先授予存储权限", Toast.LENGTH_SHORT).show()
                    return@launch
                }

                val bitmap = ScreenshotUtils.captureActivityScreen(this@MainActivity)
                if (bitmap == null) {
                    Toast.makeText(this@MainActivity, "截图失败", Toast.LENGTH_SHORT).show()
                    return@launch
                }

                val imageFile = ScreenshotUtils.saveScreenshotToFile(bitmap, this@MainActivity)
                if (imageFile == null) {
                    Toast.makeText(this@MainActivity, "保存截图失败", Toast.LENGTH_SHORT).show()
                    return@launch
                }

                val testMessages = listOf(
                    "[模拟提取]：您的账户存在异常，需要立即转账到安全账户",
                    "[语音转录]：请提供您的银行卡号和验证码"
                )

                val sp = getSharedPreferences("emergency_contact", MODE_PRIVATE)
                val emergencyContact = EmergencyContact(
                    name = sp.getString("name", "") ?: "",
                    phone = sp.getString("phone", "") ?: "",
                    email = sp.getString("email", "") ?: ""
                )

                val request = AnalysisRequest(
                    deviceId = UUID.randomUUID().toString(),
                    appPackage = packageName,
                    appName = "反诈卫士测试版",
                    permissions = listOf("RECORD_AUDIO", "ACCESSIBILITY", "SYSTEM_ALERT_WINDOW"),
                    networkConnections = emptyList(),
                    suspiciousBehavior = listOf("模拟提取敏感词"),
                    contextMessages = testMessages,
                    userProfile = binding.userProfileAutoComplete.text.toString().trim(),
                    emergency_contact = emergencyContact
                )

                val textResponse = withContext(Dispatchers.IO) {
                    RetrofitClient.getInstance(this@MainActivity).apiService.analyze(request)
                }

                val requestBody = imageFile.asRequestBody("image/jpeg".toMediaTypeOrNull())
                val filePart = MultipartBody.Part.createFormData("file", imageFile.name, requestBody)
                val userProfileBody = request.userProfile.toRequestBody("text/plain".toMediaTypeOrNull())

                val imageResponse = withContext(Dispatchers.IO) {
                    RetrofitClient.getInstance(this@MainActivity).apiService.analyzeImage(filePart, userProfileBody)
                }

                runOnUiThread {
                    if (textResponse.riskLevel == "high") {
                        AlertWindowManager.getInstance(this@MainActivity).showAlert(reason = textResponse.explanation)
                        Toast.makeText(this@MainActivity, "⚠️ 发现高危诈骗，弹窗已触发！", Toast.LENGTH_SHORT).show()
                    } else {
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

    private fun checkRecordPermission() = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun requestRecordPermission() = ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 1001)
    private fun checkOverlayPermission() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(this) else true
    private fun checkStoragePermission() = ScreenshotUtils.checkStoragePermission(this)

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

    private fun updatePermissionStatus() {
        val isAccEnabled = checkAccessibilityServiceEnabled()
        val primaryColor = ContextCompat.getColor(this, R.color.m3_sys_color_primary)
        val errorColor = ContextCompat.getColor(this, R.color.m3_sys_color_error)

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

        binding.permissionRecordStatus.setColorFilter(if (checkRecordPermission()) primaryColor else errorColor)
        binding.permissionOverlayStatus.setColorFilter(if (checkOverlayPermission()) primaryColor else errorColor)
        binding.permissionStorageStatus.setColorFilter(if (checkStoragePermission()) primaryColor else errorColor)
        binding.permissionAccessibilityStatus.setColorFilter(if (isAccEnabled) primaryColor else errorColor)
    }

    private fun startStatusMonitoring() {
        mainScope.launch {
            while (isActive) {
                updatePermissionStatus()
                delay(3000)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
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
            contextCoordinator.clearFingerprintCache()
            System.gc()
        }
    }
}