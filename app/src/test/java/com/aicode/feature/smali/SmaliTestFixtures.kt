package com.aicode.feature.smali

import com.aicode.feature.smali.domain.SmaliDexRoundtrip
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

    // apksig 校验会解析二进制 AXML 并读取 minSdk；纯文本 manifest 会被当成损坏资源。
    // 该资源取自 CI 调试包中的真实 AndroidManifest.xml，仅作为合法 AXML 夹具。
    private val BINARY_MANIFEST: ByteArray =
        SmaliTestFixtures::class.java
            .getResourceAsStream("/smali/AndroidManifest.xml")
            ?.use { it.readBytes() }
            ?: error("Missing test resource /smali/AndroidManifest.xml")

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

    /** 构造一个可被 apksig 处理的最小 APK（含二进制 manifest 与旧 v1 签名条目）。 */
    fun buildApk(
        outApk: File,
        dexEntries: Map<String, ByteArray>,
        androidManifest: ByteArray = BINARY_MANIFEST,
        jarManifest: String = DEFAULT_MANIFEST,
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
            write("AndroidManifest.xml", androidManifest, stored = false)
            // MANIFEST.MF 是 v1 签名的输入，即使没有旧签名条目也应存在；
            // 仅 .SF/.RSA 这类旧签名文件受 includeOldSignature 控制（其内容为伪造字节，
            // 供“重打包清理旧签名”测试使用，不应被签名路径解析）。
            write("META-INF/MANIFEST.MF", jarManifest.toByteArray(), stored = false)
            if (includeOldSignature) {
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

    /**
     * 反汇编 [dexFile] 并返回 [className]（如 Lcom/foo/Bar;）对应的 smali 文本。
     * 用于让测试的 oldText 与 baksmali 实际渲染（十进制/十六进制立即数、缩进）解耦。
     */
    fun disassembledClassText(dexFile: File, className: String, apiLevel: Int = 28): String {
        val outDir = File(
            dexFile.parentFile,
            "dis-${dexFile.nameWithoutExtension}-${System.nanoTime()}"
        )
        SmaliDexRoundtrip.disassemble(
            dexFile, outDir, apiLevel, classFilter = listOf(className)
        )
        val relative = className.removePrefix("L").removeSuffix(";")
        return File(outDir, "$relative.smali").readText(Charsets.UTF_8)
    }

    /** 取 smali 文本中第一条以 [opcode] 开头的指令行（去除首尾空白）。 */
    fun firstInstructionLine(smaliText: String, opcode: String): String =
        smaliText.lineSequence()
            .map { it.trim() }
            .first { it.startsWith(opcode) }

    /**
     * 把指令行末尾的立即数替换为 [newLiteral]，保留 baksmali 的渲染格式
     * （十进制或 0x 十六进制）。例如 `const/4 v0, 0x1` -> `const/4 v0, 2`。
     */
    fun replaceImmediate(line: String, newLiteral: String): String {
        val trimmed = line.trimEnd()
        val lastSpace = trimmed.lastIndexOf(' ')
        require(lastSpace >= 0) { "无法从指令行解析立即数：$line" }
        return trimmed.substring(0, lastSpace + 1) + newLiteral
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
