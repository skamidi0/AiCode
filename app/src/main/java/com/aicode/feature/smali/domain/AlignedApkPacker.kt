package com.aicode.feature.smali.domain

import java.io.File
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * 纯 JVM 的 APK 重打包器（等价 zipalign 4 字节对齐 + 旧 v1 签名清理）。
 *
 * 规则：
 * - 按原 ZIP 条目顺序复制，保留原始压缩方式（STORED/DEFLATED）；
 * - 仅替换被修改的 classesN.dex 字节，其余条目原样（解压后按原方式重新写入）；
 * - 删除 META-INF 下 .SF/.RSA/.DSA/.EC，并把 MANIFEST.MF 裁剪为仅主属性段
 *   （旧的逐条目摘要随签名失效，apksig v1 会重新生成）；
 * - 所有 STORED 条目的**数据起始偏移**按 4 字节对齐：通过在本地文件头写入
 *   合法的 ZIP extra TLV（id=0xCAFE）补齐，对齐发生在签名之前。
 *
 * 不依赖本机 zipalign 二进制，可在 JVM 单测中直接验证。
 */
object AlignedApkPacker {

    data class PackResult(
        val output: File,
        val changedEntries: List<String>,
        val removedSignatureEntries: List<String>,
        val alignedStoredEntries: Int
    )

    private const val EXTRA_ALIGN_ID = 0xCAFE
    private const val ALIGNMENT = 4

    /**
     * @param replacements 条目名 -> 新字节（当前只允许目标 dex）
     */
    fun pack(
        originalApk: File,
        outputApk: File,
        replacements: Map<String, ByteArray>
    ): PackResult {
        outputApk.parentFile?.mkdirs()
        val changed = ArrayList<String>()
        val removedSig = ArrayList<String>()
        var alignedCount = 0

        ZipFile(originalApk).use { zf ->
            outputApk.outputStream().use { rawOut ->
                // 不能在 CountingOutputStream 外再包 BufferedOutputStream：
                // 缓冲未 flush 时 counting.count 会滞后于真实文件偏移，导致 STORED
                // 条目对齐 extra 计算错误。ZipOutputStream 自身已对 DEFLATED 做缓冲，
                // STORED 按整块字节写入，无需额外外层缓冲。
                val counting = CountingOutputStream(rawOut)
                ZipOutputStream(counting).use { zos ->
                    val entries = zf.entries().asSequence().toList()
                    for (entry in entries) {
                        val name = entry.name
                        if (isSignatureEntry(name)) {
                            removedSig.add(name)
                            continue
                        }

                        val isManifest = name.equals("META-INF/MANIFEST.MF", ignoreCase = true)
                        val replacement = replacements[name]

                        val rawBytes = when {
                            replacement != null -> {
                                changed.add(name)
                                replacement
                            }
                            isManifest -> stripManifest(zf.readEntryBytes(entry))
                            else -> zf.readEntryBytes(entry)
                        }

                        val outEntry = ZipEntry(name)
                        outEntry.method = entry.method

                        if (entry.method == ZipEntry.STORED) {
                            // STORED 必须预置 size/crc，ZipOutputStream 才不会写数据描述符，
                            // 我们才能在 putNextEntry 前精确计算并补齐对齐 extra。
                            val crc = CRC32().apply { update(rawBytes) }.value
                            outEntry.size = rawBytes.size.toLong()
                            outEntry.compressedSize = rawBytes.size.toLong()
                            outEntry.crc = crc
                            val nameBytes = name.toByteArray(Charsets.UTF_8)
                            val dataStartWithoutExtra =
                                counting.count + LOCAL_HEADER_FIXED_SIZE + nameBytes.size
                            val need = ((ALIGNMENT - (dataStartWithoutExtra % ALIGNMENT)) % ALIGNMENT).toInt()
                            if (need > 0) {
                                // extra 至少要能容纳 4 字节 TLV 头；need=1..3 时补到 need+4。
                                val extraLen = if (need < TLV_HEADER_SIZE) need + TLV_HEADER_SIZE else need
                                outEntry.extra = buildPaddingExtra(extraLen)
                                alignedCount++
                            }
                        } else {
                            // DEFLATED：压缩数据不要求对齐；交给 ZipOutputStream 重新压缩。
                            outEntry.extra = null
                        }

                        zos.putNextEntry(outEntry)
                        zos.write(rawBytes)
                        zos.closeEntry()
                    }
                    zos.finish()
                }
            }
        }
        return PackResult(outputApk, changed, removedSig, alignedCount)
    }

    /** 是否为旧 v1 签名相关条目（.SF/.RSA/.DSA/.EC，位于 META-INF 直接子级）。 */
    fun isSignatureEntry(name: String): Boolean {
        if (!name.startsWith("META-INF/", ignoreCase = true)) return false
        val rest = name.substring("META-INF/".length)
        if (rest.isEmpty() || rest.contains('/')) return false // 目录或子目录条目
        val upper = rest.uppercase()
        return upper.endsWith(".SF") || upper.endsWith(".RSA") ||
            upper.endsWith(".DSA") || upper.endsWith(".EC")
    }

    /**
     * 把 MANIFEST.MF 裁剪为仅主属性段（第一个空行之前）。
     * 旧的逐条目摘要在 dex 改动后必然失效；apksig v1 签名会重新计算。
     */
    fun stripManifest(bytes: ByteArray): ByteArray {
        val text = String(bytes, Charsets.UTF_8)
        val firstBlank = Regex("\r\n\r\n|\n\n|\r\r\n").find(text)
        val main = if (firstBlank != null) {
            text.substring(0, firstBlank.range.first)
        } else {
            text
        }
        // 规范换行并保留结尾空行（主段与后续条目段之间的分隔）。
        return (main.trimEnd() + "\n\n").toByteArray(Charsets.UTF_8)
    }

    internal fun buildPaddingExtra(totalExtraLen: Int): ByteArray {
        require(totalExtraLen >= TLV_HEADER_SIZE) { "extra 长度至少为 4" }
        val dataLen = totalExtraLen - TLV_HEADER_SIZE
        val buf = ByteArray(totalExtraLen)
        // header id (LE)
        buf[0] = (EXTRA_ALIGN_ID and 0xff).toByte()
        buf[1] = ((EXTRA_ALIGN_ID shr 8) and 0xff).toByte()
        // data size (LE)
        buf[2] = (dataLen and 0xff).toByte()
        buf[3] = ((dataLen shr 8) and 0xff).toByte()
        // 其余为 0 填充
        return buf
    }

    private fun ZipFile.readEntryBytes(entry: ZipEntry): ByteArray =
        getInputStream(entry).use { it.readBytes() }

    private const val LOCAL_HEADER_FIXED_SIZE = 30
    private const val TLV_HEADER_SIZE = 4

    private class CountingOutputStream(val delegate: OutputStream) : OutputStream() {
        var count: Long = 0
            private set
        override fun write(b: Int) {
            delegate.write(b)
            count++
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            count += len.toLong()
        }
        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }
}

/**
 * 测试/自检用：解析 ZIP 中央目录，返回每个条目的数据偏移与对齐情况。
 * java.util.zip.ZipEntry 不暴露本地头偏移，因此直接读 CEN/本地头字段。
 * 一期产物均为 <4GB 且不使用 ZIP64，足够覆盖单测。
 */
object ZipAlignmentInspector {

    data class EntryAlignment(
        val name: String,
        val method: Int,
        val dataOffset: Long,
        val aligned4: Boolean
    )

    private const val SIG_CEN = 0x02014b50L
    private const val SIG_EOCD = 0x06054b50L
    private const val SIG_LOCAL = 0x04034b50L

    fun inspect(file: File): List<EntryAlignment> {
        val bytes = file.readBytes()
        val eocdPos = findEocd(bytes)
        require(eocdPos >= 0) { "找不到 EOCD，不是合法 ZIP" }
        val centralOffset = readUInt32(bytes, eocdPos + 16).toInt()
        val centralCount = readUInt16(bytes, eocdPos + 10)

        val result = ArrayList<EntryAlignment>()
        var p = centralOffset
        repeat(centralCount) {
            require(readUInt32(bytes, p) == SIG_CEN) { "中央目录记录损坏 @$p" }
            val method = readUInt16(bytes, p + 10)
            val nameLen = readUInt16(bytes, p + 28)
            val extraLen = readUInt16(bytes, p + 30)
            val commentLen = readUInt16(bytes, p + 32)
            val localOffset = readUInt32(bytes, p + 42).toInt()
            val name = String(bytes, p + 46, nameLen, Charsets.UTF_8)

            require(readUInt32(bytes, localOffset) == SIG_LOCAL) {
                "本地文件头损坏：$name"
            }
            val localNameLen = readUInt16(bytes, localOffset + 26)
            val localExtraLen = readUInt16(bytes, localOffset + 28)
            val dataOffset = localOffset + 30 + localNameLen + localExtraLen
            result.add(
                EntryAlignment(
                    name = name,
                    method = method,
                    dataOffset = dataOffset.toLong(),
                    aligned4 = dataOffset % 4 == 0
                )
            )
            p += 46 + nameLen + extraLen + commentLen
        }
        return result
    }

    private fun findEocd(bytes: ByteArray): Int {
        val from = maxOf(0, bytes.size - 22 - 65535)
        for (i in bytes.size - 22 downTo from) {
            if (readUInt32(bytes, i) == SIG_EOCD) return i
        }
        return -1
    }

    private fun readUInt16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

    private fun readUInt32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xff) or
            ((b[off + 1].toLong() and 0xff) shl 8) or
            ((b[off + 2].toLong() and 0xff) shl 16) or
            ((b[off + 3].toLong() and 0xff) shl 24)
}
