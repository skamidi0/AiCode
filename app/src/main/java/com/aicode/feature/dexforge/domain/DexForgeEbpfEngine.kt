package com.aicode.feature.dexforge.domain

import android.content.Context
import com.aicode.feature.root.domain.RootShell
import com.aicode.feature.unpack.UnpackEngine
import com.aicode.feature.unpack.UnpackToolCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** eBPFDexDumper 在 DEXFORGE 中的适配层；不复制 Unpack 侧的资产释放、更新和兜底逻辑。 */
object DexForgeEbpfEngine {

    data class Status(
        val installedVersion: String,
        val bundledVersion: String,
        val assetPresent: Boolean,
        val rootReady: Boolean,
        val probeMode: String,
        val note: String
    )

    fun assetAvailable(context: Context): Boolean {
        val staged = File(context.filesDir, "unpack-tools/eBPFDexDumper").exists()
        val bundled = runCatching {
            context.assets.open("unpack/eBPFDexDumper").use { it.available() > 0 }
        }.getOrDefault(false)
        return staged || bundled
    }

    suspend fun status(context: Context, rootReady: Boolean, probeMode: String): Status = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("unpack_installed_versions", Context.MODE_PRIVATE)
        val installed = prefs.getString(UnpackToolCatalog.EBPF_ID, null).orEmpty().ifBlank { UnpackToolCatalog.EBPF_VERSION }
        val assetPresent = assetAvailable(context)
        val note = when {
            !rootReady -> "eBPF 采样需要 Root；未 Root 时只能使用 APK 静态提取。"
            !assetPresent -> "eBPFDexDumper 资产缺失；请先在脱壳工具页更新或等待内置资产释放。"
            probeMode.trim().equals("maps-only", ignoreCase = true) -> "maps-only 模式：不挂 uprobe，只扫描目标进程 maps 中的 DEX 映射。"
            else -> "uprobe 模式：记录已执行 ART 方法，退出时回填指令抽取壳缺失的 code_item。"
        }
        Status(
            installedVersion = installed,
            bundledVersion = UnpackToolCatalog.EBPF_VERSION,
            assetPresent = assetPresent,
            rootReady = rootReady,
            probeMode = probeMode,
            note = note
        )
    }

    suspend fun dump(
        context: Context,
        packageName: String,
        outDir: File,
        request: DexForgeRequest,
        log: DexForgeRunLog
    ): DexForgeResult = withContext(Dispatchers.IO) {
        val rootReady = RootShell.detect().ready
        log.info("eBPFDexDumper 适配层：${request.probeMode.ifBlank { "auto" }}，${request.rounds} 轮，采样 ${request.waitSeconds} 秒")
        val ebpfDir = File(outDir, "ebpf")
        val outcome = UnpackEngine.rootEbpfDump(
            context = context,
            packageName = packageName,
            outDir = ebpfDir,
            durationSeconds = request.waitSeconds,
            launchIfNeeded = request.launchIfNeeded,
            rounds = request.rounds,
            dumpSo = request.dumpSo,
            soFilter = request.soFilter,
            probeMode = request.probeMode,
            mapsFallback = request.ebpfMapsFallback
        )
        log.raw(outcome.detail.takeLast(1_200))
        DexForgeResult(
            ok = outcome.ok,
            title = outcome.title,
            detail = outcome.detail,
            logs = log.snapshot(),
            rootReady = rootReady,
            engineLabel = DexForgeEngine.EBPF.label
        )
    }
}
