package com.aicode.feature.unpack

import android.content.Context
import com.aicode.feature.reverse.ReverseReleaseChecker
import com.aicode.feature.reverse.ReverseReleaseInfo
import com.aicode.feature.reverse.ReverseToolsInstaller
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * eBPFDexDumper 的版本与更新。二进制放在 files/unpack-tools/eBPFDexDumper，
 * 下载沿用「逆向分析」里配置的官方/镜像环境和 SHA-256 校验。
 */
@Singleton
class UnpackToolUpdater @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val installer: ReverseToolsInstaller,
    private val releaseChecker: ReverseReleaseChecker
) {
    val spec get() = UnpackToolCatalog.EBPF_SPEC

    fun currentVersion(): String =
        prefs().getString(UnpackToolCatalog.EBPF_ID, null) ?: UnpackToolCatalog.EBPF_VERSION

    suspend fun check(): ReverseReleaseInfo = releaseChecker.check(spec)

    suspend fun update(release: ReverseReleaseInfo, onLog: (String) -> Unit): Boolean {
        val target = File(context.filesDir, "unpack-tools/eBPFDexDumper")
        target.parentFile?.mkdirs()
        val ok = installer.downloadAsset(
            url = release.downloadUrl,
            target = target,
            label = "eBPFDexDumper ${release.version}",
            expectedSha256 = release.sha256,
            onLog = onLog
        )
        if (ok) {
            prefs().edit().putString(UnpackToolCatalog.EBPF_ID, release.version).apply()
            onLog("eBPFDexDumper 已更新到 ${release.version}")
        }
        return ok
    }

    private fun prefs() =
        context.getSharedPreferences("unpack_installed_versions", Context.MODE_PRIVATE)
}
