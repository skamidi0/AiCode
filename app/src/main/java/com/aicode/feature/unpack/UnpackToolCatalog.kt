package com.aicode.feature.unpack

import com.aicode.feature.reverse.ReverseToolCatalog

/**
 * 脱壳引擎的上游定义。当前唯一需要独立下载的是 eBPFDexDumper 的 arm64 二进制；
 * LSPosed 模块和 dumper.dex 跟 APK 一起内置，不走单独下载。
 */
object UnpackToolCatalog {
    const val EBPF_ID = "ebpf"
    const val EBPF_VERSION = "0.2.8"
    const val EBPF_SHA256 = "fa4ad777ef98a6579799b1fa4a4cab889fd1986817840bd53c8da79c60891cf9"

    val EBPF_SPEC = ReverseToolCatalog.ToolSpec(
        id = EBPF_ID,
        label = "eBPFDexDumper",
        repo = "chinleez/eBPFDexDumper-rs",
        currentVersion = EBPF_VERSION,
        currentTag = "v$EBPF_VERSION",
        currentAssetName = "eBPFDexDumper_android_arm64",
        currentSha256 = EBPF_SHA256,
        assetMatcher = { it == "eBPFDexDumper_android_arm64" }
    )

    fun isNewer(candidate: String, current: String): Boolean {
        val a = parts(candidate)
        val b = parts(current)
        if (a.isEmpty() || b.isEmpty()) return false
        val size = maxOf(a.size, b.size)
        for (i in 0 until size) {
            val left = a.getOrElse(i) { 0 }
            val right = b.getOrElse(i) { 0 }
            if (left != right) return left > right
        }
        return false
    }

    private fun parts(value: String): List<Int> =
        Regex("\\d+").findAll(value.removePrefix("v")).mapNotNull { it.value.toIntOrNull() }.toList()
}
