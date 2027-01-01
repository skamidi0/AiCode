package com.aicode.feature.smali.domain

import java.io.File

/**
 * 按输入 APK hash 组织的产物目录：
 *
 * ```
 * filesDir/smali-patch/<inputSha256>/<timestamp>/
 *     original.apk      原 APK 备份（失败也保留）
 *     work/             反汇编/临时 dex/未签名 zip（成功后清理）
 *     out/<name>.apk    最终签名产物
 * ```
 *
 * 同时提供按 hash 清理与按保留天数 LRU 清理。
 */
class SmaliArtifactStore(private val rootDir: File) : SmaliArtifactCleaner {

    init {
        rootDir.mkdirs()
    }

    fun hashDir(inputSha256: String): File = File(rootDir, inputSha256)

    fun createRunDir(inputSha256: String, timestamp: Long): RunDir {
        val hashDir = hashDir(inputSha256)
        var ts = timestamp
        var dir = File(hashDir, ts.toString())
        var seq = 1
        while (dir.exists()) {
            seq++
            dir = File(hashDir, "${timestamp}_$seq")
        }
        val backup = File(dir, "original.apk")
        val work = File(dir, "work")
        val out = File(dir, "out")
        listOf(backup.parentFile!!, work, out).forEach { it.mkdirs() }
        return RunDir(dir, backup, work, out)
    }

    override fun clearHash(inputSha256: String): Boolean {
        val dir = hashDir(inputSha256)
        if (!dir.exists()) return false
        return dir.deleteRecursively()
    }

    override fun prune(keepDays: Int): Int {
        val cutoff = System.currentTimeMillis() - keepDays.coerceAtLeast(1) * 24L * 3600_000L
        var removed = 0
        rootDir.listFiles()?.forEach { hashDir ->
            if (!hashDir.isDirectory) return@forEach
            hashDir.listFiles()?.forEach { runDir ->
                if (runDir.isDirectory && runDir.lastModified() < cutoff) {
                    if (runDir.deleteRecursively()) removed++
                }
            }
            // hash 目录空了也移除
            if (hashDir.isDirectory && hashDir.listFiles()?.isEmpty() == true) hashDir.delete()
        }
        return removed
    }

    data class RunDir(
        val dir: File,
        val originalApk: File,
        val work: File,
        val out: File
    )
}
