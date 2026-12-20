package com.aicode.feature.loghunter.hook

import android.util.Log
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.LogRecord
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * M1 内存扫描脱壳（3.0 高级功能「运行时插入」的核心方案）。
 *
 * 原理与 GG 修改器脱壳脚本一致：加固应用运行时会把真实 dex 解密到**匿名内存**，
 * 磁盘上的 APK 里只有加密壳。这里直接扫进程自己的可读内存区域：
 * ① 读 /proc/self/maps 拿全部可读区域（重点：匿名映射与堆，dex 解密后就在那里）；
 * ② 在区域内容里搜 DEX 魔数 `dex\n035\0`；
 * ③ 命中后按 DEX 头布局读 file_size（偏移 32，小端 uint32）做合理性校验；
 * ④ 校验通过即从内存整体 dump 成 .dex 文件，落「脱壳产出」目录。
 *
 * 与 DexClassLoader 加载路径无关——壳无论用什么方式把 dex 交给 ART，
 * 只要 dex 内容在内存里出现过一次，就能被扫出来。
 *
 * 性能保护（防把设备扫卡）：
 * · 只扫匿名/堆区域，跳过 so 与文件映射；
 * · 单区域分块读取（块间重叠 48 字节 = 魔数 8 + DEX 头 40，防跨块漏检）；
 * · 单区域体积上限、单轮 dump 总数上限、单轮扫描总量上限；
 * · 按 (基址, 大小) 与内容 MD5 双重去重；
 * · 整轮扫描期间把所在线程压到最低优先级（主线程除外），任何异常都不影响目标应用；
 * · dex 按 1MB 分块边读边写边算 MD5，不再一次性分配整个 dex（最大 64MB）。
 */
object MemScan {

    /** 一次 dump 的结果 */
    data class Hit(val file: File, val size: Long, val base: Long, val md5: String)

    @Volatile
    var running: Boolean = false
        private set

    /** P2-5 修复：检查-置位必须原子，否则两个触发点（定时轮询 + 面板手动）可同时进扫描 */
    private val runningFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    var scannedBytes: Long = 0L
        private set

    @Volatile
    var lastError: String? = null

    /** 已 dump 的去重键：(base,size) 与 md5 */
    private val seenKeys = HashSet<String>()
    private val seenMd5 = HashSet<String>()

    /** DEX 魔数（供 M4 mCookie 派等处复用） */
    val DEX_MAGIC: ByteArray = Const.DEX_MAGIC

    /** 从 /proc/self/mem 读一段内存（供 M4 mCookie 派按指针取数） */
    fun readAt(addr: Long, len: Int): ByteArray? = readMem(addr, len)

    /** 单区域体积上限（超过只扫前 256MB，防极端大映射拖死设备） */
    private const val REGION_SCAN_CAP = 256L * 1024 * 1024

    /** 单轮扫描总量上限（2GB）：防大型应用一轮扫太久，拖着设备发烫卡顿 */
    private const val MAX_SCAN_BYTES_PER_ROUND = 2L * 1024 * 1024 * 1024

    /**
     * 读取块大小（1MB）。块间重叠 = 魔数 8 字节 + DEX 头 40 字节（P3-11）：
     * 只重叠魔数长度不够——贴着块尾的 dex 即便认出魔数，也没有足够字节读
     * file_size 校验，必须让上一块的 buffer 多含 48 字节才能真正闭环。
     */
    private const val CHUNK = 1024 * 1024
    private const val OVERLAP = 48

    /** dump 落盘分块大小（1MB） */
    private const val DUMP_CHUNK = 1024 * 1024

    /** 单轮最多 dump 多少个 dex */
    private const val MAX_DUMP_PER_ROUND = 24

    /** 可读内存区域 */
    private data class Region(val start: Long, val end: Long, val perms: String, val path: String) {
        val size: Long get() = end - start
        /** 匿名映射 / 堆 / .bss 段：dex 解密后最可能的藏身处 */
        val interesting: Boolean
            get() = path.isEmpty() || path.startsWith("[anon:") || path == "[heap]" ||
                    path.endsWith(":.bss") || path.contains("/data/local/tmp")
    }

    private fun regions(): List<Region> {
        val out = ArrayList<Region>()
        try {
            java.io.BufferedReader(java.io.FileReader("/proc/self/maps")).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    // 格式：start-end perms offset dev inode path
                    val sp = line.indexOf(' ')
                    if (sp <= 0) continue
                    val dash = line.indexOf('-')
                    if (dash <= 0 || dash > sp) continue
                    val start = line.substring(0, dash).toLong(16)
                    val end = line.substring(dash + 1, sp).toLong(16)
                    val perms = line.substring(sp + 1, sp + 5)
                    if (perms.length < 4 || perms[0] != 'r') continue // 只要可读
                    val path = line.substringAfterLast(' ').trim()
                    out.add(Region(start, end, perms, path))
                }
            }
        } catch (t: Throwable) {
            lastError = t.toString()
        }
        return out
    }

    /**
     * 执行一轮扫描。
     * @param outDir 产出目录（脱壳产出）
     * @param tag 文件名标记（方案来源，如 M1）
     * @param minSize 小于该体积的 dex 丢弃（过滤误命中）
     * @return 本轮 dump 出的 dex 列表
     */
    fun scanOnce(outDir: File, tag: String, minSize: Long = Const.UNPACK_MIN_DEX): List<Hit> {
        // P2-5：compareAndSet 抢占，抢不到直接返回，杜绝并发双扫
        if (!runningFlag.compareAndSet(false, true)) return emptyList()
        running = true
        // 扫描是纯后台活：把所在线程压到接近最低优先级，绝不跟目标应用的主线程抢 CPU
        // （旧版注释声称低优先级，代码却没设——大应用一开扫就感觉卡顿的来源之一）
        val cur = Thread.currentThread()
        val oldPriority = cur.priority
        val canLower = runCatching { cur !== android.os.Looper.getMainLooper().thread }.getOrDefault(true)
        if (canLower) runCatching { cur.priority = Thread.MIN_PRIORITY + 1 }
        val hits = ArrayList<Hit>()
        var roundBytes = 0L
        try {
            if (!outDir.exists()) outDir.mkdirs()
            val mem = RandomAccessFile("/proc/self/mem", "r")
            mem.use { m ->
                for (r in regions()) {
                    if (!r.interesting) continue
                    if (r.size <= 0) continue
                    if (hits.size >= MAX_DUMP_PER_ROUND) break
                    if (roundBytes >= MAX_SCAN_BYTES_PER_ROUND) break // 单轮总量封顶
                    val scanLen = minOf(r.size, REGION_SCAN_CAP)
                    var off = 0L
                    while (off < scanLen) {
                        val len = minOf(CHUNK.toLong(), scanLen - off).toInt()
                        val buf = ByteArray(len + OVERLAP)
                        val read = try {
                            m.seek(r.start + off)
                            m.read(buf, 0, len + OVERLAP)
                        } catch (_: Throwable) {
                            -1
                        }
                        if (read <= 0) break
                        // P3-11：块间重叠必须真正参与扫描。旧实现虽然多读了 OVERLAP
                        // 字节，却把 valid 裁回 len，重叠部分被丢弃——跨块边界的 dex
                        // 魔数（前 8 字节在上一块、头部不在）照样漏检。
                        // 现在 valid 含重叠部分：跨块/贴边的 dex 头由上一块完整校验，
                        // 下一块重复命中的由 seenKeys（地址×大小）去重，不会重复 dump。
                        val valid = minOf(read, len + OVERLAP)
                        scanBuffer(buf, valid, r.start + off, outDir, tag, minSize, hits)
                        // 记账只算非重叠部分，避免每块多算 OVERLAP 字节
                        val accounted = minOf(read, len)
                        scannedBytes += accounted
                        roundBytes += accounted
                        off += len
                        if (hits.size >= MAX_DUMP_PER_ROUND) break
                        if (roundBytes >= MAX_SCAN_BYTES_PER_ROUND) break
                    }
                }
            }
        } catch (t: Throwable) {
            lastError = t.toString()
            runCatching { Log.w(Const.APP_NAME, "内存扫描异常: $t") }
        } finally {
            if (canLower) runCatching { cur.priority = oldPriority }
            runningFlag.set(false)
            running = false
        }
        return hits
    }

    /** 在一块缓冲里找 DEX 魔数并逐个校验、dump */
    private fun scanBuffer(
        buf: ByteArray,
        valid: Int,
        baseAddr: Long,
        outDir: File,
        tag: String,
        minSize: Long,
        hits: MutableList<Hit>
    ) {
        var i = 0
        while (i <= valid - 8) {
            if (buf[i] == 0x64.toByte() && buf[i + 1] == 0x65.toByte() && buf[i + 2] == 0x78.toByte() &&
                buf[i + 3] == 0x0A.toByte() && buf[i + 4] == 0x30.toByte() && buf[i + 5] == 0x33.toByte() &&
                buf[i + 6] == 0x35.toByte() && buf[i + 7] == 0x00.toByte()
            ) {
                val magicAddr = baseAddr + i
                if (i + 40 <= valid) {
                    val size = readDexSize(buf, i)
                    if (size in minSize..Const.UNPACK_MAX_DEX) {
                        val key = "${magicAddr}x$size"
                        if (seenKeys.add(key)) {
                            // 流式 dump：边读边写边算 MD5，不一次性分配整个 dex
                            dumpStream(outDir, tag, magicAddr, size, minSize, hits)
                        }
                        // 跳过整个 dex，避免在 dex 内容里重复命中同一个头
                        i += size.toInt().coerceIn(1, valid - i)
                        continue
                    }
                }
            }
            i++
        }
    }

    /** DEX 头偏移 32 处是 file_size（小端 uint32） */
    private fun readDexSize(buf: ByteArray, at: Int): Long {
        val o = at + Const.DEX_OFF_SIZE
        if (o + 4 > buf.size) return -1
        return (buf[o].toLong() and 0xFF) or
                ((buf[o + 1].toLong() and 0xFF) shl 8) or
                ((buf[o + 2].toLong() and 0xFF) shl 16) or
                ((buf[o + 3].toLong() and 0xFF) shl 24)
    }

    /** 从 /proc/self/mem 读指定长度（大 dex 分段读，防单次 read 失败） */
    private fun readMem(addr: Long, len: Int): ByteArray? {
        return try {
            RandomAccessFile("/proc/self/mem", "r").use { m ->
                m.seek(addr)
                val out = ByteArray(len)
                var got = 0
                while (got < len) {
                    val n = m.read(out, got, minOf(64 * 1024, len - got))
                    if (n <= 0) break
                    got += n
                }
                if (got == len) out else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 流式 dump 一个 dex：从 /proc/self/mem 按 1MB 分块边读边写、边算 MD5。
     * 旧版一次性 readMem 整个 dex（最大 64MB），一轮最多 24 个就是反复做大对象分配，
     * 在内存紧张的目标应用里，这正是卡顿甚至 OOM 的来源之一。
     * 返回是否落成了新文件（按 MD5 去重；重复或失败会删掉半成品）。
     */
    private fun dumpStream(
        outDir: File,
        tag: String,
        addr: Long,
        size: Long,
        minSize: Long,
        hits: MutableList<Hit>
    ): Boolean {
        if (size < minSize || size > Const.UNPACK_MAX_DEX) return false
        val f = try {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.CHINA)
                .format(java.util.Date())
            File(outDir, "$stamp-$tag-${java.lang.Long.toHexString(addr)}.dex")
        } catch (_: Throwable) {
            return false
        }
        val md = try {
            MessageDigest.getInstance("MD5")
        } catch (_: Throwable) {
            return false
        }
        var left = size
        try {
            RandomAccessFile("/proc/self/mem", "r").use { m ->
                m.seek(addr)
                FileOutputStream(f).use { out ->
                    val buf = ByteArray(DUMP_CHUNK)
                    while (left > 0) {
                        val want = minOf(buf.size.toLong(), left).toInt()
                        val n = m.read(buf, 0, want)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        left -= n
                    }
                }
            }
        } catch (_: Throwable) {
        }
        if (left > 0) {
            runCatching { f.delete() }
            return false
        }
        val digest = md.digest().joinToString("") { "%02x".format(it) }
        if (!seenMd5.add(digest)) {
            runCatching { f.delete() } // 同样内容已在别处 dump 过
            return false
        }
        hits.add(Hit(f, size, addr, digest))
        return true
    }

    /** 汇报一条脱壳日志（走标准管道，dex 通道） */
    fun reportHit(pkg: String, tag: String, hit: Hit) {
        LogEngine.submit(
            LogRecord(
                level = "I",
                kind = "UNPACK",
                className = "unpack://$tag",
                methodName = hit.file.name,
                params = "base=0x${java.lang.Long.toHexString(hit.base)}",
                result = "${hit.size / 1024}KB md5=${hit.md5.take(12)}",
                throwable = ""
            ),
            force = true
        )
    }

    fun reset() {
        seenKeys.clear()
        seenMd5.clear()
    }
}
