package com.aicode.feature.agent.domain.tool.reverse

import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.reverse.ReverseToolsInstaller
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import javax.inject.Inject

/** radare2 命令执行（在 Linux 容器里跑 android-aarch64 版）。 */
class R2Tool @Inject constructor(
    private val installer: ReverseToolsInstaller
) : AgentTool() {
    override val name = "R2"
    override val description =
        "用 radare2 分析 APK/DEX/SO：在容器内执行 r2 命令。filePath 传绝对路径，" +
            "commands 是 r2 的 -c 命令，可用分号分隔多条（例如 'aaa; afl; s main; pdf'）。" +
            "需先在「设置 → 逆向分析」安装 radare2。"
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val parameters: Map<String, ToolParameter> = mapOf(
        "filePath" to ToolParameter("filePath", ParameterType.STRING, "目标文件绝对路径（apk/dex/so）"),
        "commands" to ToolParameter(
            "commands", ParameterType.STRING,
            "r2 命令，分号分隔；默认 'aaa; afl'", required = false
        ),
        "timeoutSeconds" to ToolParameter(
            "timeoutSeconds", ParameterType.INTEGER, "超时秒数，默认 120", required = false
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val path = args["filePath"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (path.isBlank()) return ToolResult.Error("缺少参数：filePath", code = "BAD_ARGS")
        val file = File(path)
        if (!file.exists()) return ToolResult.Error("文件不存在：$path", code = "FILE_NOT_FOUND")
        if (!installer.isR2Ready()) return ToolResult.Error(
            "radare2 未安装：先到「设置 → 逆向分析」点安装", code = "TOOL_NOT_INSTALLED"
        )
        if (!installer.isContainerReady()) return ToolResult.Error(
            "容器未就绪：先在终端完成容器初始化", code = "CONTAINER_NOT_READY"
        )
        val cmds = args["commands"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { "aaa; afl" }
        val timeout = (args["timeoutSeconds"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 120L)
            .coerceIn(10L, 600L) * 1000L
        val out = installer.runR2(file, cmds, timeout)
        return ToolResult.Success(JsonPrimitive(out.ifBlank { "(无输出)" }))
    }
}

/** DexSQL：对 APK/DEX 做 SQL 查询（类、方法、字符串、调用关系）。 */
class DexSqlTool @Inject constructor(
    private val installer: ReverseToolsInstaller
) : AgentTool() {
    override val name = "DexSql"
    override val description =
        "用 DexSQL 对 APK/DEX 执行 SQL 查询，字段如 method、class、value；" +
            "适合找字符串引用、方法调用关系。示例：" +
            "SELECT DISTINCT method FROM method_strings WHERE value = 'https://api.example.com'。" +
            "需先在「设置 → 逆向分析」安装 DexSQL，且容器为 Ubuntu/Debian（glibc）。"
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val parameters: Map<String, ToolParameter> = mapOf(
        "filePath" to ToolParameter("filePath", ParameterType.STRING, "APK 或 DEX 绝对路径"),
        "sql" to ToolParameter("sql", ParameterType.STRING, "SQL 查询语句"),
        "timeoutSeconds" to ToolParameter(
            "timeoutSeconds", ParameterType.INTEGER, "超时秒数，默认 120", required = false
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val path = args["filePath"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val sql = args["sql"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (path.isBlank() || sql.isBlank()) return ToolResult.Error("缺少参数：filePath / sql", code = "BAD_ARGS")
        val file = File(path)
        if (!file.exists()) return ToolResult.Error("文件不存在：$path", code = "FILE_NOT_FOUND")
        if (!installer.isDexSqlReady()) return ToolResult.Error(
            "DexSQL 未安装：先到「设置 → 逆向分析」点安装", code = "TOOL_NOT_INSTALLED"
        )
        if (!installer.isContainerReady()) return ToolResult.Error(
            "容器未就绪：先在终端完成容器初始化", code = "CONTAINER_NOT_READY"
        )
        val timeout = (args["timeoutSeconds"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 120L)
            .coerceIn(10L, 600L) * 1000L
        val out = installer.runDexSql(file, sql, timeout)
        return ToolResult.Success(JsonPrimitive(out.ifBlank { "(无输出)" }))
    }
}

/** ddc：DEX → Java 反编译（Rust，musl 静态版，Alpine 也能跑）。 */
class DdcTool @Inject constructor(
    private val installer: ReverseToolsInstaller
) : AgentTool() {
    override val name = "Ddc"
    override val description =
        "用 ddc 把 DEX/APK 反编译成 Java。template 是 ddc 参数，用 {file} 代表目标文件；" +
            "常用：'info {file}'（概要）、'listclasses {file}'（类树）、'findrefs {file} <字符串>'、" +
            "'getmethod {file} Foo.toString'、'{file} -c com.example.Foo'（单类到 stdout）、" +
            "'{file} -o /root/.aicode/reverse/work/out'（整包反编译落盘）。" +
            "需先安装 ddc。"
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val parameters: Map<String, ToolParameter> = mapOf(
        "filePath" to ToolParameter("filePath", ParameterType.STRING, "APK 或 DEX 绝对路径"),
        "template" to ToolParameter(
            "template", ParameterType.STRING, "ddc 参数模板（{file} 占位），默认 'info {file}'", required = false
        ),
        "timeoutSeconds" to ToolParameter("timeoutSeconds", ParameterType.INTEGER, "默认 180", required = false)
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val path = args["filePath"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (path.isBlank()) return ToolResult.Error("缺少参数：filePath", code = "BAD_ARGS")
        val file = File(path)
        if (!file.exists()) return ToolResult.Error("文件不存在：$path", code = "FILE_NOT_FOUND")
        if (!installer.isDdcReady()) return ToolResult.Error("ddc 未安装：先到「设置 → 逆向分析」安装", code = "TOOL_NOT_INSTALLED")
        if (!installer.isContainerReady()) return ToolResult.Error("容器未就绪", code = "CONTAINER_NOT_READY")
        val tpl = args["template"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { "info {file}" }
        val timeout = (args["timeoutSeconds"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 180L)
            .coerceIn(10L, 900L) * 1000L
        return ToolResult.Success(JsonPrimitive(installer.runDdc(file, tpl, timeout).ifBlank { "(无输出)" }))
    }
}

/** dae：Flutter AOT snapshot（libapp.so）分析/反编译。 */
class DaeTool @Inject constructor(
    private val installer: ReverseToolsInstaller
) : AgentTool() {
    override val name = "Dae"
    override val description =
        "用 dae 分析 Flutter 的 libapp.so（Dart AOT snapshot）：导出符号/结构、反编译 Dart。" +
            "template 用 {file} 占位；常用：'info {file}'、'classes {file}'、'functions {file}'、" +
            "'findrefs {file} string <文本>'、'getclass {file} <类名>'、'{file} /root/.aicode/reverse/work/dae_out'（全量导出）。" +
            "需先安装 dae，且容器为 Ubuntu/Debian（glibc）。"
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val parameters: Map<String, ToolParameter> = mapOf(
        "filePath" to ToolParameter("filePath", ParameterType.STRING, "libapp.so 绝对路径"),
        "template" to ToolParameter(
            "template", ParameterType.STRING, "dae 参数模板（{file} 占位），默认 'info {file}'", required = false
        ),
        "timeoutSeconds" to ToolParameter("timeoutSeconds", ParameterType.INTEGER, "默认 180", required = false)
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val path = args["filePath"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (path.isBlank()) return ToolResult.Error("缺少参数：filePath", code = "BAD_ARGS")
        val file = File(path)
        if (!file.exists()) return ToolResult.Error("文件不存在：$path", code = "FILE_NOT_FOUND")
        if (!installer.isDaeReady()) return ToolResult.Error("Dae 未安装：先到「设置 → 逆向分析」安装", code = "TOOL_NOT_INSTALLED")
        if (!installer.isContainerReady()) return ToolResult.Error("容器未就绪", code = "CONTAINER_NOT_READY")
        val tpl = args["template"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { "info {file}" }
        val timeout = (args["timeoutSeconds"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 180L)
            .coerceIn(10L, 900L) * 1000L
        return ToolResult.Success(JsonPrimitive(installer.runDae(file, tpl, timeout).ifBlank { "(无输出)" }))
    }
}
