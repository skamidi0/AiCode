package com.aicode.feature.smali.domain.axml

import com.aicode.feature.smali.domain.SmaliPatchException

/**
 * 二进制 AXML 字符串池（RES_STRING_POOL_TYPE = 0x0001）的最小解析与保结构重建。
 *
 * 设计边界：
 * - 只读/只改字符串数据；字符串数量、顺序、索引、flags、styles 与资源映射均保持不变；
 * - 等长记录走原地字节覆盖（连 pool chunk 大小都不变），不等长走整池重建，
 *   重建时 styles 原始字节整体搬迁，后续 XML chunk 原样跟随；
 * - 不新增/删除字符串，不修改 resource map。
 *
 * 纯 JVM 实现，不依赖 Android 框架。
 */
class AxmlStringPool private constructor(
    val strings: List<String>,
    val utf8: Boolean,
    /** 字符串池 chunk 在整个 AXML 文件中的起始偏移。 */
    val chunkStart: Int,
    val chunkSize: Int,
    val stringsStart: Int,
    val stylesStart: Int,
    val styleCount: Int,
    val offsets: IntArray,
    /** 原始字符串池 chunk 完整字节（含 header/offsets/data/styles）。 */
    val chunkBytes: ByteArray
) {
    val stringCount: Int get() = strings.size

    companion object {
        const val TYPE = 0x0001
        const val HEADER_SIZE = 28
        const val FLAG_UTF8 = 0x00000100

        fun parse(file: ByteArray, poolStart: Int): AxmlStringPool {
            if (poolStart + HEADER_SIZE > file.size) {
                throw corrupt("字符串池头部越界")
            }
            val type = u16(file, poolStart)
            if (type != TYPE) throw corrupt("首个 chunk 不是字符串池（type=0x${hex(type)}）")
            val headerSize = u16(file, poolStart + 2)
            if (headerSize != HEADER_SIZE) {
                throw corrupt("字符串池 headerSize=$headerSize（期望 28）")
            }
            val chunkSize = u32(file, poolStart + 4)
            if (chunkSize < HEADER_SIZE || poolStart + chunkSize > file.size) {
                throw corrupt("字符串池 chunkSize=$chunkSize 越界或被截断")
            }
            val count = u32(file, poolStart + 8)
            val styleCount = u32(file, poolStart + 12)
            val flags = u32(file, poolStart + 16)
            val stringsStart = u32(file, poolStart + 20)
            val stylesStart = u32(file, poolStart + 24)
            if (stringsStart < HEADER_SIZE || stringsStart > chunkSize) {
                throw corrupt("stringsStart=$stringsStart 非法")
            }
            if (styleCount > 0 && (stylesStart == 0 || stylesStart > chunkSize)) {
                throw corrupt("stylesStart=$stylesStart 非法（styleCount=$styleCount）")
            }
            val offsetsBase = poolStart + HEADER_SIZE
            val offsetsEnd = offsetsBase + count * 4
            if (offsetsEnd > poolStart + stringsStart) {
                throw corrupt("字符串偏移表与字符串数据区重叠或越界")
            }
            val offsets = IntArray(count) { i -> u32(file, offsetsBase + i * 4) }
            val dataBase = poolStart + stringsStart
            val strings = ArrayList<String>(count)
            for (i in 0 until count) {
                val off = offsets[i]
                if (off < 0 || dataBase + off > poolStart + chunkSize) {
                    throw corrupt("字符串 $i 偏移 $off 越界")
                }
                val absolute = dataBase + off
                strings += decodeString(file, absolute, utf8 = flags and FLAG_UTF8 != 0)
            }
            return AxmlStringPool(
                strings = strings,
                utf8 = flags and FLAG_UTF8 != 0,
                chunkStart = poolStart,
                chunkSize = chunkSize,
                stringsStart = stringsStart,
                stylesStart = stylesStart,
                styleCount = styleCount,
                offsets = offsets,
                chunkBytes = file.copyOfRange(poolStart, poolStart + chunkSize)
            )
        }

        /** 解码单个字符串（[pos] 指向长度前缀）。 */
        fun decodeString(file: ByteArray, pos: Int, utf8: Boolean): String {
            return if (utf8) {
                // UTF-8 字符串：先 UTF-16 码元数，再 UTF-8 字节数；两者均为 1/2 字节变长编码
                // （高位 0x80 表示双字节，与 UTF-16 的 0x8000/u16 方案不同）。
                val (utf16Len, n1) = decodeUtf8Length(file, pos)
                val lenPos = pos + n1
                val (byteLen, n2) = decodeUtf8Length(file, lenPos)
                val contentStart = lenPos + n2
                if (contentStart + byteLen > file.size) {
                    throw corrupt("UTF-8 字符串内容越界")
                }
                String(file, contentStart, byteLen, Charsets.UTF_8)
            } else {
                val (charLen, n) = decodeLength(file, pos)
                val contentStart = pos + n
                val byteLen = charLen * 2
                if (contentStart + byteLen > file.size) {
                    throw corrupt("UTF-16 字符串内容越界")
                }
                String(file, contentStart, byteLen, Charsets.UTF_16LE)
            }
        }

        /** 编码单个字符串为「长度前缀 + 内容 + 终止符」记录（不含 offsets 表）。 */
        fun encodeRecord(value: String, utf8: Boolean): ByteArray {
            return if (utf8) {
                val utf8Bytes = value.toByteArray(Charsets.UTF_8)
                val utf16Units = value.length
                val out = ByteArray(
                    utf8LengthSize(utf16Units) +
                        utf8LengthSize(utf8Bytes.size) +
                        utf8Bytes.size + 1
                )
                var p = 0
                p = writeUtf8Length(out, p, utf16Units)
                p = writeUtf8Length(out, p, utf8Bytes.size)
                System.arraycopy(utf8Bytes, 0, out, p, utf8Bytes.size)
                p += utf8Bytes.size
                out[p] = 0 // UTF-8 单字节 NUL
                out
            } else {
                val utf16Bytes = value.toByteArray(Charsets.UTF_16LE)
                val out = ByteArray(lengthEncodingSize(value.length) + utf16Bytes.size + 2)
                var p = writeLength(out, 0, value.length)
                System.arraycopy(utf16Bytes, 0, out, p, utf16Bytes.size)
                p += utf16Bytes.size
                out[p] = 0
                out[p + 1] = 0 // UTF-16LE NUL
                out
            }
        }

        /**
         * 重建整个字符串池 chunk。
         *
         * @param replacements 仅允许替换已有索引；key 必须在 [strings] 范围内。
         */
        fun rebuild(original: AxmlStringPool, replacements: Map<Int, String>): ByteArray {
            val count = original.stringCount
            val utf8 = original.utf8
            val records = Array(count) { i ->
                encodeRecord(replacements[i] ?: original.strings[i], utf8)
            }

            // 偏移表长度固定（count*4），styles 偏移表数量固定（styleCount*4），
            // 因此 stringsStart 与原池一致。
            val tableBytes = count * 4 + original.styleCount * 4
            val stringsStart = HEADER_SIZE + tableBytes
            var dataLen = 0
            val offsets = IntArray(count)
            records.forEachIndexed { i, rec ->
                offsets[i] = dataLen
                dataLen += rec.size
            }
            val paddedDataLen = (dataLen + 3) and 3.inv()
            val stylesBytes: ByteArray? = if (original.styleCount > 0) {
                val start = original.stylesStart
                require(start >= stringsStart) { "stylesStart 位于字符串数据之前" }
                original.chunkBytes.copyOfRange(start, original.chunkSize)
            } else {
                null
            }
            val stylesStart = if (stylesBytes != null) {
                stringsStart + paddedDataLen
            } else {
                0
            }
            val chunkSize = if (stylesBytes != null) {
                stylesStart + stylesBytes.size
            } else {
                stringsStart + paddedDataLen
            }

            val out = ByteArray(chunkSize)
            // header
            writeU16(out, 0, TYPE)
            writeU16(out, 2, HEADER_SIZE)
            writeU32(out, 4, chunkSize)
            writeU32(out, 8, count)
            writeU32(out, 12, original.styleCount)
            writeU32(out, 16, if (utf8) FLAG_UTF8 else 0)
            writeU32(out, 20, stringsStart)
            writeU32(out, 24, stylesStart)
            // string offsets
            for (i in 0 until count) writeU32(out, HEADER_SIZE + i * 4, offsets[i])
            // style offsets 表（styleCount>0 时）原样拷贝；样式 span 字节随后整体搬迁。
            if (original.styleCount > 0) {
                val styleTableBase = HEADER_SIZE + count * 4
                System.arraycopy(
                    original.chunkBytes, styleTableBase,
                    out, styleTableBase, original.styleCount * 4
                )
            }
            // 字符串数据
            var p = stringsStart
            records.forEach { rec ->
                System.arraycopy(rec, 0, out, p, rec.size)
                p += rec.size
            }
            // 尾部对齐填充（0）
            // styles 原样搬迁（其内部 span 引用的是字符串索引与字符区间，不依赖字节偏移）
            if (stylesBytes != null) {
                System.arraycopy(stylesBytes, 0, out, stylesStart, stylesBytes.size)
            }
            return out
        }

        /** 等长记录原地覆盖；返回 true 表示已在原 chunk 上完成（无需重建）。 */
        fun overwriteInPlace(pool: AxmlStringPool, index: Int, newValue: String): Boolean {
            val oldRecord = encodeRecord(pool.strings[index], pool.utf8)
            val newRecord = encodeRecord(newValue, pool.utf8)
            if (oldRecord.size != newRecord.size) return false
            val dataBase = pool.stringsStart
            val recordStart = dataBase + pool.offsets[index]
            // chunkBytes 是独立副本，直接改其内容；调用方负责写回文件对应位置。
            System.arraycopy(newRecord, 0, pool.chunkBytes, recordStart, newRecord.size)
            return true
        }

        private fun decodeLength(data: ByteArray, pos: Int): Pair<Int, Int> {
            if (pos + 2 > data.size) throw corrupt("长度前缀越界")
            val first = u16(data, pos)
            return if (first and 0x8000 != 0) {
                if (pos + 4 > data.size) throw corrupt("双 u16 长度前缀越界")
                val second = u16(data, pos + 2)
                val value = ((first and 0x7fff) shl 16) or second
                value to 4
            } else {
                first to 2
            }
        }

        private fun lengthEncodingSize(length: Int): Int = if (length < 0x8000) 2 else 4

        /** UTF-8 字符串长度前缀：短值 1 字节，否则 2 字节（首字节高位 0x80）。 */
        private fun utf8LengthSize(length: Int): Int = if (length < 0x80) 1 else 2

        private fun writeUtf8Length(out: ByteArray, pos: Int, length: Int): Int {
            return if (length < 0x80) {
                out[pos] = length.toByte()
                pos + 1
            } else {
                out[pos] = (0x80 or ((length ushr 8) and 0x7f)).toByte()
                out[pos + 1] = (length and 0xff).toByte()
                pos + 2
            }
        }

        private fun decodeUtf8Length(data: ByteArray, pos: Int): Pair<Int, Int> {
            if (pos >= data.size) throw corrupt("UTF-8 长度前缀越界")
            val first = data[pos].toInt() and 0xff
            return if (first and 0x80 == 0) {
                first to 1
            } else {
                if (pos + 1 >= data.size) throw corrupt("UTF-8 双字节长度前缀越界")
                val second = data[pos + 1].toInt() and 0xff
                (((first and 0x7f) shl 8) or second) to 2
            }
        }

        private fun writeLength(out: ByteArray, pos: Int, length: Int): Int {
            return if (length < 0x8000) {
                writeU16(out, pos, length)
                pos + 2
            } else {
                writeU16(out, pos, 0x8000 or ((length ushr 16) and 0x7fff))
                writeU16(out, pos + 2, length and 0xffff)
                pos + 4
            }
        }

        private fun u16(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)

        private fun u32(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xff) or
                ((b[o + 1].toInt() and 0xff) shl 8) or
                ((b[o + 2].toInt() and 0xff) shl 16) or
                ((b[o + 3].toInt() and 0xff) shl 24)

        private fun writeU16(b: ByteArray, o: Int, v: Int) {
            b[o] = (v and 0xff).toByte()
            b[o + 1] = ((v ushr 8) and 0xff).toByte()
        }

        private fun writeU32(b: ByteArray, o: Int, v: Int) {
            b[o] = (v and 0xff).toByte()
            b[o + 1] = ((v ushr 8) and 0xff).toByte()
            b[o + 2] = ((v ushr 16) and 0xff).toByte()
            b[o + 3] = ((v ushr 24) and 0xff).toByte()
        }

        private fun hex(v: Int): String = "%04x".format(v and 0xffff)

        private fun corrupt(msg: String): SmaliPatchException =
            SmaliPatchException(AxmlErrorCode.AXML_CORRUPT, "AXML 损坏：$msg")
    }
}
