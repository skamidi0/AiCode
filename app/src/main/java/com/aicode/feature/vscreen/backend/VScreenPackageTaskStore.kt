package com.aicode.feature.vscreen.backend

import android.content.Context
import com.aicode.feature.vscreen.domain.VScreenPackageAction
import com.aicode.feature.vscreen.domain.VScreenPackageTask
import com.aicode.feature.vscreen.domain.VScreenPackageTaskStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONObject
import java.io.File
import java.io.FileWriter
import javax.inject.Inject
import javax.inject.Singleton

private const val MAX_DETAIL_CHARS = 300

/**
 * 内存任务记录器：持有安装 / 卸载任务的状态流转与审计条目。
 *
 * 本期只在内存保存；后续如需跨进程 / 重启恢复，可在此基础上落盘（DataStore / DB），
 * 对外查询接口保持不变。所有状态变更集中在本类，Tool 与通道不直接修改任务记录。
 */
@Singleton
class VScreenPackageTaskStore @Inject constructor(
    @ApplicationContext private val context: Context
) {

    private val lock = Any()
    private val tasks = LinkedHashMap<String, VScreenPackageTask>()
    private val auditLog = mutableListOf<VScreenPackageAuditEntry>()
    private val auditFile = context.filesDir?.let { File(it, "vscreen/package-audit.jsonl") }

    /** 创建待审批任务（审批未完成前状态为 APPROVAL_REQUIRED，通道不得受理）。 */
    fun createPending(
        taskId: String,
        action: VScreenPackageAction,
        packageName: String,
        packageLabel: String,
        source: String,
        backend: String,
        reason: String,
        sessionId: String,
        version: String = ""
    ): VScreenPackageTask = synchronized(lock) {
        val task = VScreenPackageTask(
            taskId = taskId,
            action = action,
            packageName = packageName,
            packageLabel = packageLabel,
            source = source,
            backend = backend,
            status = VScreenPackageTaskStatus.APPROVAL_REQUIRED,
            approved = false,
            reason = reason,
            createdAt = System.currentTimeMillis()
        )
        tasks[taskId] = task
        val detail = if (version.isNotBlank()) "version=$version" else ""
        appendAudit(taskId, action, packageName, backend, sessionId, "REQUESTED", null, detail)
        task
    }

    /** 审批被拒：状态置 REJECTED，不创建安装会话、不执行命令。 */
    fun markRejected(taskId: String, sessionId: String) {
        update(taskId) { current ->
            current.copy(
                status = VScreenPackageTaskStatus.REJECTED,
                approved = false,
                finishedAt = System.currentTimeMillis(),
                errorMessage = "USER_REJECTED"
            )
        }
        val current = taskOf(taskId)
        appendAudit(
            taskId,
            current?.action,
            current?.packageName,
            current?.backend,
            sessionId,
            "REJECTED",
            "USER_REJECTED",
            ""
        )
    }

    /** 审批通过：进入对应执行状态。 */
    fun markApproved(taskId: String, status: VScreenPackageTaskStatus) {
        update(taskId) { current -> current.copy(approved = true, status = status) }
    }

    /** 通道受理成功（安装器已拉起 / Shell 退出码 0）。 */
    fun markStarted(taskId: String, backend: String, detail: String) {
        update(taskId) { current -> current.copy(backend = backend, status = runningStatus(current.action)) }
        val current = taskOf(taskId)
        appendAudit(
            taskId,
            current?.action,
            current?.packageName,
            backend,
            "",
            "STARTED",
            null,
            detail
        )
    }

    /** 任务终态：成功 / 失败。 */
    fun markFinished(taskId: String, succeeded: Boolean, errorCode: String?, detail: String) {
        update(taskId) { current ->
            current.copy(
                status = if (succeeded) VScreenPackageTaskStatus.SUCCEEDED else VScreenPackageTaskStatus.FAILED,
                finishedAt = System.currentTimeMillis(),
                errorMessage = errorCode
            )
        }
        val current = taskOf(taskId)
        appendAudit(
            taskId,
            current?.action,
            current?.packageName,
            current?.backend,
            "",
            if (succeeded) "SUCCEEDED" else "FAILED",
            errorCode,
            detail
        )
    }

    fun get(taskId: String): VScreenPackageTask? = synchronized(lock) { tasks[taskId] }

    fun listAll(): List<VScreenPackageTask> = synchronized(lock) { tasks.values.toList() }

    /** 审计日志快照；只记录结构化字段，不记录密码 / 敏感输入。 */
    fun auditSnapshot(): List<VScreenPackageAuditEntry> = synchronized(lock) { auditLog.toList() }

    private fun update(taskId: String, transform: (VScreenPackageTask) -> VScreenPackageTask) {
        synchronized(lock) {
            tasks[taskId]?.let { tasks[taskId] = transform(it) }
        }
    }

    private fun taskOf(taskId: String): VScreenPackageTask? = synchronized(lock) { tasks[taskId] }

    private fun runningStatus(action: VScreenPackageAction): VScreenPackageTaskStatus =
        when (action) {
            VScreenPackageAction.INSTALL_APK -> VScreenPackageTaskStatus.INSTALLING
            VScreenPackageAction.UNINSTALL_PACKAGE -> VScreenPackageTaskStatus.UNINSTALLING
        }

    private fun appendAudit(
        taskId: String,
        action: VScreenPackageAction?,
        packageName: String?,
        backend: String?,
        sessionId: String,
        phase: String,
        errorCode: String?,
        detail: String
    ) {
        val entry = VScreenPackageAuditEntry(
            taskId = taskId,
            timestamp = System.currentTimeMillis(),
            sessionId = sessionId,
            action = action?.name ?: "UNKNOWN",
            packageName = packageName ?: "",
            backend = backend ?: "",
            phase = phase,
            errorCode = errorCode,
            detail = detail.take(MAX_DETAIL_CHARS)
        )
        synchronized(lock) { auditLog.add(entry) }
        persist(entry)
    }

    private fun persist(entry: VScreenPackageAuditEntry) {
        val file = auditFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val json = JSONObject().apply {
                put("taskId", entry.taskId)
                put("timestamp", entry.timestamp)
                put("sessionId", entry.sessionId)
                put("action", entry.action)
                put("packageName", entry.packageName)
                put("backend", entry.backend)
                put("phase", entry.phase)
                put("errorCode", entry.errorCode)
                put("detail", entry.detail)
            }
            FileWriter(file, true).use { writer ->
                writer.append(json.toString()).append('\n')
            }
        }
    }
}

/**
 * 单条审计记录：时间戳、会话 id、动作、目标包名、通道、阶段、错误码、详情。
 * 不保存 APK 原始字节、密码或模型自由文本中的敏感输入。
 */
data class VScreenPackageAuditEntry(
    val taskId: String,
    val timestamp: Long,
    val sessionId: String,
    val action: String,
    val packageName: String,
    val backend: String,
    val phase: String,
    val errorCode: String?,
    val detail: String
)
