package com.aicode.feature.loghunter.common

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 一条日志记录。
 * 该类同时被主程序与 Hook 进程使用，禁止引用 androidx / 资源。
 */
data class LogRecord(
    var timeMs: Long = System.currentTimeMillis(),
    var level: String = "D",
    var pkg: String = "",
    var process: String = "",
    var pid: Int = 0,
    var tid: Int = 0,
    var thread: String = "",
    var className: String = "",
    var methodName: String = "",
    var signature: String = "",
    var params: String = "",
    var result: String = "",
    var throwable: String = "",
    var stack: String = "",
    var costMs: Long = -1,
    /** METHOD / CTOR / CLINIT / FIELD / CRASH / INFO */
    var kind: String = "METHOD",
    /**
     * 3.0 采集通道：dex = Java 层方法日志（默认）；so = native 层库活动日志（需手动开启）。
     * dex 与 so 彻底分离：各自独立目录、独立文件、独立命名。
     */
    var channel: String = Const.CHANNEL_DEX,
    /** 高级功能：调用链重建。本次进入的唯一 ID（同一进入/退出共用） */
    var callId: Long = 0L,
    /** 高级功能：调用链重建。父调用（同线程栈上一帧）的 callId，0 = 顶层 */
    var parentCallId: Long = 0L,
    /** 高级功能：调用链重建。调用深度（0 = 顶层） */
    var depth: Int = 0
) {

    /** 唯一签名，用于屏蔽/聚焦规则 */
    fun key(): String = "$className#$methodName"

    fun tokens(): Map<String, String> = mapOf(
        "TIME" to time(TIME_FMT),
        "DATETIME" to time(DATE_TIME_FMT),
        "DATE" to time(DATE_FMT),
        "LEVEL" to level,
        "PACKAGE" to pkg,
        "PROCESS" to process,
        "PID" to pid.toString(),
        "TID" to tid.toString(),
        "THREAD" to thread,
        "CLASS" to className,
        "METHOD" to methodName,
        "SIGNATURE" to signature,
        "PARAMS" to params,
        "RESULT" to result,
        "THROW" to throwable,
        "STACK" to stack,
        "COST" to if (costMs >= 0) costMs.toString() else "-",
        "KIND" to kind,
        "CHANNEL" to channel,
        "LOCATION" to location()
    )

    fun location(): String = "$className.$methodName"

    /**
     * 按格式串渲染时间。
     *
     * 历史缺陷（P3-5，2.3.0 P5 未修）：旧实现每次调用都 new SimpleDateFormat，
     * 而 tokens()/oneLine() 每条记录要调用 3~4 次，高日志量下纯浪费。
     * 现在三种内置格式各持一个 ThreadLocal 实例（SimpleDateFormat 本身非线程安全，
     * 不能简单共享）；传入自定义格式串时退化为即时创建（调用方自保证频率）。
     */
    fun time(fmt: String): String = (formatter(fmt)).format(java.util.Date(timeMs))

    /** 按模板渲染；某行内所有占位符均为空时自动丢弃该行。 */
    fun format(template: String): String {
        val map = tokens()
        val sb = StringBuilder()
        template.split('\n').forEach { rawLine ->
            val names = TOKEN_REGEX.findAll(rawLine).map { it.groupValues[1] }.toList()
            if (names.isEmpty()) {
                sb.append(rawLine).append('\n')
                return@forEach
            }
            val allEmpty = names.all { map[it].isNullOrEmpty() }
            if (allEmpty) return@forEach
            var line = rawLine
            names.forEach { name ->
                val value = map[name] ?: ""
                line = line.replace("[$name]", value)
            }
            sb.append(line.trimEnd()).append('\n')
        }
        return sb.toString()
    }

    /** 面板/列表用的单行摘要 */
    fun oneLine(): String {
        val sb = StringBuilder()
        sb.append(time(TIME_FMT)).append(' ')
        sb.append(className.substringAfterLast('.')).append('.').append(methodName)
        if (params.isNotEmpty()) sb.append("  参数: ").append(params.replace('\n', ' '))
        if (result.isNotEmpty()) sb.append("  返回: ").append(result.replace('\n', ' '))
        if (throwable.isNotEmpty()) sb.append("  异常: ").append(throwable.replace('\n', ' '))
        if (costMs >= 0) sb.append("  耗时: ").append(costMs).append("ms")
        return sb.toString()
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("t", timeMs)
        put("lv", level)
        put("p", pkg)
        put("pr", process)
        put("pid", pid)
        put("tid", tid)
        put("th", thread)
        put("c", className)
        put("m", methodName)
        put("sg", signature)
        put("pa", params)
        put("r", result)
        put("e", throwable)
        put("st", stack)
        put("ms", costMs)
        put("k", kind)
        put("ch", channel)
        // 调用链字段：仅在开启时写入，保持与旧版 jsonl 的兼容（旧文件缺这三项，读回即 0）
        if (callId != 0L) {
            put("cid", callId)
            put("pcid", parentCallId)
            put("dp", depth)
        }
    }

    companion object {
        const val TIME_FMT = "HH:mm:ss.SSS"
        const val DATE_FMT = "yyyyMMdd"
        const val DATE_TIME_FMT = "yyyy-MM-dd HH:mm:ss.SSS"

        private val TOKEN_REGEX = Regex("\\[([A-Z]+)]")

        /** 三种内置格式的线程本地格式化器（P3-5） */
        private val TL_TIME = ThreadLocal.withInitial { SimpleDateFormat(TIME_FMT, Locale.CHINA) }
        private val TL_DATE = ThreadLocal.withInitial { SimpleDateFormat(DATE_FMT, Locale.CHINA) }
        private val TL_DATE_TIME = ThreadLocal.withInitial { SimpleDateFormat(DATE_TIME_FMT, Locale.CHINA) }

        private fun formatter(fmt: String): SimpleDateFormat = when (fmt) {
            TIME_FMT -> TL_TIME.get()
            DATE_FMT -> TL_DATE.get()
            DATE_TIME_FMT -> TL_DATE_TIME.get()
            else -> SimpleDateFormat(fmt, Locale.CHINA)
        }

        fun fromJson(o: JSONObject): LogRecord = LogRecord().apply {
            timeMs = o.optLong("t", System.currentTimeMillis())
            level = o.str("lv", "D")
            pkg = o.str("p", "")
            process = o.str("pr", "")
            pid = o.optInt("pid", 0)
            tid = o.optInt("tid", 0)
            thread = o.str("th", "")
            className = o.str("c", "")
            methodName = o.str("m", "")
            signature = o.str("sg", "")
            params = o.str("pa", "")
            result = o.str("r", "")
            throwable = o.str("e", "")
            stack = o.str("st", "")
            costMs = o.optLong("ms", -1)
            kind = o.str("k", "METHOD")
            channel = o.str("ch", Const.CHANNEL_DEX)
            callId = o.optLong("cid", 0L)
            parentCallId = o.optLong("pcid", 0L)
            depth = o.optInt("dp", 0)
        }

        fun info(pkg: String, process: String, text: String): LogRecord = LogRecord(
            level = "I", pkg = pkg, process = process,
            className = "日志猎手", methodName = text, kind = "INFO"
        )
    }
}
