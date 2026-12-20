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
import com.aicode.feature.loghunter.data.CallGraph
import com.aicode.feature.loghunter.data.CommandStore
import com.aicode.feature.loghunter.data.DiffTool
import com.aicode.feature.loghunter.data.LogRepository
import com.aicode.feature.loghunter.data.SecureExport
import com.aicode.feature.loghunter.data.StatusStore
import com.aicode.feature.loghunter.hook.LogEngine
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import javax.inject.Inject

/**
 * 日志猎手日志面 Agent 工具：日志包/日期枚举、读取、清空、导出（明文 / ZIP / 加密包）、
 * 调用树、热点方法、两次日志集差异与运行状态。配置与注入部署见 [LogHunterControlTool]。
 */
class LogHunterLogsTool @Inject constructor(
    @param:ApplicationContext private val context: Context
) : AgentTool() {

    override val name = "LogHunterLogs"

    override val description =
        "日志猎手日志读取与分析工具。packages 列出有日志的应用包；dates 列出某包的日志日期；" +
            "read/readAll/recent 读取记录；clear/clearAll 清空；exportFile/exportZip 导出明文或压缩包；" +
            "secureEncrypt/secureDecrypt 加密导出与解密；callGraph 重建调用树并给出热点方法；diff 对比两个日期日志集；" +
            "engineStatus 查看当前 Hook 引擎缓冲、文件与统计；statuses/pending 查看各目标进程存活状态与待下发命令。"

    override val capabilities = setOf(ToolCapability.READ_WORKSPACE)
    override val permissionPolicy = ToolPermissionPolicy.AUTO_APPROVE

    override val metadata = ToolCatalogMetadata.metadataFor("LogHunterLogs")

    private companion object {
        val ACTIONS = listOf(
            "help", "packages", "dates", "read", "readAll", "recent",
            "clear", "clearAll", "exportFile", "exportZip",
            "secureEncrypt", "secureDecrypt",
            "callGraph", "hotspots", "diff", "engineStatus", "statuses", "pending"
        )
    }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "日志动作；先调 help 获取目录",
            required = true,
            enum = ACTIONS
        ),
        "package" to ToolParameter(
            name = "package",
            type = ParameterType.STRING,
            description = "目标应用包名；dates/read/readAll/clear/export/callGraph/diff/hotspots 使用",
            required = false
        ),
        "date" to ToolParameter(
            name = "date",
            type = ParameterType.STRING,
            description = "日志日期（dates 返回的日期标识）；read/exportFile/callGraph/hotspots 使用",
            required = false
        ),
        "dateB" to ToolParameter(
            name = "dateB",
            type = ParameterType.STRING,
            description = "diff 对比的第二个日志日期",
            required = false
        ),
        "limit" to ToolParameter(
            name = "limit",
            type = ParameterType.INTEGER,
            description = "readAll/recent 返回的最大条数，默认 500，上限 50000",
            required = false
        ),
        "format" to ToolParameter(
            name = "format",
            type = ParameterType.STRING,
            description = "导出格式：jsonl（默认）/ text / csv；加密导出同样适用",
            required = false
        ),
        "password" to ToolParameter(
            name = "password",
            type = ParameterType.STRING,
            description = "secureEncrypt 加密口令；secureDecrypt 解密口令",
            required = false
        ),
        "filePath" to ToolParameter(
            name = "filePath",
            type = ParameterType.STRING,
            description = "secureDecrypt 要解密的加密包文件路径",
            required = false
        ),
        "top" to ToolParameter(
            name = "top",
            type = ParameterType.INTEGER,
            description = "hotspots 返回的热点方法数量，默认 20",
            required = false
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult = withContext(Dispatchers.IO) {
        val action = args.lhStr("action")?.lowercase().orEmpty()
        try {
            val data = when (action) {
                "help" -> helpPayload()
                "packages" -> JsonObject(
                    mapOf("packages" to LogHunterToolSupport.lineListJson(LogRepository.packages(context)))
                )
                "dates" -> {
                    val pkg = PrivilegedCommandGuard.requirePackage(args.lhStr("package"))
                    JsonObject(
                        mapOf(
                            "package" to JsonPrimitive(pkg),
                            "dates" to LogHunterToolSupport.lineListJson(LogRepository.dates(context, pkg))
                        )
                    )
                }
                "read" -> readPayload(args, all = false)
                "readall" -> readPayload(args, all = true)
                "recent" -> {
                    val limit = args.lhInt("limit", 200).coerceIn(1, 50_000)
                    JsonObject(
                        mapOf(
                            "count" to JsonPrimitive(LogEngine.recent(limit).size),
                            "records" to LogHunterToolSupport.recordsJson(LogEngine.recent(limit))
                        )
                    )
                }
                "clear" -> {
                    val pkg = PrivilegedCommandGuard.requirePackage(args.lhStr("package"))
                    JsonObject(mapOf("cleared" to JsonPrimitive(LogRepository.clear(context, pkg))))
                }
                "clearall" -> JsonObject(mapOf("cleared" to JsonPrimitive(LogRepository.clearAll(context))))
                "exportfile" -> exportPayload(args, zip = false)
                "exportzip" -> exportPayload(args, zip = true)
                "secureencrypt" -> secureEncryptPayload(args)
                "securedecrypt" -> secureDecryptPayload(args)
                "callgraph" -> callGraphPayload(args)
                "hotspots" -> hotspotsPayload(args)
                "diff" -> diffPayload(args)
                "enginestatus" -> engineStatusPayload()
                "statuses" -> statusesPayload()
                "pending" -> {
                    val pkg = PrivilegedCommandGuard.requirePackage(args.lhStr("package"))
                    JsonObject(
                        mapOf(
                            "package" to JsonPrimitive(pkg),
                            "pending" to JsonPrimitive(CommandStore.pending(pkg)),
                            "command" to JsonPrimitive(CommandStore.poll(pkg))
                        )
                    )
                }
                else -> return@withContext ToolResult.Error("未知 action：$action", code = "BAD_ARGS")
            }
            ToolResult.Success(data)
        } catch (e: IllegalArgumentException) {
            ToolResult.Error(e.message ?: "日志猎手参数无效", code = PrivilegedCommandGuard.errorCode(e))
        } catch (e: Exception) {
            ToolResult.Error(e.message ?: "日志猎手日志操作失败", code = "INTERNAL")
        }
    }

    private fun helpPayload(): JsonObject {
        val lines = listOf(
            "LogHunterLogs 动作目录：",
            "packages：列出有日志记录的应用包；dates(package)：列出该包全部日志日期。",
            "read(package,date)：读取指定日期记录；readAll(package,limit)：读取该包全部记录；recent(limit)：读取引擎缓冲最新记录。",
            "clear(package)/clearAll：清空指定包或全部日志；exportFile/exportZip(package,date,format)：导出明文文本/JSONL/CSV 或 ZIP。",
            "secureEncrypt(package,date,format,password)：口令加密导出；secureDecrypt(filePath,password)：解密加密包文本。",
            "callGraph(package,date)：重建调用树文本；hotspots(package,date,top)：方法调用次数与耗时热点；diff(package,date,dateB)：对比两个日期日志集。",
            "engineStatus：Hook 引擎缓冲、文件路径、文件清单与统计；statuses：各目标进程存活状态；pending(package)：待下发命令队列长度与下一条命令。"
        )
        return JsonObject(mapOf("help" to LogHunterToolSupport.lineListJson(lines)))
    }

    private fun readPayload(args: Map<String, JsonElement>, all: Boolean): JsonObject {
        val pkg = PrivilegedCommandGuard.requirePackage(args.lhStr("package"))
        val limit = args.lhInt("limit", 500).coerceIn(1, 50_000)
        val records = if (all) {
            LogRepository.readAll(context, pkg, limit)
        } else {
            val date = args.lhStrOrEmpty("date")
            if (date.isBlank()) throw IllegalArgumentException("缺少参数：date")
            LogRepository.read(context, pkg, date)
        }
        return JsonObject(
            mapOf(
                "package" to JsonPrimitive(pkg),
                "count" to JsonPrimitive(records.size),
                "records" to LogHunterToolSupport.recordsJson(records)
            )
        )
    }

    private fun recordsForExport(args: Map<String, JsonElement>): List<com.aicode.feature.loghunter.common.LogRecord> {
        val pkg = PrivilegedCommandGuard.requirePackage(args.lhStr("package"))
        val date = args.lhStr("date")
        return if (date.isNullOrBlank()) {
            LogRepository.readAll(context, pkg, 50_000)
        } else {
            LogRepository.read(context, pkg, date)
        }
    }

    private fun exportPayload(args: Map<String, JsonElement>, zip: Boolean): JsonObject {
        val records = recordsForExport(args)
        val format = args.lhStr("format") ?: "jsonl"
        val name = "loghunter_${LogRepository.stamp()}"
        val file = if (zip) {
            LogRepository.exportZip(context, name, records, format)
        } else {
            LogRepository.exportFile(context, name, records, format)
        }
        return JsonObject(
            mapOf(
                "file" to JsonPrimitive(file.absolutePath),
                "bytes" to JsonPrimitive(file.length()),
                "recordCount" to JsonPrimitive(records.size),
                "format" to JsonPrimitive(format)
            )
        )
    }

    private fun secureEncryptPayload(args: Map<String, JsonElement>): JsonObject {
        val records = recordsForExport(args)
        val password = args.lhStrOrEmpty("password")
        if (password.isBlank()) throw IllegalArgumentException("缺少参数：password")
        val format = args.lhStr("format") ?: "jsonl"
        val name = "loghunter_secure_${LogRepository.stamp()}"
        val file: File? = SecureExport.encrypt(context, name, records, format, password)
        return JsonObject(
            mapOf(
                "file" to JsonPrimitive(file?.absolutePath.orEmpty()),
                "bytes" to JsonPrimitive(file?.length() ?: 0L),
                "recordCount" to JsonPrimitive(records.size),
                "encrypted" to JsonPrimitive(file != null)
            )
        )
    }

    private fun secureDecryptPayload(args: Map<String, JsonElement>): JsonObject {
        val path = args.lhStrOrEmpty("filePath")
        val password = args.lhStrOrEmpty("password")
        if (path.isBlank()) throw IllegalArgumentException("缺少参数：filePath")
        if (password.isBlank()) throw IllegalArgumentException("缺少参数：password")
        val plain = SecureExport.decrypt(File(path), password)
        return JsonObject(
            mapOf(
                "decrypted" to JsonPrimitive(plain != null),
                "text" to JsonPrimitive(plain.orEmpty())
            )
        )
    }

    private fun loadRecords(args: Map<String, JsonElement>): List<com.aicode.feature.loghunter.common.LogRecord> {
        val pkg = PrivilegedCommandGuard.requirePackage(args.lhStr("package"))
        val date = args.lhStr("date")
        return if (date.isNullOrBlank()) LogRepository.readAll(context, pkg, 50_000)
        else LogRepository.read(context, pkg, date)
    }

    private fun callGraphPayload(args: Map<String, JsonElement>): JsonObject {
        val records = loadRecords(args)
        val roots = CallGraph.build(records)
        val tree = CallGraph.render(roots) { r ->
            "${r.time(LogRecordTimeFmt)} ${r.className}#${r.methodName}${if (r.costMs >= 0) " (${r.costMs}ms)" else ""}"
        }
        return JsonObject(
            mapOf(
                "recordCount" to JsonPrimitive(records.size),
                "rootCount" to JsonPrimitive(roots.size),
                "tree" to JsonPrimitive(tree)
            )
        )
    }

    private fun hotspotsPayload(args: Map<String, JsonElement>): JsonObject {
        val records = loadRecords(args)
        val top = args.lhInt("top", 20).coerceIn(1, 200)
        val costs = CallGraph.hotspotReport(records, top)
        val entries = costs.map { c ->
            JsonObject(
                mapOf(
                    "key" to JsonPrimitive(c.key),
                    "count" to JsonPrimitive(c.count),
                    "totalMs" to JsonPrimitive(c.totalMs),
                    "avgMs" to JsonPrimitive(c.avgMs),
                    "maxMs" to JsonPrimitive(c.maxMs),
                    "p50Ms" to JsonPrimitive(c.p50Ms),
                    "p90Ms" to JsonPrimitive(c.p90Ms),
                    "p99Ms" to JsonPrimitive(c.p99Ms)
                )
            )
        }
        return JsonObject(
            mapOf(
                "recordCount" to JsonPrimitive(records.size),
                "hotspots" to kotlinx.serialization.json.JsonArray(entries)
            )
        )
    }

    private fun diffPayload(args: Map<String, JsonElement>): JsonObject {
        val pkg = PrivilegedCommandGuard.requirePackage(args.lhStr("package"))
        val dateA = args.lhStrOrEmpty("date")
        val dateB = args.lhStrOrEmpty("dateB")
        if (dateA.isBlank() || dateB.isBlank()) throw IllegalArgumentException("diff 需要 date 与 dateB 两个日期")
        val a = LogRepository.read(context, pkg, dateA)
        val b = LogRepository.read(context, pkg, dateB)
        val result = DiffTool.compare(a, b)
        return JsonObject(
            mapOf(
                "summary" to JsonPrimitive(result.summary()),
                "onlyA" to LogHunterToolSupport.lineListJson(result.onlyA),
                "onlyB" to LogHunterToolSupport.lineListJson(result.onlyB),
                "both" to LogHunterToolSupport.lineListJson(result.both),
                "paramDiff" to LogHunterToolSupport.lineListJson(result.paramDiff),
                "countA" to JsonPrimitive(result.countA),
                "countB" to JsonPrimitive(result.countB)
            )
        )
    }

    private fun engineStatusPayload(): JsonObject {
        val snapshot = LogEngine.snapshot()
        return JsonObject(
            mapOf(
                "stats" to JsonPrimitive(LogEngine.stats()),
                "filePath" to JsonPrimitive(LogEngine.filePath()),
                "soFilePath" to JsonPrimitive(LogEngine.soFilePath()),
                "files" to LogHunterToolSupport.lineListJson(LogEngine.fileList()),
                "soFiles" to LogHunterToolSupport.lineListJson(LogEngine.soFileList()),
                "bufferCount" to JsonPrimitive(snapshot.size)
            )
        )
    }

    private fun statusesPayload(): JsonObject {
        val all = StatusStore.all(context)
        val entries = all.map { (pkg, json) ->
            JsonObject(
                mapOf(
                    "package" to JsonPrimitive(pkg),
                    "alive" to JsonPrimitive(StatusStore.alive(json)),
                    "total" to JsonPrimitive(json.optLong("total", 0L)),
                    "paused" to JsonPrimitive(json.optBoolean("paused", false)),
                    "file" to JsonPrimitive(json.optString("file", ""))
                )
            )
        }
        return JsonObject(
            mapOf(
                "count" to JsonPrimitive(all.size),
                "statuses" to kotlinx.serialization.json.JsonArray(entries)
            )
        )
    }

    private companion object {
        private const val LogRecordTimeFmt = "yyyy-MM-dd HH:mm:ss.SSS"
    }
}
