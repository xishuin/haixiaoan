package com.example.fanzha.stt

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow // 修复1：修正 BufferOverflow 的导包
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * 本地离线语音识别管理器
 */
class LocalSttManager private constructor(
    private val context: Context,
    private val coroutineScope: CoroutineScope
) : ILocalSttManager {

    companion object {
        @Volatile
        private var instance: LocalSttManager? = null
        private val INSTANCE_LOCK = Any()

        /** 采样率 */
        private const val SAMPLE_RATE = 16000

        /** VAD 静音阈值（振幅绝对值） */
        private const val VAD_SILENCE_THRESHOLD = 500

        /** 连续静音帧数触发断句 */
        private const val VAD_SILENCE_FRAMES = 30

        /** 最大句子长度（字符） */
        private const val MAX_SENTENCE_LENGTH = 200

        /** 最小有效句子长度 */
        private const val MIN_SENTENCE_LENGTH = 3

        fun getInstance(context: Context, scope: CoroutineScope): LocalSttManager {
            return instance ?: synchronized(INSTANCE_LOCK) {
                instance ?: LocalSttManager(context.applicationContext, scope).also {
                    instance = it
                }
            }
        }
    }

    // ==================== 状态管理 ====================

    private val _state = MutableStateFlow<SttState>(SttState.Uninitialized)
    override val state: StateFlow<SttState> = _state.asStateFlow()

    private val _sentenceFlow = MutableSharedFlow<String>(
        extraBufferCapacity = 10,
        onBufferOverflow = BufferOverflow.DROP_OLDEST // 此时不再报错
    )
    override val sentenceFlow: SharedFlow<String> = _sentenceFlow.asSharedFlow()

    // ==================== 并发控制 ====================

    /** 核心操作互斥锁 */
    private val operationMutex = Mutex()

    /** 录音状态原子标志 */
    private val isRecording = AtomicBoolean(false)

    /** 录音开始时间戳 */
    private val recordingStartTime = AtomicLong(0)

    // ==================== VAD 与缓冲区 ====================

    /** 当前句子缓冲区（Mutex保护） */
    private val currentBuffer = StringBuilder(256)

    /** VAD 连续静音帧计数 */
    private val silenceFrameCount = AtomicLong(0)

    /** 是否处于说话状态 */
    private val isSpeaking = AtomicBoolean(false)

    // ==================== 任务控制 ====================

    private var recordingJob: Job? = null
    private var vadJob: Job? = null

    // ==================== 初始化 ====================

    override suspend fun initialize() = operationMutex.withLock {
        // 异常隔离：所有操作包裹 try-catch
        try {
            if (_state.value != SttState.Uninitialized) {
                return@withLock // 幂等：已初始化则跳过
            }

            // Android 14+ 权限预检
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val hasForegroundService = context.checkSelfPermission(
                    android.Manifest.permission.FOREGROUND_SERVICE_MICROPHONE
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED

                if (!hasForegroundService) {
                    _state.value = SttState.Error(
                        "缺少前台服务权限 FOREGROUND_SERVICE_MICROPHONE",
                        recoverable = true
                    )
                    return@withLock
                }
            }

            _state.value = SttState.Downloading(0)

            // 模拟模型下载
            withContext(Dispatchers.IO) {
                for (progress in 0..100 step 10) {
                    delay(200)
                    _state.value = SttState.Downloading(progress)
                }
            }

            _state.value = SttState.Ready

        } catch (e: Exception) {
            _state.value = SttState.Error(
                "初始化失败: ${e.message}",
                recoverable = true
            )
        }
    }

    // ==================== 录音控制 ====================

    @SuppressLint("MissingPermission") // 修复2：因为外层 MainActivity 已经检查过权限，屏蔽此处的警告
    override suspend fun startListening() = operationMutex.withLock {
        try {
            if (_state.value != SttState.Ready) {
                return@withLock // 状态校验
            }

            // 启动前台服务
            startForegroundService()

            // 初始化 AudioRecord
            val minBufferSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )

            val audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBufferSize * 2
            )

            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                _state.value = SttState.Error(
                    "录音设备初始化失败",
                    recoverable = true
                )
                return@withLock
            }

            audioRecord.startRecording()

            isRecording.set(true)
            recordingStartTime.set(SystemClock.elapsedRealtime())
            _state.value = SttState.Recording(0)

            // 启动录音协程
            recordingJob = coroutineScope.launch(Dispatchers.IO) {
                runRecordingLoop(audioRecord)
            }

            // 启动 VAD 协程
            vadJob = coroutineScope.launch(Dispatchers.Default) {
                runVadLoop()
            }

            // 启动时长更新协程
            coroutineScope.launch {
                while (isRecording.get() && isActive) {
                    val duration = SystemClock.elapsedRealtime() - recordingStartTime.get()
                    _state.value = SttState.Recording(duration)
                    delay(1000)
                }
            }

        } catch (e: Exception) {
            _state.value = SttState.Error(
                "启动录音失败: ${e.message}",
                recoverable = true
            )
            stopInternal()
        }
    }

    override suspend fun stopListening() = operationMutex.withLock {
        stopInternal()
    }

    private suspend fun stopInternal() {
        try {
            isRecording.set(false)

            recordingJob?.cancelAndJoin()
            vadJob?.cancelAndJoin()
            recordingJob = null
            vadJob = null

            // 清空剩余缓冲区
            flushBuffer()

            _state.value = SttState.Ready

        } catch (e: Exception) {
            _state.value = SttState.Error(
                "停止录音失败: ${e.message}",
                recoverable = false
            )
        }
    }

    // ==================== 录音循环 ====================

    // 修复3：将方法转为 CoroutineScope 的扩展函数，使内部的 isActive 可以正确找到上下文
    private suspend fun CoroutineScope.runRecordingLoop(audioRecord: AudioRecord) {
        val buffer = ShortArray(1600) // 100ms @ 16kHz

        try {
            while (isRecording.get() && isActive) { // 此时 isActive 不会再报 candidate 匹配错误
                val read = audioRecord.read(buffer, 0, buffer.size)
                if (read > 0) {
                    processAudioChunk(buffer.copyOf(read))
                }
            }
        } catch (e: CancellationException) {
            // 正常取消，不处理
        } catch (e: Exception) {
            coroutineScope.launch {
                _state.value = SttState.Error(
                    "录音异常: ${e.message}",
                    recoverable = true
                )
            }
        } finally {
            try {
                // 修复4：正确的录音中状态判断是 recordingState == RECORDSTATE_RECORDING
                if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    audioRecord.stop()
                }
                audioRecord.release()
            } catch (e: Exception) {
                // 异常隔离
            }
        }
    }

    // ==================== VAD 与断句逻辑 ====================

    // 修复3：将方法转为 CoroutineScope 的扩展函数
    private suspend fun CoroutineScope.runVadLoop() {
        try {
            while (isRecording.get() && isActive) {
                delay(100) // 100ms 检测周期

                val silenceFrames = silenceFrameCount.get()

                // 说话中 -> 静音：触发断句
                if (isSpeaking.get() && silenceFrames >= VAD_SILENCE_FRAMES) {
                    isSpeaking.set(false)
                    flushBuffer()
                }
            }
        } catch (e: CancellationException) {
            // 正常取消
        } catch (e: Exception) {
            // 异常隔离
        }
    }

    private fun processAudioChunk(chunk: ShortArray) {
        try {
            // 计算 RMS 能量
            var sum = 0.0
            for (sample in chunk) {
                sum += sample * sample
            }
            val rms = kotlin.math.sqrt(sum / chunk.size)

            // VAD 检测
            if (rms > VAD_SILENCE_THRESHOLD) {
                silenceFrameCount.set(0)
                isSpeaking.set(true)
            } else {
                silenceFrameCount.incrementAndGet()
            }

            // 模拟语音识别
            if (System.currentTimeMillis() % 2000 < 100) {
                val mockText = "这是一段模拟的语音识别结果"
                onPartialResult(mockText)
            }

        } catch (e: Exception) {
            // 异常隔离
        }
    }

    fun onPartialResult(text: String) {
        try {
            if (text.length > MAX_SENTENCE_LENGTH) {
                flushBuffer()
                return
            }

            if (containsSentenceEnd(text)) {
                appendToBuffer(text)
                flushBuffer()
            } else {
                appendToBuffer(text)
            }
        } catch (e: Exception) {
            // 异常隔离
        }
    }

    private fun containsSentenceEnd(text: String): Boolean {
        val endPunctuations = setOf('。', '，', '？', '！', '；', '…', '.', '?', '!', ';')
        return text.isNotEmpty() && text.last() in endPunctuations
    }

    private fun appendToBuffer(text: String) {
        synchronized(currentBuffer) {
            currentBuffer.append(text)
        }
    }

    private fun flushBuffer() {
        try {
            val content = synchronized(currentBuffer) {
                val text = currentBuffer.toString().trim()
                currentBuffer.clear()
                text
            }

            if (content.length >= MIN_SENTENCE_LENGTH) {
                val prefixed = "[语音转录]：$content"
                _sentenceFlow.tryEmit(prefixed)
            }
        } catch (e: Exception) {
            // 异常隔离
        }
    }

    // ==================== 前台服务 ====================

    private fun startForegroundService() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // 确保你已经创建了 SttForegroundService 这个类，否则这里还会报类找不到的错
            val serviceIntent = android.content.Intent(context, Class.forName("${context.packageName}.stt.SttForegroundService"))
            ContextCompat.startForegroundService(context, serviceIntent)
        }
    }

    // ==================== 资源释放 ====================

    override suspend fun release() = operationMutex.withLock {
        try {
            stopInternal()
            instance = null
            _state.value = SttState.Uninitialized
        } catch (e: Exception) {
            // 异常隔离
        }
    }
}