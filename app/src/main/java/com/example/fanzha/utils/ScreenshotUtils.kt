package com.example.fanzha.utils

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 截图工具类
 * 提供屏幕截图功能，支持不同 Android 版本的适配
 */
class ScreenshotUtils private constructor() {
    
    companion object {
        private const val REQUEST_MEDIA_PROJECTION = 1002
        private const val REQUEST_STORAGE_PERMISSION = 1003
        
        private var mediaProjection: MediaProjection? = null
        private var mediaProjectionManager: MediaProjectionManager? = null
        
        /**
         * 初始化媒体投影管理器
         */
        fun initMediaProjectionManager(context: Context) {
            mediaProjectionManager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        }
        
        /**
         * 启动媒体投影请求
         */
        fun requestMediaProjection(activity: Activity) {
            val intent = mediaProjectionManager?.createScreenCaptureIntent()
            activity.startActivityForResult(intent, REQUEST_MEDIA_PROJECTION)
        }
        
        /**
         * 处理媒体投影结果
         */
        fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
            if (requestCode == REQUEST_MEDIA_PROJECTION) {
                if (resultCode == Activity.RESULT_OK) {
                    mediaProjection = mediaProjectionManager?.getMediaProjection(resultCode, data!!)
                    return true
                }
            }
            return false
        }
        
        /**
         * 检查存储权限
         */
        fun checkStoragePermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Android 13+ 使用细分权限，因为我们要处理截图，所以用 READ_MEDIA_IMAGES
                ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.READ_MEDIA_IMAGES
                ) == PackageManager.PERMISSION_GRANTED
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Environment.isExternalStorageManager()
            } else {
                ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED
            }
        }
        
        /**
         * 请求存储权限
         */
        fun requestStoragePermission(activity: Activity) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(android.Manifest.permission.READ_MEDIA_IMAGES), // 改为图片媒体权限
                    REQUEST_STORAGE_PERMISSION
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val intent = Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                activity.startActivity(intent)
            } else {
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    REQUEST_STORAGE_PERMISSION
                )
            }
        }
        
        /**
         * 截取当前 Activity 屏幕
         */
        fun captureActivityScreen(activity: Activity): Bitmap? {
            val view = activity.window.decorView.rootView
            val bitmap = Bitmap.createBitmap(
                view.width,
                view.height,
                Bitmap.Config.ARGB_8888
            )
            val canvas = Canvas(bitmap)
            view.draw(canvas)
            return bitmap
        }
        
        /**
         * 保存截图到文件
         */
        fun saveScreenshotToFile(bitmap: Bitmap, context: Context): File? {
            try {
                val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                val imageFileName = "screenshot_$timeStamp.jpg"
                
                val storageDir: File = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)!!
                } else {
                    File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Fanzha")
                }
                
                if (!storageDir.exists()) {
                    storageDir.mkdirs()
                }
                
                val imageFile = File(storageDir, imageFileName)
                val fos = FileOutputStream(imageFile)
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, fos)
                fos.flush()
                fos.close()
                
                // 添加到媒体库
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val contentValues = android.content.ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, imageFileName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Fanzha")
                    }
                    val resolver = context.contentResolver
                    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
                    uri?.let {
                        resolver.openOutputStream(it)?.use {outputStream ->
                            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, outputStream)
                        }
                    }
                }
                
                return imageFile
            } catch (e: IOException) {
                e.printStackTrace()
                Toast.makeText(context, "保存截图失败: ${e.message}", Toast.LENGTH_SHORT).show()
                return null
            }
        }
        
        /**
         * 释放媒体投影资源
         */
        fun releaseMediaProjection() {
            mediaProjection?.stop()
            mediaProjection = null
        }
    }
}
