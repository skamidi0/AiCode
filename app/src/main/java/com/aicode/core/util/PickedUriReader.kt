package com.aicode.core.util

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.URLDecoder

/**
 * 第三方选择器（MT 管理器等）与相册选择器返回 URI 的多层回退读取。
 *
 * 根因：私有 Provider URI（如 `content://bin.mt.plus.fp/<绝对路径>`）在未授权时
 * `openInputStream` 直接抛异常；相册选择器 `content://media/picker/...` 不含真实路径，
 * 部分 ROM（legacy storage + targetSdk 28）上标准读取也会失败。
 *
 * [openInput] 八层回退，任一层成功即返回；全部失败返回 null，由上层抛「无法读取所选文件」：
 *  1. file:// 按路径直读
 *  2. ContentResolver.openInputStream（标准 SAF / 真实 Provider）
 *  3. openFileDescriptor
 *  4. openAssetFileDescriptor / openTypedAssetFileDescriptor
 *  5. Uri.path 作为真实绝对路径直读（含 URL 解码，MT 私有 authority 常见形态）
 *  6. Provider 的 _data 列
 *  7. MediaStore 图片 _id 反查真实路径（相册选择器兜底）
 *  8. DocumentsProvider 的 documentId 反推路径
 */
object PickedUriReader {

    fun openInput(context: Context, uri: Uri): InputStream? {
        // 1) file:// 直读
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val path = uri.path
            if (!path.isNullOrEmpty()) {
                openFile(path)?.let { return it }
            }
        }

        val resolver = context.contentResolver

        // 2) 标准 openInputStream
        runCatching { resolver.openInputStream(uri) }.getOrNull()?.let { return it }

        // 3) openFileDescriptor → 流
        runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull()?.let { pfd ->
            return ParcelFileDescriptor.AutoCloseInputStream(pfd)
        }

        // 4) AssetFileDescriptor（含 typed 变体）
        runCatching { resolver.openAssetFileDescriptor(uri, "r") }.getOrNull()?.let { afd ->
            runCatching { afd.createInputStream() }.getOrNull()?.let { return it }
        }
        runCatching { resolver.openTypedAssetFileDescriptor(uri, "*/*", null) }.getOrNull()?.let { afd ->
            runCatching { afd.createInputStream() }.getOrNull()?.let { return it }
        }

        // 5) Uri.path 当真实绝对路径直读（URL 解码；MT 私有 authority 常见形态）
        val rawPath = uri.path
        if (!rawPath.isNullOrEmpty()) {
            val decoded = runCatching { URLDecoder.decode(rawPath, "UTF-8") }.getOrDefault(rawPath)
            openFile(decoded)?.let { return it }
        }

        // 6) Provider 的 _data 列
        queryColumn(context, uri, "_data")?.let { path -> openFile(path)?.let { return it } }

        // 7) MediaStore 图片 _id 反查真实路径（相册选择器 content://media/picker/... 兜底）
        mediaStorePath(context, uri)?.let { path -> openFile(path)?.let { return it } }

        // 8) DocumentsProvider documentId 反推路径
        documentIdPath(uri)?.let { path -> openFile(path)?.let { return it } }

        return null
    }

    private fun openFile(path: String): InputStream? =
        runCatching {
            val file = File(path)
            if (file.exists() && file.isFile) FileInputStream(file) else null
        }.getOrNull()

    private fun queryColumn(context: Context, uri: Uri, column: String): String? =
        runCatching {
            context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(column)
                if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) cursor.getString(index) else null
            }
        }.getOrNull()

    /** 相册选择器 URI：按 _id 查 MediaStore 拿 _data 真实路径。 */
    private fun mediaStorePath(context: Context, uri: Uri): String? {
        if (!uri.authority.equals("media", ignoreCase = true)) return null
        val id = uri.lastPathSegment?.toLongOrNull() ?: return null
        // picker URI 形如 content://media/picker/0/<pkg>/media/<id>，path 里带 image/video/audio 判断集合。
        val path = uri.path.orEmpty()
        val collection = when {
            path.contains("video") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            path.contains("audio") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        return queryColumn(context, ContentUris.withAppendedId(collection, id), "_data")
    }

    /** DocumentsProvider documentId（如 primary:Download/a.txt）反推绝对路径。 */
    private fun documentIdPath(uri: Uri): String? {
        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
        return when {
            docId.startsWith("raw:") -> docId.removePrefix("raw:")
            docId.startsWith("primary:") -> "/storage/emulated/0/" + docId.removePrefix("primary:")
            ':' in docId -> {
                // 卷标:相对路径（如 SD 卡 XXXX-XXXX:DCIM/a.jpg）
                val volume = docId.substringBefore(':')
                val relative = docId.substringAfter(':')
                if (volume == "primary" || volume == "emulated") {
                    "/storage/emulated/0/$relative"
                } else {
                    "/storage/$volume/$relative"
                }
            }
            docId.startsWith("/") -> docId
            else -> return null
        }
    }
}
