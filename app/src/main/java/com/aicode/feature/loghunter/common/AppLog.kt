package com.aicode.feature.loghunter.common

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 主程序错误日志（3.0 新增，对应用户「需要有报错日志看看是什么原因」的诉求）：
 *
 * · 写两份：`filesDir/主程序日志.txt`（滚动上限 1MB，超限保留后半段）+ Logcat（tag = 日志猎手）；
 * · 记录内容：未捕获异常（崩溃）、各 UI 流程的 try/catch 失败点、关键事件（启动、配置读写失败等）；
 * · 查看入口：主程序「设置 → 当前环境 → 查看主程序日志」，可复制分享；
 * · 只依赖平台 API（无 androidx），主程序与 Hook 进程都能用。
 */
object AppLog {

    private const val TAG = "日志猎手"
    const val FILE_NAME = "主程序日志.txt"
    private const val MAX_BYTES = 1024L * 1024

    private val writeLock = Any()
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.CHINA)

    @Volatile
    private var file: File? = null

    /** 在 Application.onCreate 里调用一次 */
    fun init(ctx: Context) {
        if (file != null) return
        synchronized(writeLock) {
            if (file == null) {
                file = File(ctx.applicationContext.filesDir, FILE_NAME)
            }
        }
    }

    fun i(msg: String) = write("I", msg, null)
    fun w(msg: String) = write("W", msg, null)
    fun e(msg: String, t: Throwable? = null) = write("E", msg, t)

    /** 带调用方标签的错误记录，方便定位是哪个流程出的问题 */
    fun e(tag: String, msg: String, t: Throwable? = null) = write("E", "[$tag] $msg", t)

    private fun write(level: String, msg: String, t: Throwable?) {
        val line = buildString {
            append(fmt.format(Date())).append(' ').append(level).append(' ').append(msg)
            if (t != null) {
                append(" | ").append(t.javaClass.name).append(": ").append(t.message)
                append('\n').append(t.stackTraceToString())
            }
        }
        runCatching {
            when (level) {
                "E" -> Log.e(TAG, msg, t)
                "W" -> Log.w(TAG, msg, t)
                else -> Log.i(TAG, msg)
            }
        }
        appendFile(line)
    }

    private fun appendFile(line: String) {
        val f = file ?: return
        runCatching {
            synchronized(writeLock) {
                if (f.length() > MAX_BYTES) rotate(f)
                f.appendText(line + "\n")
            }
        }
    }

    /** 超限时保留后半段，避免无限增长把用户存储撑满 */
    private fun rotate(f: File) {
        runCatching {
            val text = f.readText()
            val keep = if (text.length > MAX_BYTES / 2) text.takeLast((MAX_BYTES / 2).toInt()) else text
            f.writeText("---- 日志超过 1MB，更早的内容已截断 ----\n$keep")
        }.onFailure { runCatching { f.delete() } }
    }

    /** 读取全部日志文本（设置页展示用，文件有 1MB 上限，直接读不会 OOM） */
    fun read(): String = runCatching {
        file?.takeIf { it.exists() }?.readText()?.takeIf { it.isNotBlank() }
            ?: "（还没有主程序日志。出现卡死/无反应/失败时，这里会记录具体原因；重启主程序后异常也会追加在这里。）"
    }.getOrElse { "读取日志失败：$it" }

    fun path(ctx: Context): String =
        file?.absolutePath ?: File(ctx.applicationContext.filesDir, FILE_NAME).absolutePath
}
