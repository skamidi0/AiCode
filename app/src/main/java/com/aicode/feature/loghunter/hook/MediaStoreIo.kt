package com.aicode.feature.loghunter.hook

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream

/**
 * 「下载/日志猎手」目录的读写封装。
 * Android 10 及以上走 MediaStore，无需任何存储权限；Android 9 及以下在已授权时使用传统文件写入。
 */
object MediaStoreIo {

    /** 3.0 之前的旧目录名（主程序原名为「日志助手」），读取时做兼容 */
    const val LEGACY_DIR_NAME = "日志助手"

    /** 流式拷贝分块大小（1MB） */
    private const val COPY_CHUNK = 1024 * 1024

    private fun relPath(dir: String): String = "Download/${dir.trim('/')}/"

    /** 传统路径（Android 9 及以下） */
    private fun legacyDir(dir: String): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), dir)

    fun isLegacy(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    private fun hasLegacyPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED

    fun available(ctx: Context): Boolean = !isLegacy() || hasLegacyPermission(ctx)

    fun findUri(ctx: Context, dir: String, name: String): Uri? {
        if (isLegacy()) {
            val f = File(legacyDir(dir), name)
            return if (f.exists()) Uri.fromFile(f) else null
        }
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?"
        val args = arrayOf(name, relPath(dir))
        ctx.contentResolver.query(collection, projection, selection, args, null)?.use { c ->
            if (c.moveToFirst()) return ContentUris.withAppendedId(collection, c.getLong(0))
        }
        return null
    }

    /** 追加写入；文件不存在则创建。返回写入的 Uri（失败返回 null）。 */
    fun append(ctx: Context, dir: String, name: String, text: String): Uri? {
        if (!available(ctx)) return null
        return try {
            if (isLegacy()) {
                val d = legacyDir(dir)
                if (!d.exists() && !d.mkdirs()) return null
                val f = File(d, name)
                f.appendText(text)
                Uri.fromFile(f)
            } else {
                var uri = findUri(ctx, dir, name)
                if (uri == null) {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, relPath(dir))
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                    ctx.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    ctx.contentResolver.update(uri, done, null, null)
                } else {
                    val stream = try {
                        ctx.contentResolver.openOutputStream(uri, "wa")
                    } catch (t: Throwable) {
                        ctx.contentResolver.openOutputStream(uri)
                    }
                    stream?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                }
                uri
            }
        } catch (t: Throwable) {
            null
        }
    }

    /** 覆盖写入一个新的文本文件并返回其 Uri。 */
    fun create(ctx: Context, dir: String, name: String, text: String, mime: String = "text/plain"): Uri? {
        if (!available(ctx)) return null
        return try {
            if (isLegacy()) {
                val d = legacyDir(dir)
                if (!d.exists() && !d.mkdirs()) return null
                val f = File(d, name)
                f.writeText(text)
                Uri.fromFile(f)
            } else {
                findUri(ctx, dir, name)?.let {
                    ctx.contentResolver.delete(it, null, null)
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath(dir))
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                ctx.contentResolver.update(uri, done, null, null)
                uri
            }
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 写入二进制文件（脱壳产出的 dex 等）并返回其 Uri。
     * 大文件直接落盘；同时尝试镜像一份到下载目录，让无 Root 用户也能取走。
     */
    fun createBinary(ctx: Context, dir: String, name: String, data: ByteArray, mime: String = "application/octet-stream"): Uri? {
        if (!available(ctx)) return null
        return try {
            if (isLegacy()) {
                val d = legacyDir(dir)
                if (!d.exists() && !d.mkdirs()) return null
                val f = File(d, name)
                f.writeBytes(data)
                Uri.fromFile(f)
            } else {
                findUri(ctx, dir, name)?.let {
                    ctx.contentResolver.delete(it, null, null)
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath(dir))
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(data) }
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                ctx.contentResolver.update(uri, done, null, null)
                uri
            }
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 写入二进制文件（从现有 [file] 流式拷贝，1MB 分块，不整读进内存）。
     * 用于 libapp.so 这类大文件：旧版 readBytes() 整读几十 MB 再写，
     * 在目标应用进程里容易触发 OOM / GC 卡顿。
     */
    fun createBinaryFile(ctx: Context, dir: String, name: String, file: File, mime: String = "application/octet-stream"): Uri? {
        if (!available(ctx) || !file.isFile) return null
        return try {
            if (isLegacy()) {
                val d = legacyDir(dir)
                if (!d.exists() && !d.mkdirs()) return null
                val f = File(d, name)
                file.inputStream().use { inp ->
                    FileOutputStream(f).use { out -> inp.copyTo(out, COPY_CHUNK) }
                }
                Uri.fromFile(f)
            } else {
                findUri(ctx, dir, name)?.let {
                    ctx.contentResolver.delete(it, null, null)
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath(dir))
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                ctx.contentResolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { inp -> inp.copyTo(out, COPY_CHUNK) }
                }
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                ctx.contentResolver.update(uri, done, null, null)
                uri
            }
        } catch (t: Throwable) {
            null
        }
    }

    fun readText(ctx: Context, dir: String, name: String): String? {
        val direct = try {
            if (isLegacy()) {
                val f = File(legacyDir(dir), name)
                if (f.exists()) f.readText() else null
            } else {
                val uri = findUri(ctx, dir, name) ?: return null
                ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            }
        } catch (t: Throwable) {
            null
        }
        if (direct != null) return direct
        // 兼容旧版目录名「日志助手」：3.0 前写入下载/日志助手 的日志仍可读取
        if (dir != LEGACY_DIR_NAME) return readText(ctx, LEGACY_DIR_NAME, name)
        return null
    }

    /** 列出目录下所有文件：名称 + Uri */
    fun list(ctx: Context, dir: String): List<Pair<String, Uri>> {
        val out = ArrayList<Pair<String, Uri>>()
        try {
            if (isLegacy()) {
                val d = legacyDir(dir)
                if (!hasLegacyPermission(ctx)) return out
                d.listFiles()?.forEach { out.add(it.name to Uri.fromFile(it)) }
                return out
            }
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
            val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=?"
            ctx.contentResolver.query(collection, projection, selection, arrayOf(relPath(dir)), null)?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                while (c.moveToNext()) {
                    out.add(c.getString(nameCol) to ContentUris.withAppendedId(collection, c.getLong(idCol)))
                }
            }
        } catch (t: Throwable) {
            // 忽略：无权限或框架不支持时返回空
        }
        return out
    }
}
