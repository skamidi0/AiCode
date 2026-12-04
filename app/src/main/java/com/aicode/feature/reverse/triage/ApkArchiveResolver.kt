package com.aicode.feature.reverse.triage

import java.io.File
import java.util.zip.ZipFile

/** 解析后的一个 APK 文件。[source] 记录它来自本地 APK、嵌套 APK 还是分发包。 */
data class ResolvedApk(
    val file: File,
    val source: String,
    val label: String
)

/**
 * 统一处理 APK、XAPK、APKS、APKM 以及 APK 内嵌套的 base/split APK。
 * 只负责把样本拆成可分析的 APK 文件清单，不做 DEX 或 Manifest 解析。
 */
object ApkArchiveResolver {

    private val bundleExtensions = setOf("xapk", "apks", "apkm", "zip")

    fun resolve(input: File, workDir: File): List<ResolvedApk> {
        workDir.mkdirs()
        val stamp = System.currentTimeMillis()
        val ext = input.extension.lowercase()

        if (ext in bundleExtensions && input.exists()) {
            val staging = File(workDir, "archive-$stamp")
            staging.mkdirs()
            val opened = runCatching {
                ZipFile(input).use { zip ->
                    zip.entries().asSequence().forEach { entry ->
                        if (entry.isDirectory) return@forEach
                        if (!entry.name.lowercase().endsWith(".apk")) return@forEach
                        val target = File(staging, entry.name.substringAfterLast('/'))
                        target.parentFile?.mkdirs()
                        zip.getInputStream(entry).use { inputStream ->
                            target.outputStream().use { output -> inputStream.copyTo(output) }
                        }
                    }
                }
            }
            if (opened.isFailure) return listOf(ResolvedApk(input, "single-apk", input.name))
            val apks = staging.walkTopDown()
                .filter { it.isFile && it.name.lowercase().endsWith(".apk") && it.length() > 0 }
                .sortedBy { it.name }
                .map { ResolvedApk(it, "bundle", it.name) }
                .toList()
            if (apks.isNotEmpty()) return apks
            return listOf(ResolvedApk(input, "single-apk", input.name))
        }

        if (ext == "apk" && input.exists()) {
            val nested = mutableListOf<File>()
            val opened = runCatching {
                ZipFile(input).use { zip ->
                    zip.entries().asSequence().forEach { entry ->
                        if (entry.isDirectory) return@forEach
                        if (!entry.name.lowercase().endsWith(".apk")) return@forEach
                        val staging = File(workDir, "nested-$stamp")
                        staging.mkdirs()
                        val target = File(staging, entry.name.substringAfterLast('/'))
                        zip.getInputStream(entry).use { inputStream ->
                            target.outputStream().use { output -> inputStream.copyTo(output) }
                        }
                        nested.add(target)
                    }
                }
            }
            if (opened.isSuccess && nested.isNotEmpty()) {
                return nested.sortedBy { it.name }.map { ResolvedApk(it, "nested-apk", it.name) }.toList()
            }
        }

        return listOf(ResolvedApk(input, "single-apk", input.name))
    }
}
