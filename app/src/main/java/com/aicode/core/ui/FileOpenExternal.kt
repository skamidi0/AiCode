package com.aicode.core.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import com.aicode.R
import com.aicode.core.util.shareableMimeType
import java.io.File

/**
 * 用系统应用打开工作区文件；MT Manager 已安装时可优先走 MT 文件管理器通道。
 *
 * FileProvider 只能授权声明目录内的文件；外部目录或远程缓存副本先复制到 cacheDir 再授权，
 * 不对外暴露私有 `file://` URI。
 */
object FileOpenExternal {
    /** MT Manager（MT 文件管理器）包名。 */
    const val MT_MANAGER_PACKAGE = "bin.mt.plus"

    private const val SHARE_CACHE_DIR = "external_open"

    fun open(
        context: Context,
        file: File,
        mimeType: String,
        preferMtManager: Boolean = false
    ): Boolean {
        val shareableFile = if (isShareable(context, file)) file else copyToShareCache(context, file) ?: return false
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", shareableFile)
        }.getOrNull() ?: return false
        val type = shareableMimeType(mimeType, shareableFile.name)
        val base = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        if (preferMtManager && isInstalled(context, MT_MANAGER_PACKAGE)) {
            val mtIntent = Intent(base).setPackage(MT_MANAGER_PACKAGE)
            if (mtIntent.resolveActivity(context.packageManager) != null) {
                runCatching { context.startActivity(mtIntent) }.onSuccess { return true }
            }
        }
        val chooser = Intent.createChooser(base, context.getString(R.string.attachment_open_external))
        return runCatching { context.startActivity(chooser) }.isSuccess
    }

    private fun isInstalled(context: Context, packageName: String): Boolean =
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, 0)
            }
            true
        }.getOrDefault(false)

    private fun isShareable(context: Context, file: File): Boolean =
        runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file) }.isSuccess

    private fun copyToShareCache(context: Context, file: File): File? = runCatching {
        val dir = File(context.cacheDir, SHARE_CACHE_DIR).apply { mkdirs() }
        File(dir, file.name).apply { parentFile?.mkdirs(); file.copyTo(this, overwrite = true) }
    }.getOrNull()
}
