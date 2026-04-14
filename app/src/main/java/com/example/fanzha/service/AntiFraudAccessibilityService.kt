package com.example.fanzha.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.debounce

/**
 * 反诈骗无障碍服务
 * * 核心设计：
 * 1. 事件过滤：全局抓取，文本总长度 >= 5
 * 2. 防抖控制：Flow debounce(500ms) 防止事件风暴
 * 3. 异常隔离：所有操作 try-catch，崩溃不扩散
 * 4. 内存安全：弱引用节点，及时回收
 */
class AntiFraudAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "AntiFraudAccessibility"

        /** 最小文本长度 */
        private const val MIN_TEXT_LENGTH = 5

        /** 防抖时间（毫秒） */
        private const val DEBOUNCE_MS = 500L

        /** 全局共享流（供 ContextCoordinator 订阅） */
        private val _textFlow = MutableSharedFlow<String>(
            extraBufferCapacity = 50,
            onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
        )
        val textFlow: SharedFlow<String> = _textFlow

        /** 服务运行状态 */
        @Volatile
        var isServiceRunning = false
            private set

        /** 全局单例 */
        @Volatile
        private var instance: AntiFraudAccessibilityService? = null

        /** 获取服务实例 */
        fun getInstance(): AntiFraudAccessibilityService? = instance

        /** 截图回调接口 */
        interface ScreenshotCallback {
            fun onScreenshotSuccess(bitmap: Bitmap)
            fun onScreenshotFailed(error: String)
        }
    }

    /** 协程作用域（SupervisorJob 保证子协程异常隔离） */
    private val serviceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e ->
            // 异常隔离：记录但不扩散
            e.printStackTrace()
        }
    )

    /** 原始事件流（用于防抖） */
    private val rawEventFlow = MutableSharedFlow<AccessibilityEvent>(
        extraBufferCapacity = 100,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )

    /** 防抖处理 Job */
    private var debounceJob: Job? = null

    // ==================== 生命周期 ====================

    override fun onServiceConnected() {
        super.onServiceConnected()
        isServiceRunning = true
        instance = this

        // 启动防抖处理流
        startDebounceProcessing()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 异常隔离：所有事件处理包裹 try-catch
        try {
            event ?: return

            // 核心修复：不仅监听内容变化，还要监听"窗口状态变化"（也就是切换 App 或弹窗）
            val type = event.eventType
            if (type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                return
            }

            // 发射到原始流（后续防抖处理）
            rawEventFlow.tryEmit(event)

        } catch (e: Exception) {
            // 异常隔离：不扩散到系统
            e.printStackTrace()
        }
    }

    override fun onInterrupt() {
        // 服务被中断时的清理
    }

    override fun onDestroy() {
        super.onDestroy()
        isServiceRunning = false
        instance = null
        debounceJob?.cancel()
        serviceScope.cancel()
    }

    // ==================== 防抖处理核心 ====================

    /**
     * 启动防抖处理流
     * 使用 Flow debounce(500ms) 避免滑动列表时的事件风暴
     */
    private fun startDebounceProcessing() {
        debounceJob = serviceScope.launch {
            rawEventFlow
                .debounce(DEBOUNCE_MS) // 500ms 防抖
                .collect { event ->
                    processEvent(event)
                }
        }
    }

    /**
     * 处理单个事件（在防抖后执行）
     */
    private suspend fun processEvent(event: AccessibilityEvent) {
        try {
            // 核心修复：放弃 rootInActiveWindow！直接获取屏幕上像千层饼一样的所有窗口
            val windowList = this.windows
            val screenTextList = mutableListOf<String>()
            
            for (window in windowList) {
                // 遍历每一个窗口的根节点
                val rootNode = window.root ?: continue
                rootNode.use {
                    extractTextFromNode(it, screenTextList)
                }
            }
            
            val fullScreenText = screenTextList.joinToString(separator = " ")
            
            if (fullScreenText.length >= MIN_TEXT_LENGTH) {
                val prefixedText = "[屏幕提取]：$fullScreenText"
                _textFlow.tryEmit(prefixedText)
            }
            
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
    
    // ==================== 新增：供外部（比如悬浮窗）主动调用的文字抓取 ====================
    
    /**
     * 瞬间抓取当前屏幕上所有的文字（穿透所有悬浮窗）
     * 可以在悬浮窗点击截屏的同时，调用这个方法拿到文本
     */
    fun extractAllScreenText(): String {
        val screenTextList = mutableListOf<String>()
        try {
            val windowList = this.windows
            for (window in windowList) {
                val rootNode = window.root ?: continue
                rootNode.use {
                    extractTextFromNode(it, screenTextList)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return screenTextList.joinToString(separator = " ")
    }

    /**
     * 递归遍历节点树，提取所有可见的文本
     */
    private fun extractTextFromNode(node: AccessibilityNodeInfo, textList: MutableList<String>) {
        try {
            // 核心修复 2：不再判断 ClassName！只要有 text 或 contentDescription 就抓！
            val text = node.text?.toString()?.trim()
            val desc = node.contentDescription?.toString()?.trim()

            // 优先抓取 text，如果 text 为空再看有没有 contentDescription (常用于图标/按钮的描述)
            if (!text.isNullOrEmpty()) {
                textList.add(text)
            } else if (!desc.isNullOrEmpty()) {
                textList.add(desc)
            }

            // 继续遍历子节点
            val childCount = node.childCount
            for (i in 0 until childCount) {
                val child = node.getChild(i) ?: continue
                child.use {
                    extractTextFromNode(it, textList)
                }
            }

        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // ==================== 扩展：截图功能 ====================

    /**
     * 执行屏幕截图（Android 11+ 无障碍服务截图）
     */
    fun takeScreenshot(callback: ScreenshotCallback) {
        try {
            // 检查 API 版本
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // 使用无障碍服务的截图功能
                takeScreenshotInternal(callback)
            } else {
                callback.onScreenshotFailed("需要 Android 11 或更高版本")
            }
        } catch (e: Exception) {
            callback.onScreenshotFailed("截图失败: ${e.message}")
            e.printStackTrace()
        }
    }

    /**
     * 内部截图实现（Android 11+）
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun takeScreenshotInternal(callback: ScreenshotCallback) {
        try {
            // 获取显示 ID
            val displayId = android.view.Display.DEFAULT_DISPLAY

            // 执行截图
            this.takeScreenshot(
                displayId,
                mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshotResult: AccessibilityService.ScreenshotResult) {
                        try {
                            // 1. 将底层的 HardwareBuffer 包装成硬件 Bitmap
                            val hardwareBitmap = android.graphics.Bitmap.wrapHardwareBuffer(
                                screenshotResult.hardwareBuffer,
                                screenshotResult.colorSpace
                            )

                            // 2. 将硬件 Bitmap 拷贝为普通的 ARGB_8888 格式（必须做，否则后续上传/保存会崩溃）
                            val bitmap = hardwareBitmap?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)

                            // 3. 及时回收硬件资源，防止内存泄漏
                            hardwareBitmap?.recycle()
                            screenshotResult.hardwareBuffer.close()

                            if (bitmap != null) {
                                callback.onScreenshotSuccess(bitmap)
                            } else {
                                callback.onScreenshotFailed("图片转换失败：Bitmap 为 null")
                            }
                        } catch (e: Exception) {
                            callback.onScreenshotFailed("图片处理异常: ${e.message}")
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        callback.onScreenshotFailed("截图失败，错误码: $errorCode")
                    }
                }
            )
        } catch (e: Exception) {
            callback.onScreenshotFailed("截图执行失败: ${e.message}")
            e.printStackTrace()
        }
    }

    // ==================== 扩展：节点回收辅助 ====================

    /**
     * 安全使用 AccessibilityNodeInfo，自动回收
     */
    private inline fun <T> AccessibilityNodeInfo.use(block: (AccessibilityNodeInfo) -> T): T {
        try {
            return block(this)
        } finally {
            // 强制回收节点，防止内存泄漏
            this.recycle()
        }
    }
}
