package com.antifraud.alert

import android.animation.Animator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.antifraud.R
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 警告弹窗管理器
 * 
 * 核心设计：
 * 1. 必须使用 TYPE_APPLICATION_OVERLAY（Android 8+）
 * 2. 锁屏/息屏唤醒：FLAG_KEEP_SCREEN_ON + FLAG_SHOW_WHEN_LOCKED
 * 3. 物理摩擦力：长按 3 秒 + 进度条动画才能关闭
 * 4. 并发安全：Mutex 保护窗口操作
 * 5. 异常隔离：所有操作 try-catch
 */
class AlertWindowManager(private val context: Context) {
    
    companion object {
        private const val TAG = "AlertWindowManager"
        
        /** 长按触发时间（毫秒） */
        private const val LONG_PRESS_DURATION_MS = 3000L
        
        /** 进度条最大刻度 */
        private const val PROGRESS_MAX = 1000
        
        /** 动画时长 */
        private const val ANIMATION_DURATION_MS = 300L
        
        /** 检查悬浮窗权限 */
        fun canDrawOverlays(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Settings.canDrawOverlays(context)
            } else {
                true
            }
        }
        
        /** 跳转到悬浮窗权限设置 */
        fun requestOverlayPermission(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                )
                intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                context.startActivity(intent)
            }
        }
    }
    
    /** 窗口管理器 */
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    
    /** 电源管理器（用于唤醒） */
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    
    /** 协程作用域 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    
    /** 窗口操作互斥锁 */
    private val windowMutex = Mutex()
    
    /** 当前弹窗视图 */
    private var alertView: View? = null
    
    /** 长按动画 */
    private var holdAnimator: ValueAnimator? = null
    
    /** 是否正在显示 */
    private var isShowing = false
    
    // ==================== 公共 API ====================
    
    /**
     * 显示警告弹窗
     * 线程安全，可重复调用（已显示则更新内容）
     */
    suspend fun showAlert(reason: String) = windowMutex.withLock {
        try {
            if (!canDrawOverlays(context)) {
                return@withLock // 无权限，无法显示
            }
            
            // 唤醒设备
            wakeUpDevice()
            
            if (isShowing && alertView != null) {
                // 已显示，更新内容
                updateAlertContent(reason)
            } else {
                // 创建并显示新弹窗
                createAndShowWindow(reason)
            }
            
        } catch (e: Exception) {
            // 异常隔离
            e.printStackTrace()
        }
    }
    
    /**
     * 关闭警告弹窗
     */
    suspend fun dismissAlert() = windowMutex.withLock {
        removeWindowInternal()
    }
    
    /**
     * 检查是否正在显示
     */
    fun isAlertShowing(): Boolean = isShowing
    
    // ==================== 窗口创建与显示 ====================
    
    private fun createAndShowWindow(reason: String) {
        // 创建视图（使用 ViewBinding 方式）
        val inflater = LayoutInflater.from(context)
        val view = inflater.inflate(R.layout.layout_alert_window, null)
        alertView = view
        
        // 设置窗口参数
        val params = createWindowLayoutParams()
        
        // 初始化视图内容
        initAlertView(view, reason)
        
        // 添加到窗口
        windowManager.addView(view, params)
        isShowing = true
        
        // 入场动画
        playEnterAnimation(view)
    }
    
    /**
     * 创建窗口布局参数
     */
    private fun createWindowLayoutParams(): WindowManager.LayoutParams {
        return WindowManager.LayoutParams().apply {
            // 窗口类型：Android 8+ 必须使用 TYPE_APPLICATION_OVERLAY
            type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            }
            
            // 全屏覆盖
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            
            // 位置居中
            gravity = Gravity.CENTER
            
            // 像素格式
            format = PixelFormat.TRANSLUCENT
            
            // 窗口标志（关键）
            flags = flags or (
                // 保持屏幕常亮
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                // 锁屏状态下显示
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                // 禁用返回键
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                // 触摸事件透传（除按钮区域）
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            )
            
            // Android 27+ 锁屏显示适配
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                flags = flags or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            }
        }
    }
    
    // ==================== 视图初始化 ====================
    
    private fun initAlertView(view: View, reason: String) {
        // 设置风险原因
        view.findViewById<TextView>(R.id.tvAlertReason)?.text = reason
        
        // 初始化进度条
        val progressBar = view.findViewById<ProgressBar>(R.id.progressBar)
        progressBar?.max = PROGRESS_MAX
        progressBar?.progress = 0
        
        // 设置长按关闭逻辑
        setupHoldToDismiss(view)
        
        // 设置紧急联系按钮
        setupEmergencyButtons(view)
        
        // 阻止点击穿透
        view.findViewById<FrameLayout>(R.id.alertRoot)?.setOnTouchListener { _, _ -> true }
    }
    
    private fun updateAlertContent(reason: String) {
        alertView?.findViewById<TextView>(R.id.tvAlertReason)?.text = reason
    }
    
    // ==================== 长按关闭逻辑（物理摩擦力） ====================
    
    private fun setupHoldToDismiss(view: View) {
        val progressBar = view.findViewById<ProgressBar>(R.id.progressBar)
        val holdHint = view.findViewById<TextView>(R.id.tvHoldHint)
        val dismissArea = view.findViewById<FrameLayout>(R.id.btnHoldToClose)
        
        var touchStartTime = 0L
        var isHolding = false
        
        dismissArea?.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    touchStartTime = SystemClock.elapsedRealtime()
                    isHolding = true
                    startHoldAnimation(progressBar, holdHint)
                    true
                }
                
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isHolding = false
                    cancelHoldAnimation(progressBar, holdHint)
                    
                    // 检查是否达到长按时间
                    val holdDuration = SystemClock.elapsedRealtime() - touchStartTime
                    if (holdDuration >= LONG_PRESS_DURATION_MS) {
                        // 长按成功，关闭弹窗
                        scope.launch {
                            dismissAlert()
                        }
                    }
                    true
                }
                
                else -> false
            }
        }
    }
    
    /**
     * 启动长按进度动画
     */
    private fun startHoldAnimation(progressBar: ProgressBar?, hintText: TextView?) {
        hintText?.text = "继续按住..."
        
        holdAnimator?.cancel()
        holdAnimator = ValueAnimator.ofInt(0, PROGRESS_MAX).apply {
            duration = LONG_PRESS_DURATION_MS
            interpolator = DecelerateInterpolator()
            
            addUpdateListener { animator ->
                val progress = animator.animatedValue as Int
                progressBar?.progress = progress
            }
            
            addListener(object : Animator.AnimatorListener {
                override fun onAnimationStart(animation: Animator) {}
                
                override fun onAnimationEnd(animation: Animator) {
                    // 动画完成，自动触发关闭（由 UP 事件处理）
                }
                
                override fun onAnimationCancel(animation: Animator) {}
                override fun onAnimationRepeat(animation: Animator) {}
            })
            
            start()
        }
    }
    
    /**
     * 取消长按动画（回弹效果）
     */
    private fun cancelHoldAnimation(progressBar: ProgressBar?, hintText: TextView?) {
        hintText?.text = "长按 3 秒关闭警告"
        
        holdAnimator?.cancel()
        
        val currentProgress = progressBar?.progress ?: 0
        if (currentProgress > 0) {
            // 回弹动画
            ValueAnimator.ofInt(currentProgress, 0).apply {
                duration = ANIMATION_DURATION_MS
                interpolator = DecelerateInterpolator()
                
                addUpdateListener { animator ->
                    val progress = animator.animatedValue as Int
                    progressBar?.progress = progress
                }
                
                start()
            }
        }
    }
    
    // ==================== 紧急联系按钮 ====================
    
    private fun setupEmergencyButtons(view: View) {
        // 拨打 110
        view.findViewById<Button>(R.id.btnCall110)?.setOnClickListener {
            makePhoneCall("110")
        }
        
        // 联系家人（可从设置读取）
        view.findViewById<Button>(R.id.btnCallFamily)?.setOnClickListener {
            // 从 SharedPreferences 读取紧急联系人
            val familyNumber = getEmergencyContact()
            if (familyNumber.isNotEmpty()) {
                makePhoneCall(familyNumber)
            }
        }
    }
    
    private fun makePhoneCall(number: String) {
        try {
            val intent = Intent(Intent.ACTION_CALL).apply {
                data = Uri.parse("tel:$number")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            e.printStackTrace()
            // 降级为拨号界面
            val intent = Intent(Intent.ACTION_DIAL).apply {
                data = Uri.parse("tel:$number")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
        }
    }
    
    private fun getEmergencyContact(): String {
        // 从本地配置读取
        val prefs = context.getSharedPreferences("antifraud_settings", Context.MODE_PRIVATE)
        return prefs.getString("emergency_contact", "") ?: ""
    }
    
    // ==================== 设备唤醒 ====================
    
    /**
     * 唤醒设备（锁屏/息屏状态下）
     */
    private fun wakeUpDevice() {
        try {
            // 获取唤醒锁
            @Suppress("DEPRECATION")
            val wakeLock = powerManager.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE,
                "AntiFraud::AlertWakeLock"
            )
            
            // 持有 10 秒后释放
            wakeLock.acquire(10000)
            
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
    
    // ==================== 动画效果 ====================
    
    private fun playEnterAnimation(view: View) {
        view.alpha = 0f
        view.scaleX = 0.8f
        view.scaleY = 0.8f
        
        view.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(ANIMATION_DURATION_MS.toLong())
            .setInterpolator(DecelerateInterpolator())
            .start()
    }
    
    // ==================== 窗口移除 ====================
    
    private fun removeWindowInternal() {
        try {
            holdAnimator?.cancel()
            holdAnimator = null
            
            alertView?.let { view ->
                // 出场动画
                view.animate()
                    .alpha(0f)
                    .scaleX(0.8f)
                    .scaleY(0.8f)
                    .setDuration(ANIMATION_DURATION_MS.toLong())
                    .withEndAction {
                        try {
                            windowManager.removeView(view)
                        } catch (e: Exception) {
                            // 可能已被移除
                        }
                        alertView = null
                        isShowing = false
                    }
                    .start()
            }
        } catch (e: Exception) {
            // 异常隔离
            e.printStackTrace()
            alertView = null
            isShowing = false
        }
    }
    
    /**
     * 释放资源
     */
    fun release() {
        scope.launch {
            dismissAlert()
        }
        scope.cancel()
    }
}
