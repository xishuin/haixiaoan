package com.example.fanzha.coordinator

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.example.fanzha.R
import com.example.fanzha.databinding.LayoutAlertWindowBinding
import kotlinx.coroutines.*
import kotlinx.coroutines.delay
import java.util.*
import kotlin.math.abs

/**
 * 警告弹窗管理器
 * 
 * 核心设计：
 * 1. 物理阻断：占据屏幕 80%，最高层级
 * 2. 交互摩擦力：长按 3 秒 + 进度条动画
 * 3. 锁屏唤醒：FLAG_KEEP_SCREEN_ON
 * 4. 异常隔离：所有操作 try-catch
 */
class AlertWindowManager private constructor(
    private val context: Context
) {
    
    companion object {
        @Volatile
        private var instance: AlertWindowManager? = null
        private val INSTANCE_LOCK = Any()
        
        /** 长按关闭时间（毫秒） */
        private const val LONG_PRESS_DURATION = 3000L
        
        /** 进度条更新间隔（毫秒） */
        private const val PROGRESS_UPDATE_INTERVAL = 50L
        
        fun getInstance(context: Context): AlertWindowManager {
            return instance ?: synchronized(INSTANCE_LOCK) {
                instance ?: AlertWindowManager(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
    
    // ==================== 核心组件 ====================
    
    /** WindowManager */
    private val windowManager by lazy {
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }
    
    /** 警告弹窗 View */
    private var alertView: View? = null
    
    /** 绑定对象 */
    private var binding: LayoutAlertWindowBinding? = null
    
    /** 进度条 */
    private var progressBar: ProgressBar? = null
    
    /** 关闭按钮 */
    private var closeButton: Button? = null
    
    /** 消息原因文本 */
    private var reasonText: TextView? = null
    
    // ==================== 状态管理 ====================
    
    /** 长按开始时间 */
    private var longPressStartTime: Long = 0
    
    /** 进度更新 Job */
    private var progressJob: Job? = null
    
    /** 协程作用域 */
    private val alertScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main + CoroutineExceptionHandler { _, e ->
            // 异常隔离
            e.printStackTrace()
        }
    )
    
    // ==================== 显示警告 ====================
    
    /**
     * 显示警告弹窗
     */
    fun showAlert(reason: String) {
        try {
            // 检查悬浮窗权限
            if (!canDrawOverlays()) {
                // 悬浮窗权限未开启，跳过
                return
            }
            
            // 如果已存在，先移除
            removeAlert()
            
            // 初始化 View
            initAlertView(reason)
            
            // 添加到 WindowManager
            addToWindowManager()
            
        } catch (e: Exception) {
            // 异常隔离
            e.printStackTrace()
        }
    }

    /**
     * 检查是否可以绘制悬浮窗
     */
    private fun canDrawOverlays(): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            android.provider.Settings.canDrawOverlays(context)
        } else {
            true
        }
    }
    
    /**
     * 初始化警告弹窗 View
     */
    private fun initAlertView(reason: String) {
        // 核心修复：给 Context 包装上 App 主题
        val themedContext = android.view.ContextThemeWrapper(context, R.style.Theme_Fanzha)
        binding = LayoutAlertWindowBinding.inflate(
            android.view.LayoutInflater.from(themedContext)
        )
        alertView = binding?.root
        
        progressBar = binding?.progressBar
        closeButton = binding?.btnClose
        reasonText = binding?.tvReason
        
        // 设置原因文本
        reasonText?.text = reason
        
        // 配置关闭按钮
        closeButton?.setOnTouchListener {
                v, event ->
            handleCloseButtonTouch(event)
        }
    }
    
    /**
     * 添加到 WindowManager
     */
    private fun addToWindowManager() {
        val view = alertView ?: return
        
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        
        params.gravity = Gravity.CENTER
        params.alpha = 1.0f
        params.dimAmount = 0.8f
        
        windowManager.addView(view, params)
    }
    
    // ==================== 长按关闭逻辑 ====================
    
    /**
     * 处理关闭按钮触摸事件
     */
    private fun handleCloseButtonTouch(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                // 开始长按
                longPressStartTime = System.currentTimeMillis()
                startProgressUpdate()
            }
            
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                // 结束长按
                val duration = System.currentTimeMillis() - longPressStartTime
                if (duration >= LONG_PRESS_DURATION) {
                    // 长按完成，关闭弹窗
                    removeAlert()
                } else {
                    // 长按未完成，重置进度
                    resetProgress()
                }
            }
        }
        return true
    }
    
    /**
     * 启动进度更新
     */
    private fun startProgressUpdate() {
        progressJob?.cancel()
        
        progressJob = alertScope.launch {
            val totalSteps = (LONG_PRESS_DURATION / PROGRESS_UPDATE_INTERVAL).toInt()
            var currentStep = 0
            
            while (currentStep <= totalSteps && isActive) {
                val progress = (currentStep * 100) / totalSteps
                progressBar?.progress = progress
                currentStep++
                delay(PROGRESS_UPDATE_INTERVAL)
            }
            
            // 如果完成，关闭弹窗
            if (currentStep >= totalSteps) {
                removeAlert()
            }
        }
    }
    
    /**
     * 重置进度
     */
    private fun resetProgress() {
        progressJob?.cancel()
        progressBar?.progress = 0
    }
    
    // ==================== 移除警告 ====================
    
    /**
     * 移除警告弹窗
     */
    fun removeAlert() {
        try {
            val view = alertView ?: return
            
            // 取消进度更新
            progressJob?.cancel()
            
            // 从 WindowManager 移除
            windowManager.removeView(view)
            
            // 清理资源
            alertView = null
            binding = null
            progressBar = null
            closeButton = null
            reasonText = null
            
        } catch (e: Exception) {
            // 异常隔离
            e.printStackTrace()
        }
    }
    
    // ==================== 资源释放 ====================
    
    /**
     * 释放资源
     */
    fun release() {
        removeAlert()
        alertScope.cancel()
        instance = null
    }
}
