package com.aicode.feature.vscreen.backend

import android.content.Context
import com.aicode.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject

/**
 * APK 临时缓存管理器：把来源 APK 复制到 App 私有缓存目录，供系统安装器 / Shell 通道访问；
 * 任务成功或失败后负责清理临时文件，避免残留可执行包。
 *
 * 路径只使用私有 cacheDir；不引入外部存储、不保留原始附件。
 */
class ApkCacheManager @Inject constructor(
    @param:ApplicationContext private val context: Context
) {

    /**
     * 校验来源文件存在且可读，复制到缓存目录。
     * @return 缓存文件；校验 / 复制失败时返回 null（调用方按 INSTALL_FAILED 处理）。
     */
    fun stage(sourcePath: String): File? {
        val source = File(sourcePath)
        if (!source.isFile || !source.canRead()) {
            FileLogger.w(TAG, "APK 来源不可读：$sourcePath")
            return null
        }
        val dir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        val cached = File(dir, "${taskSlug(source.name)}_${System.currentTimeMillis()}.apk")
        return runCatching {
            source.inputStream().use { input ->
                cached.outputStream().use { output -> input.copyTo(output, bufferSize = COPY_BUFFER_SIZE) }
            }
            if (cached.isFile && cached.canRead()) cached else null
        }.getOrElse {
            FileLogger.e(TAG, "APK 复制到缓存失败：$sourcePath", it)
            deleteQuietly(cached)
            null
        }
    }

    /** 清理单个缓存文件；文件不存在 / 删除失败均静默，不抛异常。 */
    fun cleanup(cached: File?) {
        cached?.let { deleteQuietly(it) }
    }

    /** 清理目录下全部历史残留 APK（启动或批量任务结束后调用）。 */
    fun cleanupStale() {
        val dir = File(context.cacheDir, CACHE_DIR_NAME)
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { deleteQuietly(it) }
    }

    private fun deleteQuietly(file: File) {
        runCatching { if (file.exists()) file.delete() }
    }

    private fun taskSlug(name: String): String {
        val base = name.substringBeforeLast('.').replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return base.take(MAX_SLUG_LENGTH).ifBlank { "apk" }
    }

    companion object {
        private const val TAG = "ApkCacheManager"
        private const val CACHE_DIR_NAME = "vscreen_apk_cache"
        private const val COPY_BUFFER_SIZE = 64 * 1024
        private const val MAX_SLUG_LENGTH = 64
    }
}
