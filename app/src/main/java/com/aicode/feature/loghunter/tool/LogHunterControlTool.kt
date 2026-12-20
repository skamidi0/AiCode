package com.aicode.feature.loghunter.tool

import android.content.Context
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.PrivilegedCommandGuard
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolCatalogMetadata
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.loghunter.common.Profile
import com.aicode.feature.loghunter.data.ApkInjector
import com.aicode.feature.loghunter.data.AppRepository
import com.aicode.feature.loghunter.data.ConfigStore
import com.aicode.feature.loghunter.data.DexScanner
import com.aicode.feature.loghunter.data.Env
import com.aicode.feature.loghunter.data.Framework
import com.aicode.feature.loghunter.data.RootDeploy
import com.aicode.feature.loghunter.data.RootShell
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import javax.inject.Inject

/**
 * 日志猎手（LogHunter）控制面 Agent 工具：配置读写、作用域管理、应用枚举、环境/框架自检、
 * Root 注入部署、Root shell 动作、离线 APK 注入与 DEX 方法扫描。
 *
 * 日志读取、导出、调用链与差异分析由 [LogHunterLogsTool] 负责；本工具不直接返回日志记录列表。
 */
class LogHunterControlTool @Inject constructor(
    @param:ApplicationContext private val context: Context
) : AgentTool() {

    override val name = "LogHunterControl"

    override val description =
        "日志猎手方法调用 Hook 全量控制工具。先调 action=help 获取动作目录与前置条件。" +
            "status/env/diagnose/bridge 查询 Root、Xposed/分身框架、桥接连通状态；" +
            "configGet/configImport/configReset/scopeList/scopeAdd/scopeRemove 读写全局配置与作用域；" +
            "appsList 枚举已安装应用；rootPrepare/rootEnable/rootDisable/rootStatus/rootRestart 部署并开关 Root 进程内注入；" +
            "shellExec/shellLaunch/shellRestart/shellForceStop/deviceInfo 执行 Root shell 辅助动作；" +
            "apkInject 离线向 APK 内插入打印与运行时 Hook；dexScan 离线解析 APK 的类与方法清单供精确挑选。"

    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)
    override val permissionPolicy = ToolPermissionPolicy.ASK

    override val metadata = ToolCatalogMetadata.metadataFor("LogHunterControl")

    private companion object {
        val ACTIONS = listOf(
            "help", "status", "env", "diagnose", "bridge",
            "configGet", "configImport", "configReset", "scopeList", "scopeAdd", "scopeRemove",
            "appsList",
            "rootPrepare", "rootEnable", "rootDisable", "rootStatus", "rootRestart",
            "shellExec", "shellLaunch", "shellRestart", "shellForceStop", "deviceInfo",
            "apkInject", "dexScan"
        )
    }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "控制动作；先调 help 获取目录与前置条件",
            required = true,
            enum = ACTIONS
        ),
        "package" to ToolParameter(
            name = "package",
            type = ParameterType.STRING,
            description = "目标应用包名；scopeAdd/scopeRemove/rootEnable/rootDisable/rootRestart/rootStatus/shellLaunch/shellRestart/shellForceStop 使用",
            required = false
        ),
        "jsonText" to ToolParameter(
            name = "jsonText",
            type = ParameterType.STRING,
            description = "configImport 的全局配置 JSON 文本（与 configGet 返回格式一致）",
            required = false
        ),
        "includeSystemApps" to ToolParameter(
            name = "includeSystemApps",
            type = ParameterType.BOOLEAN,
            description = "appsList 是否包含系统应用，默认 false",
            required = false
        ),
        "disableSelinux" to ToolParameter(
            name = "disableSelinux",
            type = ParameterType.BOOLEAN,
            description = "rootPrepare 是否在部署时临时 setenforce 0，默认 false",
            required = false
        ),
        "command" to ToolParameter(
            name = "command",
            type = ParameterType.STRING,
            description = "shellExec 执行的 Root shell 命令",
            required = false
        ),
        "apkPath" to ToolParameter(
            name = "apkPath",
            type = ParameterType.STRING,
            description = "apkInject 源 APK 路径；dexScan 时未提供 package 则作为待扫描 APK 路径",
            required = false
        ),
        "onlyOwn" to ToolParameter(
            name = "onlyOwn",
            type = ParameterType.BOOLEAN,
            description = "dexScan 是否只保留目标应用自身包名的类，默认 false",
            required = false
        ),
        "hideTrivial" to ToolParameter(
            name = "hideTrivial",
            type = ParameterType.BOOLEAN,
            description = "dexScan 是否过滤 getter/setter/生命周期等无业务价值方法，默认 true",
            required = false
        ),
        "minMethodSize" to ToolParameter(
            name = "minMethodSize",
            type = ParameterType.INTEGER,
            description = "dexScan 方法体最小指令数阈值，默认 3",
            required = false
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult = withContext(Dispatchers.IO) {
        val action = args.lhStr("action")?.lowercase().orEmpty()
        try {
            val data = when (action) {
                "help" -> helpPayload()
                "status" -> statusPayload()
                "env" -> envPayload()
                "diagnose" -> JsonObject(mapOf("diagnosis" to JsonPrimitive(Framework.diagnose(context))))
                "bridge" -> JsonObject(mapOf("bridge" to JsonPrimitive(Framework.bridgeAlive(context))))
                "configget" -> JsonObject(mapOf("config" to JsonPrimitive(ConfigStore.exportJson())))
                "configimport" -> {
                    val ok = ConfigStore.importJson(args.lhStrOrEmpty("jsonText"))
                    JsonObject(mapOf("imported" to JsonPrimitive(ok)))
                }
                "configreset" -> {
                    ConfigStore.reset()
                    JsonObject(mapOf("reset" to JsonPrimitive(true)))
                }
                "scopelist" -> scopePayload()
                "scopeadd" -> {
                    val pkg = PrivilegedCommandGuard.requirePackage(args.lhStr("package"))
                    ConfigStore.setScope(pkg, true)
                    JsonObject(mapOf("package" to JsonPrimitive(pkg), "scoped" to JsonPrimitive(true)))
                }
                "scoperemove" -> {
                    val pkg = PrivilegedCommandGuard.requirePackage(args.lhStr("package"))
                    ConfigStore.setScope(pkg, false)
                    JsonObject(mapOf("package" to JsonPrimitive(pkg), "scoped" to JsonPrimitive(false)))
                }
                "appslist" -> appsPayload(args)
                "rootprepare" -> rootDeployPayload(action, args)
                "rootenable", "rootdisable", "rootstatus", "rootrestart" -> rootDeployPayload(action, args)
                "shellexec" -> shellExecPayload(args)
                "shelllaunch", "shellrestart", "shellforcestop" -> shellAppPayload(action, args)
                "deviceinfo" -> JsonObject(mapOf("deviceInfo" to JsonPrimitive(RootShell.deviceInfo())))
                "apkinject" -> apkInjectPayload(args)
                "dexscan" -> dexScanPayload(args)
                else -> return@withContext ToolResult.Error("未知 action：$action", code = "BAD_ARGS")
            }
            ToolResult.Success(data)
        } catch (e: IllegalArgumentException) {
            ToolResult.Error(e.message ?: "日志猎手参数无效", code = PrivilegedCommandGuard.errorCode(e))
        } catch (e: Exception) {
            ToolResult.Error(e.message ?: "日志猎手控制操作失败", code = "INTERNAL")
        }
    }

    private fun helpPayload(): JsonObject {
        val lines = listOf(
            "LogHunterControl 动作目录：",
            "status：Root/框架/桥接/部署目录综合状态；env：Xposed/分身/Root 环境快照；diagnose：自检诊断文本；bridge：桥接连通性。",
            "configGet：导出全局配置 JSON；configImport：导入配置 JSON；configReset：恢复默认；scopeList/scopeAdd/scopeRemove：管理 Hook 作用域包名。",
            "appsList：枚举已安装应用（includeSystemApps 控制是否含系统应用）。",
            "rootPrepare：准备 /data/local/tmp/loghunter 注入资产；rootEnable/rootDisable/rootStatus/rootRestart：开关、查询并重启目标包名的 Root 注入。",
            "shellExec：Root shell 命令；shellLaunch/shellRestart/shellForceStop：拉起、重启、停止目标应用；deviceInfo：设备信息。",
            "apkInject：把运行时 Hook 与打印指令注入指定源 APK，输出到私有缓存目录；dexScan：离线解析 APK 类/方法清单。",
            "日志记录的读取、导出、调用链与差异分析使用 LogHunterLogs 工具。"
        )
        return JsonObject(mapOf("help" to LogHunterToolSupport.lineListJson(lines)))
    }

    private fun statusPayload(): JsonObject {
        val report = Framework.detect(context)
        val env = Env.detect(context)
        return JsonObject(
            mapOf(
                "rootLikely" to JsonPrimitive(RootShell.isRootedLikely()),
                "bridge" to JsonPrimitive(Framework.bridgeAlive(context)),
                "framework" to JsonObject(
                    mapOf(
                        "state" to JsonPrimitive(report.state.name),
                        "title" to JsonPrimitive(report.title),
                        "detail" to JsonPrimitive(report.detail)
                    )
                ),
                "env" to envJson(env),
                "deployDir" to JsonPrimitive(RootDeploy.DIR)
            )
        )
    }

    private fun envPayload(): JsonObject = JsonObject(mapOf("env" to envJson(Env.detect(context))))

    private fun envJson(env: com.aicode.feature.loghunter.data.EnvInfo): JsonObject = JsonObject(
        mapOf(
            "root" to JsonPrimitive(env.root),
            "xposed" to JsonPrimitive(env.xposed),
            "virtual" to JsonPrimitive(env.virtual),
            "virtualNames" to LogHunterToolSupport.lineListJson(env.virtualNames),
            "channel" to JsonPrimitive(env.channel),
            "canHook" to JsonPrimitive(env.canHook),
            "state" to JsonPrimitive(env.state),
            "detail" to JsonPrimitive(env.detail)
        )
    )

    private fun scopePayload(): JsonObject {
        val selected = ConfigStore.selectedPackages()
        val scopeEntries = selected.map { pkg ->
            val prof = ConfigStore.profileOf(pkg)
            JsonObject(
                mapOf(
                    "package" to JsonPrimitive(pkg),
                    "mode" to JsonPrimitive(prof.mode),
                    "enabled" to JsonPrimitive(prof.enabled),
                    "notifyEnabled" to JsonPrimitive(prof.notifyEnabled)
                )
            )
        }
        return JsonObject(
            mapOf(
                "scopeCount" to JsonPrimitive(selected.size),
                "scopes" to kotlinx.serialization.json.JsonArray(scopeEntries)
            )
        )
    }

    private fun appsPayload(args: Map<String, JsonElement>): JsonObject {
        val apps = AppRepository.load(context, !args.lhBool("includeSystemApps"))
        val lines = apps.map { "${it.pkg} | ${it.name} | system=${it.system}${if (it.version.isNotBlank()) " | v${it.version}" else ""}" }
        return JsonObject(
            mapOf(
                "count" to JsonPrimitive(apps.size),
                "apps" to LogHunterToolSupport.lineListJson(lines)
            )
        )
    }

    private fun rootDeployPayload(action: String, args: Map<String, JsonElement>): JsonObject {
        val (log, collect) = LogHunterToolSupport.logCollector()
        val ok = when (action) {
            "rootprepare" -> RootDeploy.prepare(context, args.lhBool("disableSelinux"), log)
            "rootenable" -> RootDeploy.enable(PrivilegedCommandGuard.requirePackage(args.lhStr("package")), log)
            "rootdisable" -> RootDeploy.disable(PrivilegedCommandGuard.requirePackage(args.lhStr("package")), log)
            "rootrestart" -> {
                RootDeploy.restart(PrivilegedCommandGuard.requirePackage(args.lhStr("package")), log)
                true
            }
            else -> false
        }
        val status = if (action == "rootstatus") {
            RootDeploy.status(PrivilegedCommandGuard.requirePackage(args.lhStr("package")))
        } else null
        return JsonObject(
            mapOf(
                "ok" to JsonPrimitive(ok),
                "log" to LogHunterToolSupport.lineListJson(collect()),
                "status" to JsonPrimitive(status.orEmpty())
            )
        )
    }

    private fun shellExecPayload(args: Map<String, JsonElement>): JsonObject {
        val cmd = args.lhStrOrEmpty("command")
        if (cmd.isBlank()) throw IllegalArgumentException("缺少参数：command")
        val (ok, out) = RootShell.exec(cmd)
        return JsonObject(
            mapOf(
                "success" to JsonPrimitive(ok),
                "output" to JsonPrimitive(out)
            )
        )
    }

    private fun shellAppPayload(action: String, args: Map<String, JsonElement>): JsonObject {
        val pkg = PrivilegedCommandGuard.requirePackage(args.lhStr("package"))
        val (ok, out) = when (action) {
            "shelllaunch" -> RootShell.launch(pkg)
            "shellrestart" -> RootShell.restart(pkg)
            else -> RootShell.forceStop(pkg)
        }
        return JsonObject(
            mapOf(
                "package" to JsonPrimitive(pkg),
                "success" to JsonPrimitive(ok),
                "output" to JsonPrimitive(out)
            )
        )
    }

    private fun apkInjectPayload(args: Map<String, JsonElement>): JsonObject {
        val src = args.lhStrOrEmpty("apkPath")
        if (src.isBlank()) throw IllegalArgumentException("缺少参数：apkPath（源 APK 路径）")
        val pkg = args.lhStr("package")
        val profile = if (pkg != null) ConfigStore.profileOf(pkg) else Profile()
        val outDir = File(context.cacheDir, "loghunter_inject").apply { mkdirs() }
        val outFile = File(outDir, "injected_${com.aicode.feature.loghunter.data.LogRepository.stamp()}.apk")
        val (log, collect) = LogHunterToolSupport.logCollector()
        val ok = ApkInjector.inject(context, src, outFile, profile, log)
        return JsonObject(
            mapOf(
                "ok" to JsonPrimitive(ok),
                "outputApk" to JsonPrimitive(outFile.absolutePath),
                "outputBytes" to JsonPrimitive(if (outFile.exists()) outFile.length() else 0L),
                "log" to LogHunterToolSupport.lineListJson(collect())
            )
        )
    }

    private fun dexScanPayload(args: Map<String, JsonElement>): JsonObject {
        val pkg = args.lhStr("package")
        val apkPath = args.lhStr("apkPath")
        val info = pkg?.let {
            runCatching { context.packageManager.getPackageInfo(it, 0).applicationInfo }.getOrNull()
        }
        val apkFiles = when {
            !apkPath.isNullOrBlank() -> listOf(apkPath)
            pkg != null -> DexScanner.apkPaths(pkg, info)
            else -> throw IllegalArgumentException("需要 package 或 apkPath 之一")
        }
        val ownPackage = pkg ?: context.packageName
        val result = DexScanner.scan(
            apkFiles = apkFiles,
            cacheDir = context.cacheDir,
            ownPackage = ownPackage,
            onlyOwn = args.lhBool("onlyOwn"),
            hideTrivial = args.lhBool("hideTrivial", true),
            minSize = args.lhInt("minMethodSize", 3),
            progress = {}
        )
        val classEntries = result.classes.map { group ->
            JsonObject(
                mapOf(
                    "name" to JsonPrimitive(group.name),
                    "methodCount" to JsonPrimitive(group.methods.size),
                    "methods" to LogHunterToolSupport.lineListJson(
                        group.methods.take(200).map { "${it.cls}#${it.pretty()}" }
                    )
                )
            )
        }
        return JsonObject(
            mapOf(
                "totalMethods" to JsonPrimitive(result.totalMethods),
                "error" to JsonPrimitive(result.error.orEmpty()),
                "classCount" to JsonPrimitive(result.classes.size),
                "classes" to kotlinx.serialization.json.JsonArray(classEntries)
            )
        )
    }
}
