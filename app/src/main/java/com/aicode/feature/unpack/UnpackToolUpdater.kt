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
        val staging = File(target.parentFile, "${target.name}.new").apply { delete() }
        val downloaded = installer.downloadAsset(
            url = release.downloadUrl,
            target = staging,
            label = "eBPFDexDumper ${release.version}",
            expectedSha256 = release.sha256,
            onLog = onLog
        )
        if (!downloaded) {
            staging.delete()
            return false
        }
        if (!isArm64Elf(staging)) {
            staging.delete()
            onLog("下载的 eBPFDexDumper 不是 arm64 ELF，已拒绝替换")
            return false
        }
        runCatching {
            val backup = File(target.parentFile, "${target.name}.old").apply { delete() }
            if (target.exists() && !target.renameTo(backup)) error("无法备份旧引擎")
            if (!staging.renameTo(target)) {
                backup.renameTo(target)
                error("替换引擎失败，已恢复旧版本")
            }
            backup.delete()
        }.getOrElse {
            staging.delete()
            onLog("eBPFDexDumper 更新失败：${it.message}")
            return false
        }
        prefs().edit().putString(UnpackToolCatalog.EBPF_ID, release.version).apply()
        onLog("eBPFDexDumper 已更新到 ${release.version}")
        return true
    }

    private fun isArm64Elf(file: File): Boolean {
        if (file.length() < 64) return false
        return runCatching {
            file.inputStream().use { input ->
                val header = ByteArray(20)
                if (input.read(header) < header.size) return false
                header[0] == 0x7f.toByte() &&
                    header[1] == 'E'.code.toByte() &&
                    header[2] == 'L'.code.toByte() &&
                    header[3] == 'F'.code.toByte() &&
                    header[4].toInt() == 2 && // ELFCLASS64
                    header[5].toInt() == 1 && // little endian
                    ((header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)) == 0xB7 // AArch64
            }
        }.getOrDefault(false)
    }

    private fun prefs() =
        context.getSharedPreferences("unpack_installed_versions", Context.MODE_PRIVATE)
}
