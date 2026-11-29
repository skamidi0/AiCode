package com.aicode.feature.lsp

import android.content.Context
import android.os.Process
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * 在目标进程内部扫描自己的内存找 dex。
 *
 * 与 root 版 Dumper 同一套判定（dex\n03x 魔数 + header_size=0x70 + endian=0x12345678 + file_size 合理），
 * 区别只是这里读 /proc/self/mem，不需要任何特权。
 */
object SelfDexDumper {

    private const val CHUNK = 1 shl 20
    private const val MAX_REGION = 128L * 1024 * 1024
    private const val MAX_TOTAL = 384L * 1024 * 1024
    private const val MAX_DEX = 64 * 1024 * 1024

    @Volatile private var started = false

    fun schedule(context: Context, pkg: String) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
        }
        Thread {
            runCatching {
                // 两轮：壳常在启动几秒后才把业务 dex 解出来
                scanOnce(context, pkg, 0)
                Thread.sleep(14_000)
                scanOnce(context, pkg, 1)
            }
        }.apply { isDaemon = true; name = "aicode-lsp-dump" }.start()
    }

    private fun scanOnce(context: Context, pkg: String, pass: Int) {
        val base = context.getExternalFilesDir("aicode_lsp")
            ?: File(context.filesDir, "aicode_lsp")
        val out = File(base, "pass$pass-${System.currentTimeMillis()}").apply { mkdirs() }
        val pid = Process.myPid()
        val seen = HashSet<String>()
        var dumped = 0
        var scanned = 0L

        val mem = RandomAccessFile("/proc/$pid/mem", "r")
        val maps = File("/proc/$pid/maps").bufferedReader()
        try {
            maps.forEachLine { line ->
                if (scanned > MAX_TOTAL || dumped >= 64) return@forEachLine
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size < 2) return@forEachLine
                if (!parts[1].startsWith("r")) return@forEachLine
                val range = parts[0]
                val dash = range.indexOf('-')
                if (dash <= 0) return@forEachLine
                val start = range.substring(0, dash).toLong(16)
                val end = range.substring(dash + 1).toLong(16)
                val size = end - start
                if (size <= 0 || size > MAX_REGION) return@forEachLine
                val path = if (parts.size >= 6) parts[5] else ""
                if (path.startsWith("/system") || path.startsWith("/apex") ||
                    path.startsWith("/vendor") || path.startsWith("/product") ||
                    path.startsWith("/data/dalvik-cache")
                ) return@forEachLine
                scanned += size

                var pos = start
                while (pos < end) {
                    val len = minOf(CHUNK.toLong(), end - pos).toInt()
                    val buf = ByteArray(len)
                    try {
                        mem.seek(pos)
                        var got = 0
                        while (got < len) {
                            val n = mem.read(buf, got, len - got)
                            if (n <= 0) break
                            got += n
                        }
                        if (got < 0x70) return@while
                        for (i in 0..got - 0x70) {
                            if (!(buf[i] == 'd'.code.toByte() && buf[i + 1] == 'e'.code.toByte() &&
                                    buf[i + 2] == 'x'.code.toByte() && buf[i + 3] == '\n'.code.toByte() &&
                                    buf[i + 4] == '0'.code.toByte() && buf[i + 5] == '3'.code.toByte()))
                                continue
                            if (buf[i + 6] !in '0'.code.toByte()..'9'.code.toByte()) continue
                            val fileSize = le32(buf, i + 0x20)
                            if (le32(buf, i + 0x24) != 0x70 || le32(buf, i + 0x28) != 0x12345678) continue
                            if (fileSize < 0x70 || fileSize > MAX_DEX) continue
                            val addr = pos + i
                            if (addr + fileSize > end) continue
                            val dex = ByteArray(fileSize)
                            try {
                                mem.seek(addr)
                                var g = 0
                                while (g < fileSize) {
                                    val n = mem.read(dex, g, fileSize - g)
                                    if (n <= 0) break
                                    g += n
                                }
                                if (g != fileSize) continue
                            } catch (_: Throwable) { continue }
                            val md5 = md5(dex)
                            if (!seen.add(md5)) continue
                            dumped++
                            runCatching {
                                FileOutputStream(File(out, "classes_%02d.dex".format(dumped))).use { it.write(dex) }
                            }
                        }
                    } catch (_: Throwable) { break }
                    pos += len
                }
            }
        } finally {
            runCatching { maps.close() }
            runCatching { mem.close() }
        }
        runCatching {
            File(out, "info.txt").writeText("pkg=$pkg\npid=$pid\npass=$pass\ndumped=$dumped\n")
        }
    }

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun md5(data: ByteArray): String {
        val d = MessageDigest.getInstance("MD5").digest(data)
        return d.joinToString("") { "%02x".format(it) }
    }
}
