package com.aicode.feature.loghunter.tool

import com.aicode.feature.loghunter.common.LogRecord
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 日志猎手 Agent 工具共用的参数解析与结果序列化辅助。
 * 纯 JVM 工具函数，不持有 Context；Context 由各工具控制器按调用传入。
 */
internal fun Map<String, JsonElement>.lhStr(key: String): String? =
    this[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

internal fun Map<String, JsonElement>.lhStrOrEmpty(key: String): String = lhStr(key).orEmpty()

internal fun Map<String, JsonElement>.lhBool(key: String, default: Boolean = false): Boolean {
    val raw = this[key]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase() ?: return default
    return raw == "true" || raw == "1" || raw == "yes" || raw == "on"
}

internal fun Map<String, JsonElement>.lhInt(key: String, default: Int): Int {
    val raw = this[key]?.jsonPrimitive?.contentOrNull?.trim() ?: return default
    return raw.toIntOrNull() ?: default
}

internal fun Map<String, JsonElement>.lhLong(key: String, default: Long): Long {
    val raw = this[key]?.jsonPrimitive?.contentOrNull?.trim() ?: return default
    return raw.toLongOrNull() ?: default
}

internal object LogHunterToolSupport {

    fun recordJson(r: LogRecord): JsonObject = JsonObject(
        mapOf(
            "timeMs" to JsonPrimitive(r.timeMs),
            "time" to JsonPrimitive(r.time(LogRecord.DATE_TIME_FMT)),
            "level" to JsonPrimitive(r.level),
            "pkg" to JsonPrimitive(r.pkg),
            "process" to JsonPrimitive(r.process),
            "pid" to JsonPrimitive(r.pid),
            "tid" to JsonPrimitive(r.tid),
            "thread" to JsonPrimitive(r.thread),
            "className" to JsonPrimitive(r.className),
            "methodName" to JsonPrimitive(r.methodName),
            "signature" to JsonPrimitive(r.signature),
            "params" to JsonPrimitive(r.params),
            "result" to JsonPrimitive(r.result),
            "throwable" to JsonPrimitive(r.throwable),
            "stack" to JsonPrimitive(r.stack),
            "costMs" to JsonPrimitive(r.costMs),
            "kind" to JsonPrimitive(r.kind),
            "channel" to JsonPrimitive(r.channel),
            "callId" to JsonPrimitive(r.callId),
            "parentCallId" to JsonPrimitive(r.parentCallId),
            "depth" to JsonPrimitive(r.depth)
        )
    )

    fun recordsJson(records: List<LogRecord>): JsonArray =
        JsonArray(records.map { recordJson(it) })

    fun lineListJson(lines: List<String>): JsonArray =
        JsonArray(lines.map { JsonPrimitive(it) })

    /** 把 RootDeploy / ApkInjector 回调里的逐行日志收集成字符串。 */
    fun logCollector(): Pair<(String) -> Unit, () -> List<String>> {
        val buffer = ArrayList<String>()
        val sink: (String) -> Unit = { buffer.add(it) }
        return sink to { buffer.toList() }
    }
}
