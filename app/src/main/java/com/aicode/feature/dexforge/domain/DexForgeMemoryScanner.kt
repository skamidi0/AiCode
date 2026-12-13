package com.aicode.feature.dexforge.domain

import com.aicode.feature.agent.domain.tool.PrivilegedCommandGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.Adler32

/**
 * DEXFORGE Root 内存映射扫描器。
 *
 * 流程对齐上游 DEXFORGE：读取目标进程 `/proc/<pid>/maps`，筛选可读 DEX-like / 匿名内存段，
 * 通过 `/proc/<pid>/mem` 转储原始内存段，再在原始段中雕刻并修复标准 DEX 头。
 * 源码参考上游 DEXFORGE（MIT License, Copyright (c) 2026 738631760）。
 */
data class DexForgeRegion(
    val start: Long,
    val end: Long,
    val perms: String,
    val fileOffset: Long,
    val path: String
) {
    val size: Long get() = end - start

    val baseName: String
        get() {
            if (path.isEmpty()) return "[anon]"
            val slash = path.lastIndexOf('/')
            val name = if (slash >= 0) path.substring(slash + 1) else path
            return if (name.length > 34) name.substring(0, 33) + "…" else name
        }
}

data class DexForgeMemoryScanResult(
    val ok: Boolean,
    val title: String,
    val detail: String,
    val pids: List<Int>,
    val regionCount: Int,
    val scannedBytes: Long,
    val dexFiles: List<File>,
    val logs: List<String>
)

object DexForgeMemoryScanner {

    private const val MAX_REGION_BYTES = 160L * 1024 * 1024
    private const val MIN_REGION_BYTES = 4096L
    private const val DEEP_ANON_MIN = 64L * 1024
    private const val DEEP_ANON_MAX = 48L * 1024 * 1024
    private const val MAX_DEX_BYTES = 96L * 1024 * 1024
    private const val MAX_REGIONS = 500

    suspend fun scan(
        packageName: String,
        outDir: File,
        deep: Boolean,
        waitSeconds: Int,
        rounds: Int,
        maxScanMb: Int,
        launchIfNeeded: Boolean,
        log: DexForgeRunLog,
        strongCapture: Boolean = true,
        pollIntervalMs: Int = 800
    ): DexForgeMemoryScanResult = withContext(Dispatchers.IO) {
        val memoryDir = File(outDir, "maps-memory")
        memoryDir.mkdirs()
        val maxBytes = maxScanMb.coerceIn(16, 1024).toLong() * 1024L * 1024L
        val normalizedRounds = rounds.coerceIn(1, 3)
        val normalizedInterval = pollIntervalMs.coerceIn(0, 10_000)
        var pids: List<Int> = emptyList()
        var regionCount = 0
        var totalBytes = 0L
        val shas = LinkedHashSet<String>()
        var seq = 1
        var result = DexForgeMemoryScanResult(
            ok = false,
            title = "内存扫描未找到进程",
            detail = "目标进程未运行；请确认包名正确，或允许自动拉起目标应用。",
            pids = emptyList(),
            regionCount = 0,
            scannedBytes = 0,
            dexFiles = emptyList(),
            logs = log.snapshot()
        )

        repeat(normalizedRounds) { round ->
            pids = resolvePids(packageName, launchIfNeeded, waitSeconds, log)
            if (pids.isEmpty()) {
                result = result.copy(logs = log.snapshot())
                return@repeat
            }

            regionCount = 0
            totalBytes = 0L
            pids.forEach { pid ->
                val maps = PrivilegedCommandGuard.runShell(
                    action = "MemoryMaps",
                    command = "cat /proc/$pid/maps 2>/dev/null",
                    timeoutMs = 25_000L,
                    pkg = packageName,
                    description = "读取目标进程内存映射"
                ).output
                val parsedMaps = parseMaps(maps)
                val regions = select(parsedMaps, deep, maxBytes)
                regionCount += regions.size
                log.info("pid $pid：内存段 ${parsedMaps.size}，候选 ${regions.size}${if (deep) " · DEEP" else ""}")

                if (strongCapture) PrivilegedCommandGuard.runShell(
                    action = "MemorySuspend",
                    command = "kill -STOP $pid",
                    timeoutMs = 10_000L,
                    pkg = packageName,
                    description = "暂停目标进程以便稳定转储内存段"
                )
                try {
                    regions.forEachIndexed { index, region ->
                        if (totalBytes > maxBytes) return@forEachIndexed
                        val raw = File(memoryDir, "seg_${pid}_$index.bin")
                        if (dumpRegion(pid, region, raw)) {
                            totalBytes += raw.length()
                            seq = carve(raw, "maps/$pid/${region.baseName}", memoryDir, shas, seq, log)
                        }
                        raw.delete()
                    }
                } finally {
                    if (strongCapture) PrivilegedCommandGuard.runShell(
                        action = "MemoryResume",
                        command = "kill -CONT $pid",
                        timeoutMs = 10_000L,
                        pkg = packageName,
                        description = "恢复目标进程运行"
                    )
                }
            }

            if (round < normalizedRounds - 1 && normalizedInterval > 0) {
                log.info("等待 ${normalizedInterval} ms 后进入下一轮增量扫描")
                delay(normalizedInterval.toLong())
            }

            val dexFiles = memoryDir.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".dex") }
                .sortedBy { it.path }
                .toList()
            result = DexForgeMemoryScanResult(
                ok = dexFiles.isNotEmpty(),
                title = if (dexFiles.isNotEmpty()) "DEXFORGE maps 内存扫描完成" else "maps 扫描暂未发现 DEX",
                detail = buildString {
                    appendLine("PIDs: ${pids.joinToString()}")
                    appendLine("候选内存段: $regionCount")
                    appendLine("扫描原始字节: ${totalBytes / 1024} KB")
                    appendLine("DEX: ${dexFiles.size} 个")
                }.trim(),
                pids = pids,
                regionCount = regionCount,
                scannedBytes = totalBytes,
                dexFiles = dexFiles,
                logs = log.snapshot()
            )
            if (dexFiles.isNotEmpty() || round == normalizedRounds) return@repeat
            PrivilegedCommandGuard.runShell(
                action = "MemoryWait",
                command = "sleep 1",
                timeoutMs = 10_000L,
                pkg = packageName,
                description = "等待下一轮内存扫描"
            )
        }
        result
    }

    private suspend fun resolvePids(
        packageName: String,
        launchIfNeeded: Boolean,
        waitSeconds: Int,
        log: DexForgeRunLog
    ): List<Int> {
        var output = PrivilegedCommandGuard.runShell(
            action = "MemoryPids",
            command = "pidof $packageName",
            timeoutMs = 10_000L,
            pkg = packageName,
            description = "查询内存扫描目标进程 PID"
        ).output.trim()
        if (output.isBlank() && launchIfNeeded) {
            log.info("目标未运行，尝试拉起应用")
            PrivilegedCommandGuard.runShell(
                action = "MemoryRelaunch",
                command = "am force-stop $packageName",
                timeoutMs = 10_000L,
                pkg = packageName,
                description = "重启目标应用以便内存扫描"
            )
            PrivilegedCommandGuard.runShell(
                action = "MemoryRelaunch",
                command = "monkey -p $packageName -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1",
                timeoutMs = 15_000L,
                pkg = packageName,
                description = "通过 launcher 拉起目标应用"
            )
            PrivilegedCommandGuard.runShell(
                action = "MemoryWait",
                command = "sleep ${waitSeconds.coerceIn(1, 60)}",
                timeoutMs = (waitSeconds + 5) * 1000L,
                pkg = packageName,
                description = "等待壳解密完成"
            )
            output = PrivilegedCommandGuard.runShell(
                action = "MemoryPids",
                command = "pidof $packageName",
                timeoutMs = 10_000L,
                pkg = packageName,
                description = "复核内存扫描目标进程 PID"
            ).output.trim()
        }
        return output.split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .mapNotNull { it.toIntOrNull() }
    }

    private fun parseMaps(maps: String): List<DexForgeRegion> = maps.lineSequence().mapNotNull { line ->
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 5) return@mapNotNull null
        val range = parts[0].split("-")
        if (range.size != 2) return@mapNotNull null
        val start = runCatching { range[0].toLong(16) }.getOrNull() ?: return@mapNotNull null
        val end = runCatching { range[1].toLong(16) }.getOrNull() ?: return@mapNotNull null
        val offset = runCatching { parts[2].toLong(16) }.getOrNull() ?: 0L
        val path = if (parts.size >= 6) parts[5] else ""
        if (end <= start) return@mapNotNull null
        DexForgeRegion(start, end, parts[1], offset, path)
    }.toList()

    private fun select(all: List<DexForgeRegion>, deep: Boolean, maxBytes: Long): List<DexForgeRegion> {
        val primary = mutableListOf<DexForgeRegion>()
        val secondary = mutableListOf<DexForgeRegion>()
        all.forEach { region ->
            if (!region.perms.startsWith("r")) return@forEach
            val size = region.size
            if (size < MIN_REGION_BYTES || size > MAX_REGION_BYTES) return@forEach
            val lowerPath = region.path.lowercase()
            if (lowerPath.endsWith(".apk") || lowerPath.endsWith(".zip")) return@forEach
            if (isDexLike(lowerPath)) {
                primary.add(region)
            } else if (deep && !region.perms.startsWith("r-x")) {
                val anonymous = region.path.isEmpty() || region.path.startsWith("[anon:")
                if (anonymous && size in DEEP_ANON_MIN..DEEP_ANON_MAX) secondary.add(region)
            }
        }

        val merged = mutableListOf<DexForgeRegion>()
        var total = 0L
        (primary + secondary).sortedBy { it.start }.forEach { region ->
            if (merged.size >= MAX_REGIONS || total + region.size > maxBytes) return@forEach
            val last = merged.lastOrNull()
            if (last != null && last.end == region.start && last.path == region.path) {
                merged[merged.lastIndex] = last.copy(end = region.end)
            } else {
                merged.add(region)
            }
            total += region.size
        }
        return merged
    }

    private fun isDexLike(path: String): Boolean = path.contains("dex") ||
        path.contains("dalvik") ||
        path.contains("memfd") ||
        path.endsWith(".odex") ||
        path.endsWith(".vdex") ||
        path.endsWith(".oat") ||
        path.contains("[anon:.bss]")

    private suspend fun dumpRegion(pid: Int, region: DexForgeRegion, raw: File): Boolean {
        raw.parentFile?.mkdirs()
        var block = if (region.start % 65536L == 0L) 65536L else 4096L
        var start = region.start and (block - 1).inv()
        var end = (region.end + block - 1) and (block - 1).inv()
        var count = (end - start) / block
        PrivilegedCommandGuard.runShell(
            action = "MemoryDumpRegion",
            command = "dd if=/proc/$pid/mem of=${quote(raw.absolutePath)} bs=$block skip=${start / block} count=$count 2>/dev/null; " +
                "chmod 644 ${quote(raw.absolutePath)}",
            timeoutMs = 180_000L,
            description = "转储进程内存段或对应文件段"
            )
        if (raw.exists() && raw.length() >= MIN_REGION_BYTES) return true

        block = 4096L
        start = region.start and (block - 1).inv()
        end = (region.end + block - 1) and (block - 1).inv()
        count = (end - start) / block
        PrivilegedCommandGuard.runShell(
            action = "MemoryDumpRegion",
            command = "dd if=/proc/$pid/mem of=${quote(raw.absolutePath)} bs=$block skip=${start / block} count=$count 2>/dev/null; " +
                "chmod 644 ${quote(raw.absolutePath)}",
            timeoutMs = 180_000L,
            description = "转储进程内存段或对应文件段"
            )
        if (raw.exists() && raw.length() >= MIN_REGION_BYTES) return true

        if (region.path.startsWith("/")) {
            val fileBlock = 64L * 1024
            val alignedOffset = region.fileOffset and (fileBlock - 1).inv()
            val delta = region.fileOffset - alignedOffset
            val want = (region.size + delta + fileBlock - 1) / fileBlock
            PrivilegedCommandGuard.runShell(
                action = "MemoryDumpRegion",
                command = "dd if=${quote(region.path)} of=${quote(raw.absolutePath)} bs=$fileBlock skip=${alignedOffset / fileBlock} count=$want 2>/dev/null; " +
                    "chmod 644 ${quote(raw.absolutePath)}",
                timeoutMs = 180_000L,
                description = "转储进程内存段或对应文件段"
                )
        }
        return raw.exists() && raw.length() > 0
    }

    private fun carve(
        raw: File,
        source: String,
        outDir: File,
        shas: MutableSet<String>,
        nextSeq: Int,
        log: DexForgeRunLog
    ): Int {
        if (!raw.exists() || raw.length() < 112) return nextSeq
        var seq = nextSeq
        runCatching {
            RandomAccessFile(raw, "r").use { raf ->
                val len = raf.length()
                val buffer = ByteArray(1 shl 20)
                var pos = 0L
                while (pos + 112 <= len) {
                    val want = minOf(buffer.size.toLong(), len - pos).toInt()
                    raf.seek(pos)
                    val read = raf.read(buffer, 0, want)
                    if (read <= 0) break
                    var index = 0
                    while (true) {
                        val magicIndex = findMagic(buffer, read, index)
                        if (magicIndex < 0) break
                        val absolute = pos + magicIndex
                        seq = handleDex(raf, absolute, len, source, outDir, shas, seq, log)
                        index = magicIndex + 4
                    }
                    if (read < want) break
                    pos += read - 7
                }
            }
        }.onFailure { log.error("解析内存段失败: ${it.message ?: it.javaClass.simpleName}") }
        return seq
    }

    private fun findMagic(bytes: ByteArray, length: Int, from: Int): Int {
        var i = from
        while (i + 8 <= length) {
            if (bytes[i] == 'd'.code.toByte() && bytes[i + 1] == 'e'.code.toByte() &&
                bytes[i + 2] == 'x'.code.toByte() && bytes[i + 3] == '\n'.code.toByte() &&
                bytes[i + 4] in '0'.code.toByte()..'9'.code.toByte()
            ) return i
            if (bytes[i] == 'c'.code.toByte() && bytes[i + 1] == 'd'.code.toByte() &&
                bytes[i + 2] == 'e'.code.toByte() && bytes[i + 3] == 'x'.code.toByte()
            ) return i
            i++
        }
        return -1
    }

    private fun handleDex(
        raf: RandomAccessFile,
        position: Long,
        fileLength: Long,
        source: String,
        outDir: File,
        shas: MutableSet<String>,
        nextSeq: Int,
        log: DexForgeRunLog
    ): Int {
        val header = ByteArray(112)
        if (raf.read(header, 0, 112) != 112) return nextSeq

        val compact = header[0] == 'c'.code.toByte() && header[1] == 'd'.code.toByte() &&
            header[2] == 'e'.code.toByte() && header[3] == 'x'.code.toByte()
        if (compact) {
            log.warn("发现 CompactDex，当前一期不转换为标准 DEX：$source")
            return nextSeq
        }
        if (header[0] != 'd'.code.toByte() || header[1] != 'e'.code.toByte() ||
            header[2] != 'x'.code.toByte() || header[3] != '\n'.code.toByte()
        ) return nextSeq

        val version = (header[4].toInt() - '0'.code) * 100 +
            (header[5].toInt() - '0'.code) * 10 +
            (header[6].toInt() - '0'.code)
        if (version < 35 || version > 41 || header[7] != 0.toByte()) return nextSeq

        var fileSize = le32(header, 32)
        val endian = le32(header, 40)
        val mapOff = le32(header, 52)
        val stringIdsSize = le32(header, 56)
        val typeIdsSize = le32(header, 64)
        var classDefsSize = le32(header, 96)
        var classDefsOff = le32(header, 100)
        if (endian != 0x12345678) return nextSeq
        val remain = fileLength - position
        if (mapOff <= 0 || mapOff > MAX_DEX_BYTES) return nextSeq

        var rebuilt = false
        if (fileSize < 112 || fileSize > MAX_DEX_BYTES || fileSize > remain) {
            val rebuiltSize = rebuildSize(raf, position, remain, mapOff)
            if (rebuiltSize <= 0) return nextSeq
            fileSize = rebuiltSize
            rebuilt = true
        }
        if (mapOff >= fileSize) return nextSeq
        if (stringIdsSize < 0 || stringIdsSize > 2_000_000 || typeIdsSize < 0 || typeIdsSize > 2_000_000) return nextSeq
        if (classDefsSize < 0 || classDefsSize > 2_000_000) return nextSeq
        if (classDefsSize == 0) {
            val mapSection = readMapSection(raf, position, mapOff, 0x0006)
            if (mapSection != null) {
                classDefsSize = mapSection[0]
                classDefsOff = mapSection[1]
                rebuilt = true
            }
        }
        if (classDefsSize == 0 && stringIdsSize == 0) return nextSeq

        val dex = ByteArray(fileSize)
        var offset = 0
        while (offset < fileSize) {
            val read = raf.read(dex, offset, fileSize - offset)
            if (read <= 0) return nextSeq
            offset += read
        }

        put32(dex, 32, fileSize)
        put32(dex, 36, 112)
        put32(dex, 96, classDefsSize)
        put32(dex, 100, classDefsOff)
        val signature = MessageDigest.getInstance("SHA-1").digest(dex.copyOfRange(32, fileSize))
        System.arraycopy(signature, 0, dex, 12, 20)
        val adler = Adler32()
        adler.update(dex, 12, fileSize - 12)
        put32(dex, 8, adler.value.toInt())

        val sha = sha256(dex)
        if (!shas.add(sha)) return nextSeq

        val name = "dex_%04d_%s.dex".format(nextSeq, sha.take(8))
        File(outDir, name).writeBytes(dex)
        if (rebuilt) log.warn("修复异常 DEX 头：$source → ${fileSize / 1024} KB")
        log.ok("提取 $name · ${fileSize / 1024} KB · $source")
        return nextSeq + 1
    }

    private fun rebuildSize(raf: RandomAccessFile, position: Long, remain: Long, mapOff: Int): Int {
        if (mapOff < 112 || mapOff + 4 > remain) return -1
        val bytes = ByteArray(4)
        raf.seek(position + mapOff)
        if (raf.read(bytes, 0, 4) != 4) return -1
        val count = le32(bytes, 0)
        if (count <= 0 || count > 512) return -1
        val end = mapOff + 4 + 12L * count
        if (end < 112 || end > remain || end > MAX_DEX_BYTES) return -1
        return ((end + 3) and 3).toInt()
    }

    private fun readMapSection(raf: RandomAccessFile, position: Long, mapOff: Int, wantedType: Int): IntArray? {
        if (mapOff < 112) return null
        val countBytes = ByteArray(4)
        raf.seek(position + mapOff)
        if (raf.read(countBytes, 0, 4) != 4) return null
        val count = le32(countBytes, 0)
        if (count <= 0 || count > 512) return null
        val entry = ByteArray(12)
        for (index in 0 until count) {
            raf.seek(position + mapOff + 4 + index * 12L)
            if (raf.read(entry, 0, 12) != 12) return null
            val type = (entry[0].toInt() and 0xff) or ((entry[1].toInt() and 0xff) shl 8)
            if (type == wantedType) return intArrayOf(le32(entry, 4), le32(entry, 8))
        }
        return null
    }

    private fun le32(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or
            ((bytes[offset + 3].toInt() and 0xff) shl 24)

    private fun put32(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xff).toByte()
        bytes[offset + 1] = ((value shr 8) and 0xff).toByte()
        bytes[offset + 2] = ((value shr 16) and 0xff).toByte()
        bytes[offset + 3] = ((value shr 24) and 0xff).toByte()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun quote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"
}
