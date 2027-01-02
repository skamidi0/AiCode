package com.aicode.feature.agent.domain.tool

/**
 * 逆向、脱壳和特权命令工具的结构化目录快照。
 *
 * 每个 Agent 工具覆写 [AgentTool.metadata] 时引用这里的条目；目录快照测试会校验这些字段
 * 不缺失，帮助模型在首次看到工具清单时直接了解分组、前置条件、示例输入、输出字段和关联工具。
 */
object ToolCatalogMetadata {
    val registry: Map<String, ToolMetadata> = mapOf(
        "Root" to ToolMetadata(
            group = "privileged-shell",
            summary = "以 uid 0 在宿主 Android 上执行 shell，可访问特权目录和其他进程内存。",
            prerequisites = listOf(
                "Root 总开关已开启，且设备已 root 并完成 su 授权。",
                "Root 不能由 Shizuku 替代；涉及进程内存读取时必须使用 Root。"
            ),
            exampleInput = mapOf("command" to "pidof com.example.app", "timeout" to "10"),
            outputFields = listOf("exitCode", "output"),
            relatedTools = listOf("Shizuku", "UnpackApk", "RuntimeTrace", "DexForgeControl")
        ),
        "Shizuku" to ToolMetadata(
            group = "privileged-shell",
            summary = "通过 Shizuku 执行 pm/am/cmd 等系统命令，辅助查询或导出系统允许范围内的安装包。",
            prerequisites = listOf(
                "Shizuku 已安装、运行并向本应用授权。",
                "Shizuku 不具备 root 身份，不能替代 Root 读取其他进程内存。"
            ),
            exampleInput = mapOf("command" to "pm list packages com.example", "timeout" to "10"),
            outputFields = listOf("exitCode", "output"),
            relatedTools = listOf("Root", "ReverseTriage", "UnpackApk")
        ),
        "UnpackApk" to ToolMetadata(
            group = "reverse-unpacking",
            summary = "按包名或 APK 路径提取 DEX；static 免 Root，memory/ebpf/lsp 通道需要 Root。",
            prerequisites = listOf(
                "提供 package 或 apkPath；目标可读时工具会自动暂存样本。",
                "memory、ebpf、lsp 模式需要 Root；static 模式对加固包通常只能得到壳 DEX。"
            ),
            exampleInput = mapOf("package" to "com.example.app", "mode" to "auto", "seconds" to "20"),
            outputFields = listOf("outputDir", "dexFiles", "soFiles", "engine", "log"),
            relatedTools = listOf("DexForgeDump", "UnpackDiagnose", "ReverseTriage", "DexFinder")
        ),
        "DexForgeDump" to ToolMetadata(
            group = "reverse-unpacking",
            summary = "运行 DEXFORGE 脱壳：按 AUTO 或指定引擎产出 DEX/SO、壳特征、输出目录和日志。",
            prerequisites = listOf(
                "内存、eBPF、Frida 通道需要 Root；apk 静态提取免 Root，但加固样本通常只有壳 DEX。",
                "调用前先用 DexForgeControl 的 status/inspect 确认 Root、eBPF、Frida 和壳特征。"
            ),
            exampleInput = mapOf("package" to "com.example.app", "engine" to "auto"),
            outputFields = listOf("outDir", "exportedDir", "dexFiles", "soFiles", "packers", "detail"),
            relatedTools = listOf("DexForgeControl", "UnpackDiagnose", "RuntimeTrace", "ReverseTriage", "DexFinder")
        ),
        "DexForgeControl" to ToolMetadata(
            group = "reverse-unpacking",
            summary = "DEXFORGE/eBPFDexDumper 控制面：状态、目标预检、本地参数、eBPF、Frida、终端、壳库脚本、trace 开关、镜像线路和 DenyList。",
            prerequisites = listOf(
                "预检、设置和目录查询可免 Root；内存、eBPF、Frida 运行通道需要 Root。",
                "运行脱壳使用 DexForgeDump；本工具不直接转储 DEX。"
            ),
            exampleInput = mapOf("action" to "status"),
            outputFields = listOf("rootReady", "ebpf", "frida", "settings", "pagination"),
            relatedTools = listOf("DexForgeDump", "UnpackDiagnose", "ReverseTriage", "RuntimeTrace", "Root", "Shizuku")
        ),
        "LogHunterControl" to ToolMetadata(
            group = "reverse-unpacking",
            summary = "日志猎手控制面：Hook 配置与作用域、应用枚举、框架/桥接自检、Root 注入部署、Root shell 辅助、离线 APK 注入与 DEX 方法扫描。",
            prerequisites = listOf(
                "配置读写、应用枚举与环境检测可免 Root；Root 注入部署、shell 命令与重启目标应用需要 Root。",
                "日志记录的读取、导出与分析使用 LogHunterLogs；本工具不返回日志记录列表。"
            ),
            exampleInput = mapOf("action" to "status"),
            outputFields = listOf("rootLikely", "bridge", "framework", "env", "deployDir", "scopes", "apps", "ok", "log"),
            relatedTools = listOf("LogHunterLogs", "Root", "Shizuku", "DexForgeControl")
        ),
        "LogHunterLogs" to ToolMetadata(
            group = "reverse-analysis",
            summary = "日志猎手日志读取与分析：包/日期枚举、记录读取、清空、明文/ZIP/加密导出、调用树、热点方法、两次日志集差异与进程状态。",
            prerequisites = listOf(
                "日志来自已被 Hook 或注入的目标应用；读取本应用私有目录内的日志文件，无需 Root。",
                "配置 Hook 作用域与注入部署使用 LogHunterControl。"
            ),
            exampleInput = mapOf("action" to "packages"),
            outputFields = listOf("packages", "dates", "count", "records", "file", "tree", "hotspots", "summary", "statuses"),
            relatedTools = listOf("LogHunterControl", "Root", "UnpackApk")
        ),
        "UnpackDiagnose" to ToolMetadata(
            group = "reverse-unpacking",
            summary = "脱壳前预检 Root、安装状态、进程、内存可读性、eBPF 资产、DEX 产物和可用观察通道。",
            prerequisites = listOf("提供目标 package；可选 outputDir 检查已有 DEX 产物。"),
            exampleInput = mapOf("package" to "com.example.app"),
            outputFields = listOf("statusCode", "summary", "checks", "traceChannels", "availableChannelCount"),
            relatedTools = listOf("UnpackApk", "DexForgeControl", "RuntimeTrace", "ReverseTriage")
        ),
        "ReverseTriage" to ToolMetadata(
            group = "reverse-analysis",
            summary = "对 APK/XAPK/APKS/APKM 做静态预检：框架、Manifest、端点、密钥、引用、关系线索和可选 DEX 类模型。",
            prerequisites = listOf(
                "提供 filePath 或 package；文件需当前应用可读。",
                "受保护安装包可能需要先导出副本，或通过 Shizuku/Root 在系统允许范围内辅助读取。"
            ),
            exampleInput = mapOf("package" to "com.example.app"),
            outputFields = listOf("report", "manifest", "endpoints", "secrets", "classes", "relations"),
            relatedTools = listOf("UnpackDiagnose", "DexSql", "Ddc", "DexFinder", "R2")
        ),
        "RuntimeTrace" to ToolMetadata(
            group = "reverse-runtime",
            summary = "收集 Binder/IPC trace 或 loopback 网络连接元数据；不解密 HTTPS，也不绕过证书绑定。",
            prerequisites = listOf(
                "Binder 通道需要 Root，且 Binder trace 开关已在逆向/脱壳设置中启用。",
                "网络记录器需要对应开关启用；只记录地址、端口和字节量。"
            ),
            exampleInput = mapOf("mode" to "binder", "package" to "com.example.app", "durationSeconds" to "5"),
            outputFields = listOf("statusCode", "summary", "traceFile", "lineCount", "recordsFile", "recordCount"),
            relatedTools = listOf("DexForgeControl", "UnpackDiagnose", "ReverseTriage")
        ),
        "R2" to ToolMetadata(
            group = "reverse-analysis",
            summary = "容器内 radare2：反汇编、交叉引用、二进制/DEX/SO 分析。",
            prerequisites = listOf("逆向容器已初始化；radare2 已在逆向分析设置中安装。"),
            exampleInput = mapOf("filePath" to "workspace/output/libapp.so", "commands" to "aaa; afl; s main; pdf"),
            outputFields = listOf("stdout", "exitCode"),
            relatedTools = listOf("Dae", "DexFinder", "DexSql", "Ddc")
        ),
        "DexSql" to ToolMetadata(
            group = "reverse-analysis",
            summary = "对 APK/DEX 执行 SQL 查询，检索类、方法、字段、字符串和调用关系。",
            prerequisites = listOf("逆向容器已初始化；DexSQL 已安装；输入为可读 APK/DEX 或脱壳产物。"),
            exampleInput = mapOf("filePath" to "workspace/output/classes.dex", "sql" to "SELECT DISTINCT method FROM method_strings WHERE value = 'https://api.example.com'"),
            outputFields = listOf("rows", "stdout"),
            relatedTools = listOf("Ddc", "DexFinder", "ReverseTriage", "R2")
        ),
        "Ddc" to ToolMetadata(
            group = "reverse-analysis",
            summary = "DEX/APK 反编译与结构辅助：类树、引用、方法查看和整包落盘。",
            prerequisites = listOf("逆向容器已初始化；ddc 已安装；输入为可读 APK/DEX 或脱壳产物。"),
            exampleInput = mapOf("filePath" to "workspace/output/classes.dex", "template" to "listclasses {file}"),
            outputFields = listOf("stdout", "outputDir"),
            relatedTools = listOf("DexSql", "DexFinder", "ReverseTriage")
        ),
        "Dae" to ToolMetadata(
            group = "reverse-analysis",
            summary = "Flutter/Dart AOT snapshot 分析：libapp.so 符号、结构、Dart 类与函数线索。",
            prerequisites = listOf("逆向容器已初始化；dae 已安装；输入为 libapp.so 或 Flutter 产物目录。"),
            exampleInput = mapOf("filePath" to "workspace/output/libapp.so", "template" to "classes {file}"),
            outputFields = listOf("stdout", "outputDir"),
            relatedTools = listOf("R2", "DexFinder", "UnpackApk")
        ),
        "DexFinder" to ToolMetadata(
            group = "reverse-analysis",
            summary = "检索方法、字段、字符串，追踪调用链，并可使用 ProGuard/R8 mapping 反混淆。",
            prerequisites = listOf("逆向容器已初始化；dexfinder 已安装；输入为可读 APK/DEX 或脱壳产物。"),
            exampleInput = mapOf("filePath" to "workspace/output/classes.dex", "query" to "login", "extraArgs" to "--trace --depth 8"),
            outputFields = listOf("matches", "trace", "stdout"),
            relatedTools = listOf("DexSql", "Ddc", "R2", "ReverseTriage")
        ),
        "yucapture_status" to ToolMetadata(
            group = "network-capture",
            summary = "查询 YuCapture 伴侣应用安装、MCP 连接和抓包状态；只读，不启动 VPN。",
            prerequisites = listOf("YuCapture 已安装；MCP 服务已启动并允许本机访问。"),
            exampleInput = mapOf("action" to "status"),
            outputFields = listOf("installed", "serviceReachable", "capturing", "recordCount", "mode"),
            relatedTools = listOf("yucapture_control", "yucapture_records")
        ),
        "yucapture_control" to ToolMetadata(
            group = "network-capture",
            summary = "启动或停止 YuCapture 抓包；start/stop 均需用户确认，首次 VPN 授权需在伴侣应用完成。",
            prerequisites = listOf("用户确认工具调用；YuCapture 已安装且 MCP 可访问；VPN 授权已完成或由用户在系统弹窗完成。"),
            exampleInput = mapOf("action" to "start", "reason" to "排查登录接口"),
            outputFields = listOf("action", "response", "code", "message"),
            relatedTools = listOf("yucapture_status", "yucapture_records")
        ),
        "yucapture_records" to ToolMetadata(
            group = "network-capture",
            summary = "按关键词、方法、主机、状态码读取最近抓包的脱敏分页摘要；完整输出由工具存储截断落盘。",
            prerequisites = listOf("YuCapture MCP 可访问且存在记录；离线时可在设置页导入 HAR/JSON。"),
            exampleInput = mapOf("keyword" to "login", "method" to "POST", "limit" to "10"),
            outputFields = listOf("count", "returned", "records", "output_path", "output_truncated"),
            relatedTools = listOf("yucapture_status", "yucapture_control")
        )
    )

    fun metadataFor(toolName: String): ToolMetadata = registry[toolName] ?: ToolMetadata()
}
