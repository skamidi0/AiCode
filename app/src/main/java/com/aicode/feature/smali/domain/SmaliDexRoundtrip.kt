package com.aicode.feature.smali.domain

import org.jf.baksmali.Baksmali
import org.jf.baksmali.BaksmaliOptions
import org.jf.dexlib2.DexFileFactory
import org.jf.dexlib2.Opcodes
import org.jf.dexlib2.iface.DexFile
import org.jf.smali.Smali
import org.jf.smali.SmaliOptions
import java.io.File
import java.security.MessageDigest
import java.util.zip.Adler32

/**
 * 单个 dex 的定位、反汇编、汇编与回读校验。
 *
 * 全部为纯 JVM 操作（org.smali / dexlib2 2.5.2），不依赖 Android 框架。
 */
object SmaliDexRoundtrip {

    data class DexMatch(
        val dexFile: File,
        val dexIndex: Int,          // classesN.dex 中的 N（classes.dex -> 1）
        val type: String,
        val smaliRelativePath: String,
        val methodCount: Int
    )

    /** 自然排序的 classesN.dex 列表（classes.dex, classes2.dex, ..., classes10.dex）。 */
    fun sortedDexFiles(dexDir: File): List<File> =
        dexDir.listFiles()
            ?.filter { it.isFile && it.name.matches(Regex("classes(\\d+)?\\.dex", RegexOption.IGNORE_CASE)) }
            ?.sortedWith(compareBy<File> { dexNumber(it.name) }.thenBy { it.name })
            .orEmpty()

    fun dexNumber(name: String): Int {
        val m = Regex("classes(\\d*)\\.dex", RegexOption.IGNORE_CASE).find(name) ?: return 1
        return m.groupValues[1].ifEmpty { "1" }.toIntOrNull() ?: 1
    }

    /** 在多个 dex 中定位类；找不到返回 null。 */
    fun locateClass(dexFiles: List<File>, type: String): DexMatch? {
        dexFiles.forEachIndexed { i, dexFile ->
            val dex = loadDex(dexFile) ?: return@forEachIndexed
            val cls = dex.classes.firstOrNull { it.type == type }
            if (cls != null) {
                return DexMatch(
                    dexFile = dexFile,
                    dexIndex = dexNumber(dexFile.name),
                    type = type,
                    smaliRelativePath = typeToSmaliPath(type),
                    methodCount = cls.methods.count()
                )
            }
        }
        return null
    }

    /** 列出类方法（稳定排序 + 分页）。 */
    fun listMethods(dexFile: File, type: String, limit: Int, offset: Int): Pair<Int, List<SmaliMethodInfo>> {
        val dex = loadDex(dexFile)
            ?: throw SmaliPatchException(SmaliErrorCode.APK_READ_FAILED, "无法解析 dex：${dexFile.name}")
        val cls = dex.classes.firstOrNull { it.type == type }
            ?: throw SmaliPatchException(SmaliErrorCode.CLASS_NOT_FOUND, "dex ${dexFile.name} 中不存在类 $type")
        val all = cls.methods.map { m ->
            SmaliMethodInfo(
                name = m.name,
                signature = methodSignature(m),
                returnType = m.returnType,
                parameters = m.parameters.map { it.type }
            )
        }.sortedWith(compareBy({ it.name }, { it.signature }))
        val total = all.size
        val from = offset.coerceAtLeast(0).coerceAtMost(total)
        val to = (from + limit.coerceAtLeast(1)).coerceAtMost(total)
        return total to all.subList(from, to)
    }

    fun methodSignature(m: org.jf.dexlib2.iface.Method): String {
        val params = m.parameters.joinToString("") { it.type }
        return "($params)${m.returnType}"
    }

    fun typeToSmaliPath(type: String): String = SmaliTypeNames.toSmaliPath(type)

    /**
     * 反汇编整个 dex 到 [outDir]（补丁回写需要完整 dex 的全部类）。
     * [classFilter] 非空时只反汇编指定类（inspect 片段用）。
     */
    fun disassemble(dexFile: File, outDir: File, apiLevel: Int, classFilter: List<String>? = null) {
        outDir.mkdirs()
        val dex = loadDex(dexFile)
            ?: throw SmaliPatchException(SmaliErrorCode.APK_READ_FAILED, "无法解析 dex：${dexFile.name}")
        val options = BaksmaliOptions().apply {
            this.apiLevel = apiLevel
            this.debugInfo = true
            this.accessorComments = false
        }
        val ok = if (classFilter.isNullOrEmpty()) {
            Baksmali.disassembleDexFile(dex, outDir, Runtime.getRuntime().availableProcessors().coerceAtLeast(1), options)
        } else {
            Baksmali.disassembleDexFile(
                dex, outDir, Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
                options, classFilter
            )
        }
        if (!ok) {
            throw SmaliPatchException(SmaliErrorCode.APK_READ_FAILED, "baksmali 反汇编失败：${dexFile.name}")
        }
    }

    /** 收集目录下全部 .smali 文件（相对路径排序，保证汇编输入稳定）。 */
    fun collectSmaliFiles(dir: File): List<File> =
        dir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".smali", ignoreCase = true) }
            .sortedBy { it.relativeTo(dir).path }
            .toList()

    /** 汇编 smali 文件为新 dex；语法/语义错误分类为 BAD_SMALI / ASSEMBLE_FAILED。 */
    fun assemble(smaliFiles: List<File>, outDex: File, apiLevel: Int) {
        outDex.parentFile?.mkdirs()
        val options = SmaliOptions().apply {
            this.apiLevel = apiLevel
            this.outputDexFile = outDex.absolutePath
            this.jobs = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            this.verboseErrors = true
        }
        val ok = try {
            Smali.assemble(options, smaliFiles.map { it.absolutePath })
        } catch (t: Throwable) {
            throw classifyAssembleError(t)
        }
        if (!ok || !outDex.exists() || outDex.length() == 0L) {
            throw SmaliPatchException(
                SmaliErrorCode.ASSEMBLE_FAILED,
                "smali 汇编未产出 dex（${outDex.name}），请检查 smali 语法与引用。"
            )
        }
    }

    private fun classifyAssembleError(t: Throwable): SmaliPatchException {
        val msg = (t.message ?: "").lineSequence().firstOrNull { it.isNotBlank() } ?: t.javaClass.simpleName
        val text = "${t.javaClass.name} $msg"
        val syntaxLike = text.contains("mismatched", ignoreCase = true) ||
            text.contains("no viable alternative", ignoreCase = true) ||
            text.contains("expecting", ignoreCase = true) ||
            text.contains("token", ignoreCase = true) ||
            text.contains("ParseException", ignoreCase = true) ||
            text.contains("SyntaxException", ignoreCase = true)
        val code = if (syntaxLike) SmaliErrorCode.BAD_SMALI else SmaliErrorCode.ASSEMBLE_FAILED
        val line = Regex("(?i)(?:line|at line)\\s*(\\d+)").find(msg)?.groupValues?.get(1)
        val detail = if (line != null) "（约第 $line 行）" else ""
        return SmaliPatchException(
            code,
            "汇编失败$detail：$msg",
            mapOf("exception" to t.javaClass.name)
        )
    }

    /**
     * 汇编后校验：dexlib2 重新加载 + DEX 头 checksum/signature 手工校验。
     * 不通过抛 [SmaliErrorCode.DEX_VERIFY_FAILED]。
     */
    fun verifyDex(file: File) {
        val bytes = file.readBytes()
        verifyDexHeader(bytes, file.name)
        try {
            val dex = DexFileFactory.loadDexFile(file, Opcodes.forApi(28))
            require(dex.classes.any()) { "dex 中没有任何类定义" }
        } catch (t: Throwable) {
            throw SmaliPatchException(
                SmaliErrorCode.DEX_VERIFY_FAILED,
                "汇编产物无法被 dexlib2 重新解析：${t.message}"
            )
        }
    }

    /** 校验 magic、Adler32 checksum、SHA-1 signature（DEX 标准布局）。 */
    fun verifyDexHeader(bytes: ByteArray, name: String) {
        if (bytes.size < 112) {
            throw SmaliPatchException(SmaliErrorCode.DEX_VERIFY_FAILED, "$name 体积过小，不是合法 dex")
        }
        val magic = String(bytes, 0, 8, Charsets.US_ASCII)
        if (!magic.startsWith("dex\n")) {
            throw SmaliPatchException(SmaliErrorCode.DEX_VERIFY_FAILED, "$name magic 错误：$magic")
        }
        val storedChecksum = readIntLE(bytes, 8)
        val adler = Adler32().apply { update(bytes, 12, bytes.size - 12) }.value.toInt()
        if (storedChecksum != adler) {
            throw SmaliPatchException(
                SmaliErrorCode.DEX_VERIFY_FAILED,
                "$name Adler32 校验和不匹配（期望 $storedChecksum，实际 $adler）"
            )
        }
        val storedSig = bytes.copyOfRange(12, 32)
        val md = MessageDigest.getInstance("SHA-1")
        md.update(bytes, 32, bytes.size - 32)
        val digest = md.digest()
        if (!storedSig.contentEquals(digest)) {
            throw SmaliPatchException(SmaliErrorCode.DEX_VERIFY_FAILED, "$name SHA-1 signature 不匹配")
        }
    }

    private fun readIntLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or
            ((b[off + 1].toInt() and 0xff) shl 8) or
            ((b[off + 2].toInt() and 0xff) shl 16) or
            ((b[off + 3].toInt() and 0xff) shl 24)

    fun loadDex(file: File): DexFile? = try {
        DexFileFactory.loadDexFile(file, Opcodes.getDefault())
    } catch (_: Throwable) {
        null
    }

    /** 从 dex magic 版本推断 API level（035→24, 036→24, 037→26, 038→28, 039→29, 040→30, 041→31+）。 */
    fun inferApiLevel(file: File): Int = try {
        val head = file.inputStream().use { it.readNBytes(8) }
        val ver = String(head, 4, 3, Charsets.US_ASCII).toIntOrNull() ?: 35
        when {
            ver >= 41 -> 31
            ver == 40 -> 30
            ver == 39 -> 29
            ver == 38 -> 28
            ver == 37 -> 26
            else -> 24
        }
    } catch (_: Throwable) {
        28
    }
}
