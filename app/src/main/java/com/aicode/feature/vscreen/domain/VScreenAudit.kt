package com.aicode.feature.vscreen.domain

import android.content.Context
import com.aicode.core.util.FileLogger
import org.json.JSONObject
import java.io.File
import java.io.FileWriter
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 审计动作分类，配合 [VScreenAuditEntry.packageName] 定位高危操作。
 */
enum class VScreenAuditAction {
    SESSION_START,
    SESSION_STOP,
    SESSION_ERROR,
    TAKEOVER,
    RELEASE_TAKEOVER,
    LAUNCH_APP,
    TASK_QUERY,
    CAPTURE_FRAME,
    INPUT_INJECT,
    PACKAGE_INSTALL,
    PACKAGE_UNINSTALL,
    PACKAGE_BLOCK,
    PACKAGE_ALLOW
}

/** 操作结果；失败时错误码见 [VScreenAuditEntry.errorCode]。 */
enum class VScreenAuditResult {
    SUCCEEDED,
    REJECTED,
    FAILED,
    SKIPPED
}

/**
 * 一次虚拟屏审计记录。
 *
 * 只记录时间、会话、后端、包名、动作、通道、结果与错误码；禁止写入密码、文本输入内容、
 * 节点私敏字段等载荷（由调用层保证，模型输入不落审计表）。
 */
data class VScreenAuditEntry(
    val timestampMs: Long,
    val sessionId: String,
    /** 后端类型名称（ROOT / SHIZUKU / NONE），与后端枚举同名；审计层不反向依赖 backend 包。 */
    val backendType: String,
    val packageName: String?,
    val action: VScreenAuditAction,
    /** 执行通道，如 IN_PROCESS / SHIZUKU_SHELL / ROOT_SHELL / SYSTEM_INSTALLER。 */
    val channel: String,
    val result: VScreenAuditResult,
    val errorCode: VScreenErrorCode? = null,
    /** 非敏感补充说明；不得包含输入文本或凭证。 */
    val detail: String = ""
)

/**
 * 线程安全的内存审计记录器；后续需要落盘时在本类内追加持久化实现即可，调用方接口不变。
 *
 * 记录采用有界队列，只保留最近 [MAX_ENTRIES] 条，防止长会话内存无限增长。
 */
@Singleton
class VScreenAuditRecorder @Inject constructor(
    @ApplicationContext private val context: Context
) {

    private val entries = ArrayDeque<VScreenAuditEntry>()
    private val sequence = AtomicLong(0L)
    private val auditFile = context.filesDir?.let { File(it, "vscreen/audit.jsonl") }

    init {
        loadPersisted()
    }

    /** 追加一条记录；内部复制快照，调用方后续修改入参不影响已落记录。方法线程安全，可在非协程路径调用。 */
    fun record(
        sessionId: String,
        backendType: String,
        packageName: String?,
        action: VScreenAuditAction,
        channel: String,
        result: VScreenAuditResult,
        errorCode: VScreenErrorCode? = null,
        detail: String = "",
        timestampMs: Long = System.currentTimeMillis()
    ) {
        val entry = VScreenAuditEntry(
            timestampMs = timestampMs,
            sessionId = sessionId,
            backendType = backendType,
            packageName = packageName?.trim()?.takeIf { it.isNotEmpty() },
            action = action,
            channel = channel,
            result = result,
            errorCode = errorCode,
            detail = detail.take(DETAIL_MAX_LENGTH)
        )
        synchronized(entries) {
            entries.addLast(entry)
            while (entries.size > MAX_ENTRIES) entries.removeFirst()
        }
        sequence.incrementAndGet()
        persist(entry)
        FileLogger.d(TAG, "audit ${action.name} result=${result.name} session=$sessionId pkg=${entry.packageName}")
    }

    /** 当前审计记录的不可变副本，按时间先后排列。 */
    fun snapshot(): List<VScreenAuditEntry> = synchronized(entries) { entries.toList() }

    /** 当前记录条数（便于诊断与测试断言）。 */
    fun size(): Int = synchronized(entries) { entries.size }

    /** 清空记录（不含敏感内容时使用；测试与重置路径调用）。 */
    fun clear() = synchronized(entries) {
        entries.clear()
        runCatching { auditFile?.delete() }
    }

    private fun persist(entry: VScreenAuditEntry) {
        val file = auditFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val json = JSONObject().apply {
                put("timestampMs", entry.timestampMs)
                put("sessionId", entry.sessionId)
                put("backendType", entry.backendType)
                put("packageName", entry.packageName)
                put("action", entry.action.name)
                put("channel", entry.channel)
                put("result", entry.result.name)
                put("errorCode", entry.errorCode?.name)
                put("detail", entry.detail)
            }
            FileWriter(file, true).use { writer ->
                writer.append(json.toString()).append('\n')
            }
        }.onFailure { FileLogger.w(TAG, "audit persist failed: ${it.message}") }
    }

    private fun loadPersisted() {
        val file = auditFile ?: return
        runCatching {
            if (!file.isFile) return@runCatching
            file.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                val json = JSONObject(line)
                val entry = VScreenAuditEntry(
                    timestampMs = json.optLong("timestampMs"),
                    sessionId = json.optString("sessionId"),
                    backendType = json.optString("backendType"),
                    packageName = json.optString("packageName").ifBlank { null },
                    action = VScreenAuditAction.valueOf(json.optString("action")),
                    channel = json.optString("channel"),
                    result = VScreenAuditResult.valueOf(json.optString("result")),
                    errorCode = json.optString("errorCode").takeIf { it.isNotBlank() }
                        ?.let { VScreenErrorCode.valueOf(it) },
                    detail = json.optString("detail")
                )
                synchronized(entries) {
                    entries.addLast(entry)
                    while (entries.size > MAX_ENTRIES) entries.removeFirst()
                }
            }
        }.onFailure { FileLogger.w(TAG, "audit load failed: ${it.message}") }
    }

    private companion object {
        const val TAG = "VScreenAudit"
        const val MAX_ENTRIES = 500
        const val DETAIL_MAX_LENGTH = 240
    }
}
