package com.aicode.feature.loghunter.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile

/**
 * 导出目录（用户通过系统文件选择器授权一次，长期可用）。
 *
 * 为什么需要它：Android 10 以后，应用**只能看到自己写入的 Downloads 文件**，
 * 所以主程序读不到 Hook 进程（目标应用）写的日志镜像；而主程序自己的私有目录
 * 用户在文件管理器里又看不到。用 SAF 让用户指定一个目录，是唯一
 * **既不需要存储权限、也不需要 Root**、且用户真能找到的办法。
 */
object ExportStore {

    private const val PREF = "loghunter_export"
    private const val KEY_URI = "tree_uri"
    private const val KEY_PATH = "tree_path"

    fun uri(ctx: Context): Uri? {
        val s = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_URI, null)
        return if (s.isNullOrBlank()) null else Uri.parse(s)
    }

    fun savedPath(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_PATH, "") ?: ""

    fun save(ctx: Context, uri: Uri) {
        // 取得长期可写权限（重启后依然有效）
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        val path = runCatching { readablePath(uri) }.getOrDefault(uri.toString())
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(KEY_URI, uri.toString())
            .putString(KEY_PATH, path)
            .apply()
    }

    fun clear(ctx: Context) {
        val u = uri(ctx)
        if (u != null) {
            runCatching {
                ctx.contentResolver.releasePersistableUriPermission(
                    u,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun readablePath(uri: Uri): String {
        val raw = uri.toString()
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        return when {
            raw.contains("primary%3A") -> {
                val tail = raw.substringAfter("primary%3A").substringBefore("%2F")
                    .substringBefore("&")
                "内部存储/$tail".trimEnd('/')
            }
            raw.contains("primary:") -> {
                val tail = raw.substringAfter("primary:").substringBefore("/")
                "内部存储/$tail".trimEnd('/')
            }
            id != null -> id
            else -> raw
        }
    }

    /** 在授权目录下写文件；返回是否成功 */
    fun write(ctx: Context, name: String, mime: String, text: String): Boolean {
        val tree = uri(ctx)?.let { DocumentFile.fromTreeUri(ctx, it) } ?: return false
        return try {
            // 同名则覆盖
            tree.findFile(name)?.delete()
            val file = tree.createFile(mime, name) ?: return false
            ctx.contentResolver.openOutputStream(file.uri)?.use {
                it.write(text.toByteArray(Charsets.UTF_8))
            } ?: return false
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun usable(ctx: Context): Boolean = uri(ctx)?.let {
        runCatching { DocumentFile.fromTreeUri(ctx, it)?.canWrite() == true }.getOrDefault(false)
    } ?: false
}
