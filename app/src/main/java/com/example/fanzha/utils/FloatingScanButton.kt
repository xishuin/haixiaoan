package com.example.fanzha.utils

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.Toast
import com.example.fanzha.R
import com.example.fanzha.coordinator.ContextCoordinator
import com.example.fanzha.network.RetrofitClient
import com.example.fanzha.service.AntiFraudAccessibilityService
// 核心修复点：加上 .Companion
import com.example.fanzha.service.AntiFraudAccessibilityService.Companion.ScreenshotCallback
import com.example.fanzha.utils.ScreenshotUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 悬浮扫描按钮
 * 功能：
 * 1. 可拖动
 * 2. 点击时自动截图并发送数据到服务器
 * 3. 基于无障碍服务的静默截图（Android 11+）
 */
class FloatingScanButton(private val context: Context) {

    companion object {
        private const val TAG = "FloatingScanButton"
    }

    /** 窗口管理器 */
    private val windowManager: WindowManager by lazy {
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    /** 悬浮窗布局参数 */
    private val windowParams: WindowManager.LayoutParams by lazy {
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 100
            y = 300
        }
    }

    /** 悬浮窗视图 */
    private val floatingView: View by lazy {
        LayoutInflater.from(context).inflate(R.layout.layout_floating_button, null)
    }

    /** 扫描按钮 */
    private val scanButton: ImageView by lazy {
        floatingView.findViewById(R.id.btnScan)
    }

    /** 触摸状态 */
    private var isDragging = false
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0
    private var lastY = 0

    /** 显示悬浮窗 */
    fun show() {
        try {
            // 检查悬浮窗权限
            if (!checkOverlayPermission()) {
                Toast.makeText(context, "请开启悬浮窗权限", Toast.LENGTH_SHORT).show()
                return
            }

            // 设置触摸监听
            setupTouchListener()

            // 设置点击监听
            setupClickListener()

            // 添加到窗口
            windowManager.addView(floatingView, windowParams)

        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(context, "无法显示悬浮窗: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** 隐藏悬浮窗 */
    fun hide() {
        try {
            if (floatingView.parent != null) {
                windowManager.removeView(floatingView)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /** 设置触摸监听（实现拖动功能） */
    private fun setupTouchListener() {
        floatingView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    isDragging = false
                    downX = event.rawX
                    downY = event.rawY
                    lastX = windowParams.x
                    lastY = windowParams.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()

                    // 移动超过一定距离才认为是拖动
                    if (Math.abs(dx) > 10 || Math.abs(dy) > 10) {
                        isDragging = true
                        windowParams.x = lastX + dx
                        windowParams.y = lastY + dy
                        windowManager.updateViewLayout(floatingView, windowParams)
                    }
                }
            }
            // 拖动时不触发点击
            !isDragging
        }
    }

    /** 设置点击监听 */
    private fun setupClickListener() {
        scanButton.setOnClickListener {
            performScan()
        }
    }

    /** 执行扫描操作 */
    private fun performScan() {
        try {
            Toast.makeText(context, "正在扫描...", Toast.LENGTH_SHORT).show()

            // 检查无障碍服务是否运行
            val accessibilityService = AntiFraudAccessibilityService.getInstance()
            if (accessibilityService == null) {
                Toast.makeText(context, "请先开启无障碍服务", Toast.LENGTH_SHORT).show()
                return
            }

            // 执行截图
            accessibilityService.takeScreenshot(object : ScreenshotCallback {
                override fun onScreenshotSuccess(bitmap: android.graphics.Bitmap) {
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            // 保存截图 (请确保传入参数顺序与你的 ScreenshotUtils 定义一致)
                            val screenshotFile = ScreenshotUtils.saveScreenshotToFile(bitmap, context)
                            if (screenshotFile == null) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "保存截图失败", Toast.LENGTH_SHORT).show()
                                }
                                return@launch
                            }

                            // 发送数据到服务器
                            sendDataToServer(screenshotFile)

                        } catch (e: Exception) {
                            e.printStackTrace()
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "处理截图失败: ${e.message}", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }

                override fun onScreenshotFailed(error: String) {
                    Toast.makeText(context, "截图失败: $error", Toast.LENGTH_SHORT).show()
                }
            })

        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(context, "扫描失败: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** 发送数据到服务器 */
    private suspend fun sendDataToServer(screenshotFile: File) {
        try {
            // 注意：确保这里的 getInstance 参数是对的
            val coordinator = ContextCoordinator.getInstance(
                context = context,
                sttManager = null, // 如果拿不到可以传 null，或者通过全局管理类获取
                apiService = RetrofitClient.getInstance(context).apiService
            )
            
            withContext(Dispatchers.Main) {
                Toast.makeText(context, "扫描完成，正在分析...", Toast.LENGTH_SHORT).show()
            }

            // 核心修复：把文件传进去！
            coordinator.performImageAnalysis(screenshotFile)
            
            withContext(Dispatchers.Main) {
                Toast.makeText(context, "分析完成！", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            withContext(Dispatchers.Main) {
                Toast.makeText(context, "发送数据失败: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 检查悬浮窗权限 */
    private fun checkOverlayPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            android.provider.Settings.canDrawOverlays(context)
        } else {
            true
        }
    }
}
