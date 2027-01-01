package com.aicode.feature.smali

import com.aicode.feature.smali.domain.axml.AxmlStringPool
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 字符串池编解码/重建的纯 JVM 测试。
 * UTF-16 用真实二进制夹具；UTF-8 用手工构造的最小字符串池 chunk（覆盖双字节长度前缀与多字节字符）。
 */
class AxmlStringPoolTest {

    private val realManifest: ByteArray by lazy {
        javaClass.getResourceAsStream("/smali/AndroidManifest.xml")!!.use { it.readBytes() }
    }

    @Test fun utf16RealPool_parseAndRoundtripWithoutChange() {
        val pool = AxmlStringPool.parse(realManifest, 8)
        assertEquals(156, pool.stringCount)
        assertEquals(false, pool.utf8)

        // 用原值重建，应得到与原 pool chunk 完全一致的字节（偏移/长度/对齐/样式均不变）。
        val rebuilt = AxmlStringPool.rebuild(pool, emptyMap())
        assertArrayEquals(pool.chunkBytes, rebuilt)
    }

    @Test fun utf16VariableLength_rebuildKeepsIndexAndDecodesNewValue() {
        val pool = AxmlStringPool.parse(realManifest, 8)
        val idx = 39 // versionName 字符串（真实夹具），可编辑字符串值
        val old = pool.strings[idx]
        val longer = "$old-suffix-超长内容-2027"

        val rebuilt = AxmlStringPool.rebuild(pool, mapOf(idx to longer))
        val reparsed = AxmlStringPool.parse(prependTopHeader(rebuilt), 8)

        assertEquals(pool.stringCount, reparsed.stringCount)
        assertEquals(longer, reparsed.strings[idx])
        // 其它索引内容保持不变
        pool.strings.indices.forEach { i ->
            if (i != idx) assertEquals("index $i 被意外改动", pool.strings[i], reparsed.strings[i])
        }
        // 偏移表项数不变（字符串数量不变）
        assertEquals(pool.offsets.size, reparsed.offsets.size)
    }

    @Test fun utf16ShorterAndEmpty_rebuild() {
        val pool = AxmlStringPool.parse(realManifest, 8)
        val idx = 127 // package 字符串
        val rebuilt = AxmlStringPool.rebuild(pool, mapOf(idx to ""))
        val reparsed = AxmlStringPool.parse(prependTopHeader(rebuilt), 8)
        assertEquals("", reparsed.strings[idx])
        assertEquals(pool.stringCount, reparsed.stringCount)
    }

    @Test fun utf8Pool_encodeDecodeAndRebuild() {
        val strings = listOf("", "android", "http://schemas.android.com/apk/res/android", "label", "应用名", "a😀b")
        val chunk = buildUtf8Pool(strings)
        val file = prependTopHeader(chunk)
        val pool = AxmlStringPool.parse(file, 8)

        assertEquals(true, pool.utf8)
        assertEquals(strings, pool.strings)

        val replaced = "新的应用显示名😀"
        val rebuilt = AxmlStringPool.rebuild(pool, mapOf(4 to replaced))
        val reparsed = AxmlStringPool.parse(prependTopHeader(rebuilt), 8)
        assertEquals(replaced, reparsed.strings[4])
        assertEquals("a😀b", reparsed.strings[5])
        assertEquals(strings.size, reparsed.stringCount)
    }

    @Test fun encodeRecord_utf8LengthPrefixes() {
        // 单字节长度、双字节长度（>0x7fff 用高位置位）路径不在这里触发（长度远小于 0x8000），
        // 但多字节 UTF-8 字节长度与 UTF-16 码元长度必须分别编码。
        val rec = AxmlStringPool.encodeRecord("应用", utf8 = true)
        // "应"=E5 BA 94 (3B), "用"=E7 94 A8 (3B) => 6 字节内容；UTF-16 码元数=2。
        // 标准 UTF-8 AXML 长度前缀为 1/2 字节变长：两个长度均 <0x80，各 1 字节；
        // 布局：utf16Len(1) + utf8Len(1) + 6 内容 + NUL(1) = 9。
        assertEquals(1 + 1 + 6 + 1, rec.size)
    }

    private fun prependTopHeader(poolChunk: ByteArray): ByteArray {
        // 顶层 RES_XML chunk 头（type=0x0003, headerSize=8, size=8+poolChunk.size）。
        val top = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(0x0003.toShort()).putShort(8.toShort())
            .putInt(8 + poolChunk.size)
            .array()
        return top + poolChunk
    }

    /** 构造无样式的 UTF-8 字符串池 chunk（仅 pool 自身）。 */
    private fun buildUtf8Pool(strings: List<String>): ByteArray {
        val records = strings.map { AxmlStringPool.encodeRecord(it, utf8 = true) }
        val count = strings.size
        val stringsStart = 28 + count * 4
        var dataLen = 0
        val offsets = IntArray(count)
        records.forEachIndexed { i, r -> offsets[i] = dataLen; dataLen += r.size }
        val padded = (dataLen + 3) and 3.inv()
        val chunkSize = stringsStart + padded

        val buf = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0x0001.toShort())
        buf.putShort(28.toShort())
        buf.putInt(chunkSize)
        buf.putInt(count)
        buf.putInt(0) // styleCount
        buf.putInt(0x00000100) // UTF8 flag
        buf.putInt(stringsStart)
        buf.putInt(0) // stylesStart
        offsets.forEach { buf.putInt(it) }
        var p = stringsStart
        records.forEach { r -> buf.position(p); buf.put(r); p += r.size }
        return buf.array()
    }
}
