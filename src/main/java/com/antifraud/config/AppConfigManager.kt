package com.antifraud.config

import android.content.Context
import com.google.gson.Gson
import java.io.IOException
import java.io.InputStreamReader

/**
 * 应用配置管理器
 * 单例模式，负责解析 config.json 并提供配置信息
 */
class AppConfigManager private constructor(private val context: Context) {
    
    companion object {
        @Volatile
        private var instance: AppConfigManager? = null
        private val INSTANCE_LOCK = Any()
        
        fun getInstance(context: Context): AppConfigManager {
            return instance ?: synchronized(INSTANCE_LOCK) {
                instance ?: AppConfigManager(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
    
    private val config: ConfigModel
    
    init {
        config = loadConfig()
    }
    
    /**
     * 从 assets 加载配置文件
     */
    private fun loadConfig(): ConfigModel {
        return try {
            val inputStream = context.assets.open("config.json")
            val reader = InputStreamReader(inputStream, Charsets.UTF_8)
            Gson().fromJson(reader, ConfigModel::class.java)
        } catch (e: IOException) {
            throw IllegalArgumentException("Failed to load config.json: ${e.message}")
        }
    }
    
    /**
     * 获取服务器基础 URL
     */
    fun getBaseUrl(): String {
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
     * 配置数据模型
     */
    data class ConfigModel(
        val server: ServerConfig,
        val endpoints: EndpointsConfig
    ) {
        data class ServerConfig(
            val host: String,
            val port: Int
        )
        
        data class EndpointsConfig(
            val analyze: String,
            val health: String
        )
    }
}
