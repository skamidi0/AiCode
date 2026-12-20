package com.aicode.feature.loghunter.data

import android.content.Context
import android.net.Uri
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.LogRecord
import com.aicode.feature.loghunter.hook.MediaStoreIo
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 日志仓库：读取 Hook 进程推回的日志，以及下载目录里的日志镜像。 */
object LogRepository {

    private fun bridgeRoot(ctx: Context): File = File(ctx.filesDir, "bridge")

    fun packages(ctx: Context): List<String> =
        bridgeRoot(ctx).listFiles()?.filter { it.isDirectory }?.map { it.name }?.sorted() ?: emptyList()

    fun dates(ctx: Context, pkg: String): List<String> =
        File(bridgeRoot(ctx), pkg).listFiles()
            ?.map { it.name.removeSuffix(".jsonl") }
            ?.sortedDescending() ?: emptyList()

    fun read(ctx: Context, pkg: String, date: String): List<LogRecord> {
        val f = File(File(bridgeRoot(ctx), pkg), "$date.jsonl")
        if (!f.exists()) return emptyList()
        val out = ArrayList<LogRecord>()
        try {
            f.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                runCatching { out.add(LogRecord.fromJson(JSONObject(line))) }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    /**
     * 读取某应用全部日志。
     * P2-6 修复：旧实现无条件全量解析入内存，大日志文件（数万行以上）在低端机上 OOM。
     * 现加 [limit] 上限（默认 5 万条），超出部分截断——正常调试场景远低于此，
     * 超限时优先保证不崩；需要全量请自行调大或走导出流程分文件处理。
     */
    fun readAll(ctx: Context, pkg: String, limit: Int = 50_000): List<LogRecord> {
        val out = ArrayList<LogRecord>()
        dates(ctx, pkg).forEach { d ->
            if (out.size >= limit) return@forEach
            val f = File(File(bridgeRoot(ctx), pkg), "$d.jsonl")
            runCatching {
                f.useLines { seq ->
                    seq.filter { it.isNotBlank() }.forEach { line ->
                        if (out.size < limit) {
                            runCatching { out.add(LogRecord.fromJson(JSONObject(line))) }
                        }
                    }
                }
            }
        }
        return out
    }

    /**
     * 统计单个日期文件的非空行数（流式，不构造对象）。
     * 日志页原来用 read().size 逐文件全量解析，大文件下主线程明显卡顿。
     */
    fun countFile(ctx: Context, pkg: String, date: String): Int {
        val f = File(File(bridgeRoot(ctx), pkg), "$date.jsonl")
        if (!f.exists()) return 0
        return runCatching {
            f.useLines { seq -> seq.count { it.isNotBlank() } }
        }.getOrDefault(0)
    }

    /**
     * 全量条数统计。
     * 历史缺陷（2.2.0 P1-5）：旧实现 f.readLines().size 把每个文件完整读进内存，
     * 首页 2 秒 ticker 反复触发导致主线程卡顿。现改为流式数行 + 短时缓存
     * （文件长度/修改时间未变则直接复用上次结果，跳过 IO）。
     */
    fun countAll(ctx: Context): Int {
        val now = System.currentTimeMillis()
        val key = cacheKeyOf(ctx)
        if (now - countCacheAt < 1500 && countCacheKey == key) return countCacheVal
        var n = 0
        packages(ctx).forEach { p ->
            File(bridgeRoot(ctx), p).listFiles()?.forEach { f ->
                n += runCatching {
                    f.useLines { seq -> seq.count { it.isNotBlank() } }
                }.getOrDefault(0)
            }
        }
        countCacheKey = key
        countCacheVal = n
        countCacheAt = now
        return n
    }

    private var countCacheKey: String = ""
    private var countCacheVal: Int = 0
    private var countCacheAt: Long = 0L

    private fun cacheKeyOf(ctx: Context): String {
        val sb = StringBuilder()
        packages(ctx).forEach { p ->
            File(bridgeRoot(ctx), p).listFiles()?.forEach { f ->
                sb.append(p).append('/').append(f.name).append(':').append(f.length()).append(';')
            }
        }
        return sb.toString()
    }

    /** 最近 limit 条：只读最新日期文件的末尾，流式保留尾部，不再全量解析（2.2.0 P2-6） */
    fun recent(ctx: Context, limit: Int = 3): List<LogRecord> {
        val out = ArrayList<LogRecord>()
        for (pkg in packages(ctx)) {
            val latest = dates(ctx, pkg).firstOrNull() ?: continue
            val f = File(File(bridgeRoot(ctx), pkg), "$latest.jsonl")
            val tail = ArrayList<LogRecord>()
            runCatching {
                f.useLines { seq ->
                    val deque = ArrayDeque<LogRecord>()
                    seq.filter { it.isNotBlank() }.forEach { line ->
                        runCatching { LogRecord.fromJson(JSONObject(line)) }
                            .getOrNull()?.let { rec ->
                                deque.addLast(rec)
                                if (deque.size > limit) deque.removeFirst()
                            }
                    }
                    tail.addAll(deque)
                }
            }
            out.addAll(tail)
        }
        return out.sortedBy { it.timeMs }.takeLast(limit)
    }

    fun clear(ctx: Context, pkg: String): Boolean = try {
        File(bridgeRoot(ctx), pkg).deleteRecursively()
        true
    } catch (_: Throwable) {
        false
    }

    fun clearAll(ctx: Context): Boolean = try {
        bridgeRoot(ctx).deleteRecursively()
        true
    } catch (_: Throwable) {
        false
    }

    // ===== 下载目录镜像 =====

    fun mirrorFiles(ctx: Context): List<Pair<String, Uri>> = MediaStoreIo.list(ctx, Const.MIRROR_ROOT)

    /**
     * 读下载目录镜像文本。
     * P1-2：Android 10+ 主程序读不到目标应用写的 Downloads 文件，
     * 原生 MediaStore 失败时回退到 SAF 授权树读取。
     */
    fun mirrorText(ctx: Context, name: String): String? =
        MediaStoreIo.readText(ctx, Const.MIRROR_ROOT, name) ?: SafBus.readText(ctx, name)

    /** 导出为文本文件，返回文件与内容 */
    fun exportFile(ctx: Context, name: String, records: List<LogRecord>, format: String): File {
        val dir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        val file = File(dir, name)
        val sb = StringBuilder()
        records.forEach { sb.append(it.format(format)) }
        file.writeText(sb.toString())
        return file
    }

    fun exportZip(ctx: Context, name: String, records: List<LogRecord>, format: String): File {
        val dir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        val zip = File(dir, name)
        val sb = StringBuilder()
        records.forEach { sb.append(it.format(format)) }
        java.util.zip.ZipOutputStream(java.io.FileOutputStream(zip)).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry(name.removeSuffix(".zip") + ".txt"))
            zos.write(sb.toString().toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return zip
    }

    fun stamp(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())
}
