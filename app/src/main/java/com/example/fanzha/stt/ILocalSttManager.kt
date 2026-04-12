package com.example.fanzha.stt

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * STT 引擎状态机
 * 严格遵循单向状态流转，禁止非法跳转
 */
sealed class SttState {
    /** 未初始化状态 */
    data object Uninitialized : SttState()
    
    /** 模型下载中 */
    data class Downloading(val progress: Int) : SttState()
    
    /** 就绪状态，可开始录音 */
    data object Ready : SttState()
    
    /** 录音中 */
    data class Recording(val durationMs: Long) : SttState()
    
    /** 错误状态，包含可恢复标志 */
    data class Error(val message: String, val recoverable: Boolean) : SttState()
}

/**
 * Local STT 管理器接口契约
 * 实现类必须保证线程安全与异常隔离
 */
interface ILocalSttManager {
    /** 当前状态流（StateFlow保证状态一致性） */
    val state: StateFlow<SttState>
    
    /** 识别出的完整句子流（带前缀） */
    val sentenceFlow: SharedFlow<String>
    
    /** 初始化引擎（幂等操作） */
    suspend fun initialize()
    
    /** 开始录音识别 */
    suspend fun startListening()
    
    /** 停止录音 */
    suspend fun stopListening()
    
    /** 释放资源 */
    suspend fun release()
}
