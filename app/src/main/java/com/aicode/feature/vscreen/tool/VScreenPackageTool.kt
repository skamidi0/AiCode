package com.aicode.feature.vscreen.tool

import android.content.Context
import android.content.pm.PackageManager
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.vscreen.backend.ApkCacheManager
import com.aicode.feature.vscreen.backend.PackageNameValidator
import com.aicode.feature.vscreen.backend.VScreenChannelRequest
import com.aicode.feature.vscreen.backend.VScreenChannelResult
import com.aicode.feature.vscreen.backend.VScreenChannelStrategy
import com.aicode.feature.vscreen.backend.VScreenPackageChannelRouter
import com.aicode.feature.vscreen.backend.VScreenPackageTaskStore
import com.aicode.feature.vscreen.data.VScreenSettingsRepository
import com.aicode.feature.vscreen.domain.VScreenPackageAction
import com.aicode.feature.vscreen.domain.VScreenSessionManager
import com.aicode.feature.vscreen.domain.VScreenPackageTask
import com.aicode.feature.vscreen.domain.VScreenPackageTaskStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.UUID
import javax.inject.Inject

/**
 * 虚拟屏包管理工具：列出已安装应用、安装 APK、卸载应用、查询任务状态、维护黑白名单。
 *
 * 安全红线（与报告 §6.5 对齐）：
 * - 安装 / 卸载每次调用都经过 [ToolPermissionManager.awaitApproval] 高危审批；
 * - 不支持「始终允许」：审批请求 [PendingToolPermission.rememberablePatterns] 置空；
 *   即使返回 [PermissionChoice.ALWAYS]，本工具也只按本次处理，不写任何持久化授权；
 * - 用户拒绝时返回 [ToolResult.Error]，错误码 `USER_REJECTED`，且不创建安装会话、
 *   不写 pm 命令、不拉起安装 / 卸载器；审计日志仍记录被拒请求；
 * - 保护名单包禁止卸载；包名正则校验；Shell 命令由通道内部生成，模型只给结构化字段。
 *
 * 接线说明（后续统一注册，本期不改 AgentModule / ToolRegistry / Manifest）：
 * 在 `AgentModule.provideToolRegistry` 中注入本工具后调用：
 * `register("VScreenPackage", vscreenPackageTool)`。
 */
class VScreenPackageTool @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val permissionManager: ToolPermissionManager,
    private val settingsRepository: VScreenSettingsRepository,
    private val router: VScreenPackageChannelRouter,
    private val taskStore: VScreenPackageTaskStore,
    private val apkCacheManager: ApkCacheManager,
    private val sessionManager: VScreenSessionManager
) : AgentTool() {

    override val name = "VScreenPackage"

    override val description =
        "虚拟屏包管理：list_packages 列出已安装应用；install_apk 审批后安装 APK；" +
            "uninstall_package 审批后卸载应用；package_task_status 查询安装/卸载进度与结果；" +
            "block_package 加入黑名单；allow_package 移出黑名单。安装与卸载每次都需用户逐次确认，不记忆授权。"

    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS, ToolCapability.EXTERNAL_TOOL)

    /**
     * 当前副屏 displayId。后续由虚拟屏会话控制器接线注入；未就绪时系统安装器通道返回
     * `DISPLAY_MISMATCH`，避免安装器落到主屏。
     */
    @Volatile
    var vscreenDisplayId: Int = -1

    /** 系统安装器任务对应的缓存 APK（Shell 通道成功后立即清理；安装器界面确认前保留）。 */
    private val stagedApks = mutableMapOf<String, File>()
    private val stagedLock = Any()

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "包管理动作：list_packages / install_apk / uninstall_package / package_task_status / block_package / allow_package",
            required = true,
            enum = listOf(
                ACTION_LIST, ACTION_INSTALL, ACTION_UNINSTALL, ACTION_TASK_STATUS,
                ACTION_BLOCK, ACTION_ALLOW
            )
        ),
        "third_party_only" to ToolParameter(
            name = "third_party_only",
            type = ParameterType.BOOLEAN,
            description = "list_packages：仅列出第三方应用（过滤系统应用）。默认 true。",
            required = false
        ),
        "include_disabled" to ToolParameter(
            name = "include_disabled",
            type = ParameterType.BOOLEAN,
            description = "list_packages：是否包含已停用应用。默认 false。",
            required = false
        ),
        "apk_uri" to ToolParameter(
            name = "apk_uri",
            type = ParameterType.STRING,
            description = "install_apk：APK 的内容 URI（与 apk_path 二选一）。",
            required = false
        ),
        "apk_path" to ToolParameter(
            name = "apk_path",
            type = ParameterType.STRING,
            description = "install_apk：APK 的绝对路径（与 apk_uri 二选一）。",
            required = false
        ),
        "install_strategy" to ToolParameter(
            name = "install_strategy",
            type = ParameterType.STRING,
            description = "通道策略：auto / system / shizuku / root。默认 auto。",
            required = false,
            enum = listOf("auto", "system", "shizuku", "root")
        ),
        "package_name" to ToolParameter(
            name = "package_name",
            type = ParameterType.STRING,
            description = "uninstall_package / block_package / allow_package：目标包名。",
            required = false
        ),
        "task_id" to ToolParameter(
            name = "task_id",
            type = ParameterType.STRING,
            description = "package_task_status：查询的安装/卸载任务 id。",
            required = false
        ),
        "reason" to ToolParameter(
            name = "reason",
            type = ParameterType.STRING,
            description = "安装备注或卸载原因，仅写入审计日志，不参与命令拼接。",
            required = false
        )
    )

    private var sessionId: String = ""

    override suspend fun executeWithContext(args: Map<String, JsonElement>, agentContext: AgentContext): ToolResult {
        sessionId = agentContext.sessionId.orEmpty()
        return execute(args)
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val action = args.string(ARG_ACTION) ?: return error("缺少必需参数：action", "PACKAGE_INVALID")
        return when (action) {
            ACTION_LIST -> listPackages(args)
            ACTION_TASK_STATUS -> queryTaskStatus(args)
            ACTION_BLOCK -> blockPackage(args)
            ACTION_ALLOW -> allowPackage(args)
            ACTION_INSTALL -> installApk(args)
            ACTION_UNINSTALL -> uninstallPackage(args)
            else -> error("未知动作：$action", "UNKNOWN_ACTION")
        }
    }

    // ── list_packages ──────────────────────────────────────────────

    private fun listPackages(args: Map<String, JsonElement>): ToolResult {
        val thirdPartyOnly = args.boolean(ARG_THIRD_PARTY_ONLY) ?: true
        val includeDisabled = args.boolean(ARG_INCLUDE_DISABLED) ?: false

        val pm = context.packageManager
        val apps = runCatching {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
        }.getOrElse {
            return error("读取已安装应用列表失败：${it.message}", "PACKAGE_NOT_FOUND")
        }

        val entries = apps.mapNotNull { app ->
            val enabled = app.enabled
            if (!includeDisabled && !enabled) return@mapNotNull null
            val isSystem = (app.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
            if (thirdPartyOnly && isSystem) return@mapNotNull null
            val label = runCatching { app.loadLabel(pm).toString() }.getOrDefault(app.packageName)
            JsonObject(
                mapOf(
                    "package_name" to JsonPrimitive(app.packageName),
                    "label" to JsonPrimitive(label),
                    "system" to JsonPrimitive(isSystem),
                    "enabled" to JsonPrimitive(enabled),
                    "protected" to JsonPrimitive(PackageNameValidator.isProtected(app.packageName)),
                    "denied" to JsonPrimitive(settingsRepository.isPackageDenied(app.packageName))
                )
            )
        }

        return ToolResult.Success(
            JsonObject(mapOf("packages" to JsonArray(entries), "count" to JsonPrimitive(entries.size)))
        )
    }

    // ── package_task_status ─────────────────────────────────────────

    private fun queryTaskStatus(args: Map<String, JsonElement>): ToolResult {
        val taskId = args.string(ARG_TASK_ID)
            ?: return error("缺少必需参数：task_id", "PACKAGE_INVALID")
        val task = taskStore.get(taskId) ?: return error("任务不存在：$taskId", "TASK_NOT_FOUND")
        return ToolResult.Success(JsonObject(taskToJson(task)))
    }

    // ── block / allow ───────────────────────────────────────────────

    private suspend fun blockPackage(args: Map<String, JsonElement>): ToolResult {
        val pkg = validatedPackage(args) ?: return error("包名非法或为空", "PACKAGE_INVALID")
        if (PackageNameValidator.isProtected(pkg)) {
            return error("受保护包名不允许加入黑名单：$pkg", "PACKAGE_PROTECTED")
        }
        if (!settingsRepository.canAllowPackage(pkg)) {
            return error("支付、银行、券商、短信、电话类应用默认禁止，不可加入白名单：$pkg", "PACKAGE_PROTECTED")
        }
        settingsRepository.addDenyPackage(pkg)
        return ToolResult.Success(JsonObject(mapOf("package_name" to JsonPrimitive(pkg), "blocked" to JsonPrimitive(true))))
    }

    private suspend fun allowPackage(args: Map<String, JsonElement>): ToolResult {
        val pkg = validatedPackage(args) ?: return error("包名非法或为空", "PACKAGE_INVALID")
        if (!settingsRepository.canAllowPackage(pkg)) {
            return error("支付、银行、券商、短信、电话类应用默认禁止，不可加入白名单：$pkg", "PACKAGE_PROTECTED")
        }
        settingsRepository.removeDenyPackage(pkg)
        settingsRepository.addAllowPackage(pkg)
        return ToolResult.Success(JsonObject(mapOf("package_name" to JsonPrimitive(pkg), "allowed" to JsonPrimitive(true))))
    }

    // ── install_apk ────────────────────────────────────────────────

    private suspend fun installApk(args: Map<String, JsonElement>): ToolResult {
        val strategy = VScreenChannelStrategy.fromName(args.string(ARG_STRATEGY) ?: "auto")
        val reason = args.string(ARG_REASON).orEmpty()

        val sourcePath = args.string(ARG_APK_PATH)
        val sourceUri = args.string(ARG_APK_URI)
        // 本期文件附件落地后由上层转为本地路径；URI 来源仅记录为审计摘要。
        val localPath: String = sourcePath?.takeIf { it.isNotBlank() }
            ?: sourceUri?.takeIf { it.isNotBlank() }
            ?: return error("install_apk 必须提供 apk_path 或 apk_uri", "PACKAGE_INVALID")

        val staged = apkCacheManager.stage(localPath)
            ?: return error("APK 文件不存在、不可读或复制到缓存失败：$localPath", "INSTALL_FAILED")

        val packageName = readArchivePackageName(staged) ?: ""
        val versionName = readArchiveVersionName(staged) ?: "未知版本"
        val taskId = UUID.randomUUID().toString()
        val strategyName = settingsRepository.snapshot.backend.let { router.mapPreference(it) }

        syncDisplayId()
        val task = taskStore.createPending(
            taskId = taskId,
            action = VScreenPackageAction.INSTALL_APK,
            packageName = packageName,
            packageLabel = packageName.ifBlank { staged.name },
            source = localPath,
            backend = strategyName.name,
            reason = reason,
            sessionId = sessionId,
            version = versionName
        )
        synchronized(stagedLock) { stagedApks[taskId] = staged }

        val approval = awaitApproval(task, VScreenPackageAction.INSTALL_APK, packageName, versionName, localPath, strategyName)
        if (approval == ApprovalOutcome.REJECTED) {
            taskStore.markRejected(taskId, sessionId)
            releaseStaged(taskId)
            return rejectedResult(taskId)
        }

        taskStore.markApproved(taskId, VScreenPackageTaskStatus.INSTALLING)

        val request = VScreenChannelRequest(
            action = VScreenPackageAction.INSTALL_APK,
            packageName = packageName,
            cachedApk = staged,
            source = localPath,
            vscreenDisplayId = vscreenDisplayId,
            reason = reason
        )
        val channelResult = router.dispatch(request, strategy)
        return handleChannelResult(taskId, channelResult, keepStagedOnStarted = true)
    }

    // ── uninstall_package ───────────────────────────────────────────

    private suspend fun uninstallPackage(args: Map<String, JsonElement>): ToolResult {
        val pkg = args.string(ARG_PACKAGE_NAME)
            ?: return error("缺少必需参数：package_name", "PACKAGE_INVALID")
        val reason = args.string(ARG_REASON).orEmpty()
        val strategy = VScreenChannelStrategy.fromName(args.string(ARG_STRATEGY) ?: "auto")

        if (!PackageNameValidator.isValid(pkg)) {
            return error("包名非法或为空：$pkg", "PACKAGE_INVALID")
        }
        if (PackageNameValidator.isProtected(pkg)) {
            return error("受保护包名禁止卸载：$pkg", "PACKAGE_PROTECTED")
        }
        if (!packageInstalled(pkg)) {
            return error("目标应用未安装：$pkg", "PACKAGE_NOT_FOUND")
        }

        val taskId = UUID.randomUUID().toString()
        val strategyName = router.mapPreference(settingsRepository.snapshot.backend)
        syncDisplayId()
        taskStore.createPending(
            taskId = taskId,
            action = VScreenPackageAction.UNINSTALL_PACKAGE,
            packageName = pkg,
            packageLabel = pkg,
            source = "",
            backend = strategyName.name,
            reason = reason,
            sessionId = sessionId
        )

        val approval = awaitApproval(taskStore.get(taskId)!!, VScreenPackageAction.UNINSTALL_PACKAGE, pkg, "", "", strategyName)
        if (approval == ApprovalOutcome.REJECTED) {
            taskStore.markRejected(taskId, sessionId)
            return rejectedResult(taskId)
        }

        taskStore.markApproved(taskId, VScreenPackageTaskStatus.UNINSTALLING)

        val request = VScreenChannelRequest(
            action = VScreenPackageAction.UNINSTALL_PACKAGE,
            packageName = pkg,
            cachedApk = null,
            source = "",
            vscreenDisplayId = vscreenDisplayId,
            reason = reason
        )
        val channelResult = router.dispatch(request, strategy)
        return handleChannelResult(taskId, channelResult, keepStagedOnStarted = false)
    }

    // ── 审批流程 ─────────────────────────────────────────────────────

    private fun syncDisplayId() {
        vscreenDisplayId = sessionManager.currentRecord().displayId
    }

    private enum class ApprovalOutcome { APPROVED, REJECTED }

    private suspend fun awaitApproval(
        task: VScreenPackageTask,
        action: VScreenPackageAction,
        packageName: String,
        version: String,
        source: String,
        strategy: VScreenChannelStrategy
    ): ApprovalOutcome {
        val title = if (action == VScreenPackageAction.INSTALL_APK) "确认安装应用" else "确认卸载应用"
        val summary = buildString {
            append("目标包：").append(packageName.ifBlank { "未知（APK 解析中）" })
            append("\n版本/来源：").append(version)
            if (source.isNotBlank()) append("（$source）")
            append("\n执行通道：").append(strategy.label)
            append("\n任务 ID：").append(task.taskId)
        }
        val details = buildString {
            append("本次为高危包管理操作，仅放行本次调用，不记忆授权。")
            append("\n动作：").append(if (action == VScreenPackageAction.INSTALL_APK) "安装 APK" else "卸载应用")
            append("\n风险：卸载后应用数据将被移除；安装来源需自行确认可信。")
        }

        // rememberablePatterns 置空：UI 禁用「始终允许」；ALWAYS 返回也只按本次处理。
        val request = PendingToolPermission(
            id = task.taskId,
            toolName = name,
            title = title,
            summary = summary,
            details = details,
            argsPreview = summary,
            rememberablePatterns = emptyList(),
            rememberDisabledReason = "安装/卸载属于高危操作，禁止始终允许",
            sessionId = sessionId
        )
        val choice = permissionManager.awaitApproval(request)
        return if (choice == PermissionChoice.REJECT) ApprovalOutcome.REJECTED else ApprovalOutcome.APPROVED
    }

    private fun rejectedResult(taskId: String): ToolResult {
        val task = taskStore.get(taskId)
        return ToolResult.Error(
            message = "用户拒绝了本次${if (task?.action == VScreenPackageAction.INSTALL_APK) "安装" else "卸载"}请求",
            code = "USER_REJECTED"
        )
    }

    // ── 通道结果映射 ─────────────────────────────────────────────────

    private suspend fun handleChannelResult(
        taskId: String,
        result: VScreenChannelResult,
        keepStagedOnStarted: Boolean
    ): ToolResult {
        when (result) {
            is VScreenChannelResult.Started -> {
                taskStore.markStarted(taskId, result.backend.name, result.detail)
                if (!keepStagedOnStarted) releaseStaged(taskId)
                val task = taskStore.get(taskId)!!
                return ToolResult.Success(JsonObject(taskToJson(task) + ("detail" to JsonPrimitive(result.detail))))
            }
            is VScreenChannelResult.Unavailable -> {
                taskStore.markFinished(taskId, succeeded = false, errorCode = "CAPABILITY_UNAVAILABLE", detail = result.reason)
                releaseStaged(taskId)
                return error(result.reason, "CAPABILITY_UNAVAILABLE")
            }
            is VScreenChannelResult.Failed -> {
                taskStore.markFinished(taskId, succeeded = false, errorCode = result.errorCode, detail = result.detail)
                releaseStaged(taskId)
                return error(result.detail, result.errorCode)
            }
        }
    }

    private fun releaseStaged(taskId: String) {
        synchronized(stagedLock) {
            stagedApks.remove(taskId)?.let { apkCacheManager.cleanup(it) }
        }
    }

    // ── 辅助 ─────────────────────────────────────────────────────────

    private fun validatedPackage(args: Map<String, JsonElement>): String? {
        val pkg = args.string(ARG_PACKAGE_NAME)?.trim().orEmpty()
        return if (PackageNameValidator.isValid(pkg)) pkg else null
    }

    private fun packageInstalled(pkg: String): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo(pkg, 0)
            true
        }.getOrDefault(false)
    }

    private fun readArchivePackageName(apk: File): String? = runCatching {
        val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
        info?.packageName
    }.getOrNull()

    private fun readArchiveVersionName(apk: File): String? = runCatching {
        val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
        info?.versionName
    }.getOrNull()

    private fun taskToJson(task: VScreenPackageTask): Map<String, JsonElement> = mapOf(
        "task_id" to JsonPrimitive(task.taskId),
        "action" to JsonPrimitive(task.action.name),
        "package_name" to JsonPrimitive(task.packageName),
        "package_label" to JsonPrimitive(task.packageLabel),
        "source" to JsonPrimitive(task.source),
        "backend" to JsonPrimitive(task.backend),
        "status" to JsonPrimitive(task.status.name),
        "approved" to JsonPrimitive(task.approved),
        "reason" to JsonPrimitive(task.reason),
        "created_at" to JsonPrimitive(task.createdAt),
        "finished_at" to JsonPrimitive(task.finishedAt),
        "error" to JsonPrimitive(task.errorMessage)
    )

    private fun error(message: String, code: String): ToolResult.Error =
        ToolResult.Error(message = message, code = code)

    private fun Map<String, JsonElement>.string(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private fun Map<String, JsonElement>.boolean(key: String): Boolean? =
        this[key]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()

    private val VScreenChannelStrategy.label: String
        get() = when (this) {
            VScreenChannelStrategy.AUTO -> "自动（Root → Shizuku → 系统安装器）"
            VScreenChannelStrategy.SYSTEM -> "系统安装/卸载器（副屏路由）"
            VScreenChannelStrategy.SHIZUKU -> "Shizuku Shell"
            VScreenChannelStrategy.ROOT -> "Root Shell"
        }

    companion object {
        const val ACTION_LIST = "list_packages"
        const val ACTION_INSTALL = "install_apk"
        const val ACTION_UNINSTALL = "uninstall_package"
        const val ACTION_TASK_STATUS = "package_task_status"
        const val ACTION_BLOCK = "block_package"
        const val ACTION_ALLOW = "allow_package"

        private const val ARG_ACTION = "action"
        private const val ARG_THIRD_PARTY_ONLY = "third_party_only"
        private const val ARG_INCLUDE_DISABLED = "include_disabled"
        private const val ARG_APK_URI = "apk_uri"
        private const val ARG_APK_PATH = "apk_path"
        private const val ARG_STRATEGY = "install_strategy"
        private const val ARG_PACKAGE_NAME = "package_name"
        private const val ARG_TASK_ID = "task_id"
        private const val ARG_REASON = "reason"
    }
}
