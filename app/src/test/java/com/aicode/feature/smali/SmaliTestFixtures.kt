package com.aicode.feature.smali

import org.jf.smali.Smali
import org.jf.smali.SmaliOptions
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyPairGenerator
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** 纯 JVM 测试夹具：用 smali 库汇编最小 dex、拼 ZIP/APK、生成 RSA 密钥。 */
object SmaliTestFixtures {

    val BAR_SMALI = """
        .class public Lcom/foo/Bar;
        .super Ljava/lang/Object;

        .method public constructor <init>()V
            .registers 1
            invoke-direct {p0}, Ljava/lang/Object;-><init>()V
            return-void
        .end method

        .method public onButtonClick(Landroid/view/View;)V
            .registers 2
            const/4 v0, 1
            return-void
        .end method
    """.trimIndent()

    val OTHER_SMALI = """
        .class public Lcom/foo/Other;
        .super Ljava/lang/Object;

        .method public doThing()I
            .registers 1
            const/4 v0, 1
            return v0
        .end method
    """.trimIndent()

    val BAD_SMALI = """
        .class public Lcom/foo/Broken;
        .super Ljava/lang/Object;

        .method public broken()V
            .registers 1
            this-is-not-a-valid-opcode
        .end method
    """.trimIndent()

    fun assembleDex(smali: String, outDex: File, apiLevel: Int = 28): File {
        outDex.parentFile?.mkdirs()
        val tmpDir = outDex.parentFile!!
        val smaliFile = File(tmpDir, "${outDex.nameWithoutExtension}.smali")
        smaliFile.writeText(smali)
        val options = SmaliOptions().apply {
            this.apiLevel = apiLevel
            outputDexFile = outDex.absolutePath
            jobs = 1
        }
        val ok = Smali.assemble(options, listOf(smaliFile.absolutePath))
        check(ok && outDex.exists() && outDex.length() > 0) { "smali 汇编失败: $smali" }
        smaliFile.delete()
        return outDex
    }

    /** 构造一个可被 apksig 处理的最小 APK（含 manifest 与旧 v1 签名条目）。 */
    fun buildApk(
        outApk: File,
        dexEntries: Map<String, ByteArray>,
        manifest: String = DEFAULT_MANIFEST,
        includeOldSignature: Boolean = true,
        extraEntries: Map<String, ByteArray> = emptyMap(),
        storedEntries: Set<String> = emptySet()
    ): File {
        outApk.parentFile?.mkdirs()
        if (outApk.exists()) outApk.delete()
        ZipOutputStream(outApk.outputStream()).use { zos ->
            fun write(name: String, bytes: ByteArray, stored: Boolean) {
                val entry = ZipEntry(name)
                if (stored) {
                    val crc = CRC32().apply { update(bytes) }.value
                    entry.method = ZipEntry.STORED
                    entry.size = bytes.size.toLong()
                    entry.compressedSize = bytes.size.toLong()
                    entry.crc = crc
                } else {
                    entry.method = ZipEntry.DEFLATED
                }
                zos.putNextEntry(entry)
                zos.write(bytes)
                zos.closeEntry()
            }
            write("AndroidManifest.xml", manifest.toByteArray(), stored = false)
            if (includeOldSignature) {
                write("META-INF/MANIFEST.MF", manifest.toByteArray(), stored = false)
                write("META-INF/CERT.SF", "Signature-Version: 1.0\n".toByteArray(), stored = false)
                write("META-INF/CERT.RSA", byteArrayOf(0x30.toByte(), 0x82.toByte(), 0x01.toByte()), stored = false)
            }
            dexEntries.forEach { (name, bytes) ->
                write(name, bytes, stored = name in storedEntries)
            }
            extraEntries.forEach { (name, bytes) ->
                write(name, bytes, stored = name in storedEntries)
            }
        }
        return outApk
    }

    fun readEntry(apk: File, name: String): ByteArray =
        ZipFile(apk).use { zf ->
            val entry = zf.getEntry(name) ?: error("entry not found: $name")
            zf.getInputStream(entry).readBytes()
        }

    fun entryNames(apk: File): List<String> =
        ZipFile(apk).use { zf -> zf.entries().asSequence().map { it.name }.toList() }

    fun generateRsaKey(): java.security.KeyPair {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        return kpg.generateKeyPair()
    }

    /** 生成一个带 .aab 后缀/ bundle 结构的文件。 */
    fun writeAab(file: File): File {
        file.parentFile?.mkdirs()
        ZipOutputStream(file.outputStream()).use { zos ->
            fun add(name: String, content: String) {
                val e = ZipEntry(name)
                zos.putNextEntry(e)
                zos.write(content.toByteArray())
                zos.closeEntry()
            }
            add("base/manifest/AndroidManifest.xml", "<manifest/>")
            add("BundleConfig.pb", "bundle")
        }
        return file
    }

    /** 写一个 compact dex 魔数文件。 */
    fun writeCdex(file: File): File {
        file.parentFile?.mkdirs()
        file.writeBytes("cdex001\u0000".toByteArray())
        return file
    }

    const val DEFAULT_MANIFEST =
        "Manifest-Version: 1.0\n" +
            "Created-By: test\n" +
            "\n"
}
