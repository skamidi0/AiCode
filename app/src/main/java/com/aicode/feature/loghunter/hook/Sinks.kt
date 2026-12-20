package com.aicode.feature.loghunter.hook

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.LogRecord
import com.aicode.feature.loghunter.common.OutputConfig
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 文件输出（3.0：dex 与 so 双通道彻底分离）。
 * 关键点：默认使用应用专属外部目录（getExternalFilesDir），**不需要任何存储权限**；
 * 若用户配置了 [SDCARD] 之类的公共路径而当前环境不允许写入，则自动降级到私有目录，
 * 彻底避免原版「没有存储权限就写不出日志」的问题。
 *
 * 通道差异：
 * - dex 通道：目录 dex日志，文件名 [DATE]-[TIME]-[APP]-dex.log
 * - so 通道：目录 SO日志，文件名 [DATE]-[TIME]-[APP]-SO.log
 */
class FileSink(
    private val ctx: Context,
    private val cfg: OutputConfig,
    private val pkg: String,
    private val process: String,
    /** 采集通道：Const.CHANNEL_DEX / Const.CHANNEL_SO，决定路径模板与目录 */
    private val channel: String = Const.CHANNEL_DEX
) {
    @Volatile
    var lastPath: String = ""

    @Volatile
    var error: String? = null

    @Volatile
    var fallbackUsed: Boolean = false

    private var file: File? = null
    private var out: FileOutputStream? = null
    private var currentDay: String = ""

    private fun today(): String = SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(Date())

    /** 通道子目录名（脱壳产出走独立目录，不混入常规日志） */
    val dirName: String = when (channel) {
        Const.CHANNEL_SO -> Const.DIR_SO
        else -> Const.DIR_DEX
    }

    fun write(text: String) {
        if (text.isEmpty()) return
        val stream = ensure() ?: return
        try {
            stream.write(text.toByteArray(Charsets.UTF_8))
            stream.flush()
        } catch (t: Throwable) {
            error = t.toString()
            close()
        }
    }

    fun close() {
        try {
            out?.flush()
        } catch (_: Throwable) {
        }
        try {
            out?.close()
        } catch (_: Throwable) {
        }
        out = null
        file = null
    }

    fun currentPath(): String = lastPath

    fun currentSize(): Long = file?.length() ?: 0L

    /** 当前日志目录下的文件列表（最新在前） */
    fun files(): List<String> {
        val f = file ?: return emptyList()
        val dir = f.parentFile ?: return listOf(f.absolutePath)
        val list = dir.listFiles()?.filter { it.name.startsWith(f.name) } ?: return listOf(f.absolutePath)
        return list.sortedByDescending { it.lastModified() }.map { it.absolutePath }
    }

    private fun ensure(): FileOutputStream? {
        out?.let { return it }
        val target = resolve(today()) ?: return null
        return try {
            target.parentFile?.mkdirs()
            val s = FileOutputStream(target, true)
            file = target
            out = s
            lastPath = target.absolutePath
            s
        } catch (t: Throwable) {
            error = t.toString()
            null
        }
    }

    /** 大小轮转 + 跨天轮转 */
    fun rotateIfNeeded() {
        val f = file ?: return
        val day = today()
        val oversize = cfg.rotateBytes > 0 && f.length() > cfg.rotateBytes
        val newDay = cfg.rotateDaily && currentDay.isNotEmpty() && day != currentDay
        if (oversize || newDay) {
            close()
            rotate(f)
            currentDay = day
            ensure()
        } else {
            currentDay = day
        }
    }

    private fun rotate(base: File) {
        try {
            for (i in cfg.keepFiles downTo 1) {
                val src = File("${base.absolutePath}.$i")
                if (i == cfg.keepFiles) {
                    if (src.exists()) src.delete()
                } else {
                    if (src.exists()) src.renameTo(File("${base.absolutePath}.${i + 1}"))
                }
            }
            base.renameTo(File("${base.absolutePath}.1"))
        } catch (_: Throwable) {
        }
    }

    private fun canWriteLegacy(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun resolve(day: String): File? {
        val ext = ctx.getExternalFilesDir(null)?.absolutePath
        val files = ctx.filesDir.absolutePath
        val sdcard = Environment.getExternalStorageDirectory().absolutePath
        if (currentDay.isEmpty()) currentDay = day

        val tag = if (channel == Const.CHANNEL_SO) Const.TAG_SO else Const.TAG_DEX
        val template = if (channel == Const.CHANNEL_SO) cfg.soPathTemplate else cfg.pathTemplate
        var p = template
            .replace("[EXT_FILES]", ext ?: "")
            .replace("[FILES]", files)
            .replace("[CACHE]", ctx.cacheDir.absolutePath)
            .replace("[SDCARD]", sdcard)
            .replace("[PACKAGE]", pkg)
            .replace("[PROCESS]", process.replace(':', '_'))
            .replace("[DATE]", day)
            .replace("[TIME]", SimpleDateFormat("yyyyMMddHHmmss", Locale.CHINA).format(Date()))
            .replace("[PID]", Process.myPid().toString())
        p = p.replace(Regex("/{2,}"), "/")

        val needsPermission = p.startsWith(sdcard) && !p.startsWith(ext ?: "\u0000")
        if (needsPermission && !canWriteLegacy()) {
            // 无存储权限 → 自动降级到应用专属目录（仍然能正常输出日志）
            fallbackUsed = true
            p = "${ext ?: files}/${Const.APP_NAME}/$pkg/file/$dirName/$day-$tag.log"
        }

        var f = File(p)
        if (!f.parentFile.exists() && f.parentFile?.mkdirs() != true) {
            fallbackUsed = true
            f = File(files, "${Const.APP_NAME}/$pkg/file/$dirName/$day-$tag.log")
            f.parentFile?.mkdirs()
        }
        return f
    }
}

/**
 * 同步到「下载/日志猎手」，Android 10+ 通过 MediaStore 写入，无需存储权限。
 * 3.0：镜像目录同样按 dex / SO 分子目录存放。
 */
class MirrorSink(
    private val ctx: Context,
    private val cfg: OutputConfig,
    private val pkg: String,
    private val channel: String = Const.CHANNEL_DEX
) {
    private val buf = StringBuilder()
    private var last = 0L

    @Volatile
    var lastUri: Uri? = null

    @Volatile
    var error: String? = null

    private val dirName: String =
        if (channel == Const.CHANNEL_SO) Const.DIR_SO else Const.DIR_DEX
    private val tag: String =
        if (channel == Const.CHANNEL_SO) Const.TAG_SO else Const.TAG_DEX

    private fun name(): String =
        "${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())}-$pkg-$tag.log"

    private fun dir(): String = "${Const.MIRROR_ROOT}/$pkg/file/$dirName"

    fun write(text: String) {
        if (!cfg.mirrorDownloads || text.isEmpty()) return
        synchronized(this) {
            buf.append(text)
            val now = System.currentTimeMillis()
            if (buf.length > 16 * 1024 || now - last >= cfg.mirrorEveryMs) {
                last = now
                flushLocked()
            }
        }
    }

    fun flush() {
        synchronized(this) { flushLocked() }
    }

    private fun flushLocked() {
        if (buf.isEmpty()) return
        val text = buf.toString()
        buf.setLength(0)
        val uri = MediaStoreIo.append(ctx, dir(), name(), text)
        if (uri == null) {
            error = "写入下载目录失败（可能无权限或框架不支持）"
        } else {
            lastUri = uri
        }
    }

    fun close() = flush()
}

/** 通过 ContentProvider 把日志实时推回主程序（带令牌校验，无需权限）。 */
class BridgeSink(
    private val ctx: Context,
    private val cfg: OutputConfig,
    private val pkg: String,
    private val token: String
) {
    private val pending = ArrayList<LogRecord>()
    private var last = 0L
    private var failures = 0

    /** P0-3：退避中的截止时间戳，替代旧版「三次失败永久禁用」 */
    @Volatile
    private var retryNotBefore = 0L

    @Volatile
    var disabled: Boolean = false

    @Volatile
    var error: String? = null

    fun push(list: List<LogRecord>) {
        if (!cfg.bridgeApp || disabled || list.isEmpty()) return
        // 退避窗口内直接跳过本轮（文件 Sink 仍在写，主程序可经文件/SAF 读回，不丢数据）
        if (System.currentTimeMillis() < retryNotBefore) return
        synchronized(this) {
            pending.addAll(list)
            val now = System.currentTimeMillis()
            if (pending.size >= 200 || now - last >= cfg.bridgeEveryMs) {
                last = now
                flushLocked()
            }
        }
    }

    fun flush() {
        synchronized(this) { flushLocked() }
    }

    private fun flushLocked() {
        if (pending.isEmpty()) return
        if (token.isEmpty()) {
            // P0-3：token 为空不再永久禁用。HookEnv.loadConfig 的 ensureToken 会补齐 token，
            // 这里仅丢弃本轮并限制堆积，等待配置刷新后自然恢复。
            if (pending.size > 500) pending.subList(0, pending.size - 500).clear()
            return
        }
        val batch = ArrayList(pending)
        pending.clear()
        try {
            val arr = JSONArray()
            batch.forEach { arr.put(it.toJson()) }
            val extras = android.os.Bundle().apply {
                putString(Const.BRIDGE_KEY_TOKEN, token)
                putString(Const.BRIDGE_KEY_JSON, arr.toString())
            }
            val uri = android.net.Uri.parse("content://${Const.BRIDGE_AUTHORITY}")
            ctx.contentResolver.call(uri, Const.BRIDGE_METHOD_LOGS, pkg, extras)
            failures = 0
            retryNotBefore = 0L
        } catch (t: Throwable) {
            error = t.toString()
            failures++
            // P0-3：指数退避 1s→2s→4s→…→60s 上限，取代三次即永久禁用
            val backoff = (1000L shl (failures - 1).coerceAtMost(6)).coerceAtMost(60_000L)
            retryNotBefore = System.currentTimeMillis() + backoff
        }
    }

    fun close() = flush()
}
