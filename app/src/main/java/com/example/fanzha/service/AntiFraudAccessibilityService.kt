package com.example.fanzha.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.debounce

/**
 * 反诈骗无障碍服务
 * 
 * 核心设计：
 * 1. 事件过滤：仅监听 TextView，文本长度 >= 5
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
        
        /** 目标控件类型 */
        private const val TARGET_CLASS_NAME = "android.widget.TextView"
        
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
        
        // 启动防抖处理流
        startDebounceProcessing()
    }
    
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 异常隔离：所有事件处理包裹 try-catch
        try {
            event ?: return
            
            // 快速过滤：仅处理 WINDOW_CONTENT_CHANGED
            if (event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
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
            // 获取根节点（使用 use 确保回收）
            val rootNode = event.source ?: return
            
            rootNode.use { node ->
                // 递归遍历并提取文本
                extractTextFromNode(node)
            }
            
        } catch (e: Exception) {
            // 异常隔离
            e.printStackTrace()
        }
    }
    
    /**
     * 递归遍历节点树，提取符合条件的文本
     */
    private fun extractTextFromNode(node: AccessibilityNodeInfo) {
        try {
            // 检查控件类型
            val className = node.className?.toString() ?: ""
            if (className != TARGET_CLASS_NAME) {
                // 继续遍历子节点
                traverseChildren(node)
                return
            }
            
            // 提取文本
            val text = node.text?.toString()?.trim() ?: ""
            
            // 过滤条件：长度 >= 5
            if (text.length >= MIN_TEXT_LENGTH) {
                // 添加前缀并发射
                val prefixedText = "[屏幕提取]：$text"
                _textFlow.tryEmit(prefixedText)
            }
            
            // 继续遍历子节点（TextView 可能嵌套）
            traverseChildren(node)
            
        } catch (e: Exception) {
            // 异常隔离：单个节点失败不影响其他节点
            e.printStackTrace()
        }
    }
    
    /**
     * 遍历子节点
     */
    private fun traverseChildren(node: AccessibilityNodeInfo) {
        try {
            val childCount = node.childCount
            for (i in 0 until childCount) {
                val child = node.getChild(i) ?: continue
                child.use { childNode ->
                    extractTextFromNode(childNode)
                }
            }
        } catch (e: Exception) {
            // 异常隔离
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
