package com.example.fanzha.config

import android.content.Context
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.io.InputStreamReader

/**
 * 应用配置管理器
 * 从 assets/config.json 读取配置，为 Retrofit 提供动态 BaseUrl
 */
class AppConfigManager private constructor(
    private val context: Context
) {
    
    companion object {
        @Volatile
        private var instance: AppConfigManager? = null
        private val INSTANCE_LOCK = Any()
        
        private const val CONFIG_FILE = "config.json"
        
        fun getInstance(context: Context): AppConfigManager {
            return instance ?: synchronized(INSTANCE_LOCK) {
                instance ?: AppConfigManager(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
    
    /** 配置数据 */
    private val config: ConfigData by lazy {
        loadConfig()
    }
    
    /**
     * 加载配置文件
     */
    private fun loadConfig(): ConfigData {
        try {
            context.assets.open(CONFIG_FILE).use {inputStream ->
                InputStreamReader(inputStream).use {reader ->
                    return Gson().fromJson(reader, ConfigData::class.java)
                }
            }
        } catch (e: Exception) {
            // 异常隔离：返回默认配置
            e.printStackTrace()
            return ConfigData(
                server = ConfigData.Server(
                    host = "http://192.168.1.100",
                    port = 8000
                ),
                endpoints = ConfigData.Endpoints(
                    analyze = "/api/analyze",
                    health = "/api/health"
                )
            )
        }
    }
    
    /**
     * 获取 API BaseUrl
     */
    fun getApiBaseUrl(): String {
        return "${config.server.host}:${config.server.port}"
    }
    
    /**
     * 获取分析接口路径
     */
    fun getAnalyzeEndpoint(): String {
        return config.endpoints.analyze
    }
    
    /**
     * 获取健康检查接口路径
     */
    fun getHealthEndpoint(): String {
        return config.endpoints.health
    }
    
    /**
     * 配置数据结构
     */
    data class ConfigData(
        @SerializedName("server")
        val server: Server,
        
        @SerializedName("endpoints")
        val endpoints: Endpoints
    ) {
        data class Server(
            @SerializedName("host")
            val host: String,
            
            @SerializedName("port")
            val port: Int
        )
        
        data class Endpoints(
            @SerializedName("analyze")
            val analyze: String,
            
            @SerializedName("health")
            val health: String
        )
    }
}
