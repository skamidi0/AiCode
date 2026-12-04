package com.aicode.feature.unpack

/**
 * 非 Frida 动态观察通道矩阵。这里只汇总现有 Root/eBPF/内存扫描/LSPosed 产物通道，
 * 以及尚未捆绑的网络、Binder、JNI trace 阻塞项；不假设外部工具已经安装或可运行。
 */
data class TraceChannel(
    val id: String,
    val label: String,
    val available: Boolean,
    val blocker: String,
    val evidence: String
)

object TraceCapabilityProbe {

    fun probe(report: UnpackDiagnosticReport): List<TraceChannel> {
        fun check(key: String): DiagnosticCheck? = report.checks.firstOrNull { it.key == key }
        val rootReady = check("ROOT_READY")?.ok == true
        val installed = check("PACKAGE_INSTALLED")?.ok == true
        val processRunning = check("PROCESS_RUNNING")?.ok == true
        val memoryReadable = check("MEMORY_READABLE")?.ok == true
        val ebpfAsset = check("EBPF_ASSET")?.ok == true

        val channels = mutableListOf<TraceChannel>()
        channels.add(
            TraceChannel(
                id = "EBPF_METHOD_SAMPLE",
                label = "eBPF DEX 方法采样与产物 dump",
                available = rootReady && ebpfAsset,
                blocker = when {
                    !rootReady -> "Root 未就绪；需要 su 授权后才能读取目标进程内存和挂载采样通道。"
                    !ebpfAsset -> "eBPFDexDumper 资产或暂存二进制缺失。"
                    else -> ""
                },
                evidence = check("EBPF_ASSET")?.detail.orEmpty()
            )
        )
        channels.add(
            TraceChannel(
                id = "MEMORY_SCAN_FALLBACK",
                label = "Root 内存扫描兜底 dump",
                available = rootReady && processRunning && memoryReadable,
                blocker = when {
                    !rootReady -> "Root 未就绪；shell/Shizuku uid 不能读取其他进程内存。"
                    !installed -> "目标应用未安装或 PackageManager 不可见。"
                    !processRunning -> "目标进程未运行；可先冷启动应用后重试。"
                    !memoryReadable -> "目标进程 maps/mem 读取被拒绝；检查 SELinux 和进程状态。"
                    else -> ""
                },
                evidence = check("MEMORY_READABLE")?.detail.orEmpty()
            )
        )
        channels.add(
            TraceChannel(
                id = "LSPOSED_RESULT_FETCH",
                label = "LSPosed 模块产物取回",
                available = false,
                blocker = "需要目标应用内的 LSPosed 模块先写入结果；当前通道只负责取回已有 dump，不检测模块是否已安装。",
                evidence = "现有 UnpackApk 的 lsp 模式读取 LSPosed 已产出的 DEX 文件。"
            )
        )
        channels.add(
            TraceChannel(
                id = "NETWORK_TRACE",
                label = "网络请求观察",
                available = false,
                blocker = "本地 loopback 记录器只能保存代理连接元数据；全局应用流量拦截需要后续 VpnService，HTTPS 明文受 CA 信任和证书绑定限制。",
                evidence = "当前报告同时提取静态 URL、Base URL、API 路径和认证线索。"
            )
        )
        channels.add(
            TraceChannel(
                id = "BINDER_TRACE",
                label = "Binder IPC 观察",
                available = rootReady && installed && processRunning,
                blocker = when {
                    !rootReady -> "Binder trace 需要 Root uid 0；当前 Root 未就绪。"
                    !installed -> "目标应用未安装或 PackageManager 不可见。"
                    !processRunning -> "目标进程未运行；启动目标进程后再采集。"
                    else -> ""
                },
                evidence = "Root shell 调用 Android 自带 am trace-ipc；当前只保留时序文本，Parcel 参数未解码。"
            )
        )
        channels.add(
            TraceChannel(
                id = "JNI_TRACE",
                label = "JNI/native 调用观察",
                available = false,
                blocker = "未集成 JNI uprobe 或外部 jnitrace；现有 eBPF 通道只采样 DEX 方法并 dump DEX 产物。",
                evidence = "原生库仍交给 R2 做静态二进制分析，Flutter 样本交给 Dae。"
            )
        )
        return channels
    }
}
