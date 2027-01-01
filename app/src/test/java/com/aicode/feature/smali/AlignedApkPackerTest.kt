package com.aicode.feature.smali

import com.aicode.feature.smali.domain.AlignedApkPacker
import com.aicode.feature.smali.domain.ZipAlignmentInspector
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class AlignedApkPackerTest {

    @get:Rule val tmp = TemporaryFolder()
    private lateinit var original: File
    private val dexBytes = "dex-content-placeholder".toByteArray()
    private val otherDex = "other-dex".toByteArray()
    private val arsc = "arsc-bytes".toByteArray()
    private val assets = mapOf("assets/config.json" to "{\"a\":1}".toByteArray())

    @Before fun setUp() {
        original = File(tmp.root, "original.apk")
        SmaliTestFixtures.buildApk(
            original,
            dexEntries = mapOf("classes.dex" to dexBytes, "classes2.dex" to otherDex),
            extraEntries = assets + mapOf("resources.arsc" to arsc),
            storedEntries = setOf("classes.dex", "resources.arsc")
        )
    }

    @Test fun packs_withAlignment_andStripsSignature_andPreservesEntries() {
        val out = File(tmp.root, "patched.apk")
        val newDex = "new-dex-bytes-longer".toByteArray()
        val result = AlignedApkPacker.pack(original, out, mapOf("classes.dex" to newDex))

        // 替换记录
        assertEquals(listOf("classes.dex"), result.changedEntries)
        assertTrue(result.removedSignatureEntries.any { it.endsWith(".SF") })
        assertTrue(result.removedSignatureEntries.any { it.endsWith(".RSA") })

        // 所有 STORED 条目数据偏移 4 字节对齐
        val align = ZipAlignmentInspector.inspect(out)
        val stored = align.filter { it.method == java.util.zip.ZipEntry.STORED }
        assertTrue("应有 STORED 条目", stored.isNotEmpty())
        stored.forEach { assertTrue("${it.name} 未对齐: ${it.dataOffset}", it.aligned4) }

        // ZIP 完整性：全部条目可正常读取
        ZipFile(out).use { zf ->
            zf.entries().asSequence().forEach { e ->
                zf.getInputStream(e).use { it.readBytes() }
            }
        }

        // 旧签名条目已删除
        val names = SmaliTestFixtures.entryNames(out)
        assertFalse(names.any { it.endsWith(".SF") || it.endsWith(".RSA") || it.endsWith(".DSA") || it.endsWith(".EC") })

        // MANIFEST 仅保留主属性段（无逐条目摘要）
        val manifest = SmaliTestFixtures.readEntry(out, "META-INF/MANIFEST.MF")
        assertTrue(String(manifest).contains("Manifest-Version"))
        assertFalse(String(manifest).contains("Name: classes.dex"))

        // 被替换 dex 为新内容
        assertArrayEquals(newDex, SmaliTestFixtures.readEntry(out, "classes.dex"))
        // 其余条目解压后字节不变
        assertArrayEquals(otherDex, SmaliTestFixtures.readEntry(out, "classes2.dex"))
        assertArrayEquals(arsc, SmaliTestFixtures.readEntry(out, "resources.arsc"))
        assertArrayEquals(assets.getValue("assets/config.json"),
            SmaliTestFixtures.readEntry(out, "assets/config.json"))
    }

    @Test fun signatureEntryDetection() {
        assertTrue(AlignedApkPacker.isSignatureEntry("META-INF/CERT.SF"))
        assertTrue(AlignedApkPacker.isSignatureEntry("META-INF/CERT.RSA"))
        assertFalse(AlignedApkPacker.isSignatureEntry("META-INF/sub/CERT.RSA")) // 子目录不处理
        assertFalse(AlignedApkPacker.isSignatureEntry("classes.dex"))
        assertFalse(AlignedApkPacker.isSignatureEntry("META-INF/MANIFEST.MF"))
    }

    @Test fun stripManifest_removesPerEntrySections() {
        val manifest = """
            Manifest-Version: 1.0
            Created-By: test

            Name: classes.dex
            SHA-256-Digest: abc

            Name: resources.arsc
            SHA-256-Digest: def
        """.trimIndent()
        val stripped = String(AlignedApkPacker.stripManifest(manifest.toByteArray()))
        assertTrue(stripped.contains("Manifest-Version"))
        assertFalse(stripped.contains("Name: classes.dex"))
        assertTrue(stripped.trimEnd().endsWith("Created-By: test"))
    }
}
