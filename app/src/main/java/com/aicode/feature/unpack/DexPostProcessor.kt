package com.aicode.feature.unpack

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 单个 dex 的分析结果。 */
data class DexSummary(
    val file: File,
    val md5: String,
    val size: Long,
    val classCount: Int,
    val shellClasses: Int,
    val businessClasses: Int,
    val topPackages: List<Pair<String, Int>>,
    val shellLike: Boolean,
    val classesPreview: List<String> = emptyList()
)

/** 一次脱壳产出的后处理结果。 */
data class PostReport(
    val dexCount: Int,
    val uniqueCount: Int,
    val duplicateCount: Int,
    val shellCount: Int,
    val businessCount: Int,
    val reportFile: File?,
    val businessDir: File?,
    val uniqueDex: List<File>,
    val summary: String
)

/**
 * 脱壳产出后处理：
 * 1. 按 MD5 去重（多轮采样 / 多 pid 会大量重复）；
 * 2. 解析 dex 头，读出类名与包名分布，区分「壳自己的 dex」和「业务 dex」；
 * 3. 业务 dex 复制到 business/，并生成 report.txt + classes.tsv 索引。
 *
 * 注意：这里只做分析和索引，不重打包合并 dex（合并需要 baksmali/smali 级别的工具链，
 * 应用内直接改 dex 风险太高）。索引足够让 r2 / ddc / AI 直接定位类。
 */
object DexPostProcessor {

    private val SHELL_PACKAGE_PREFIXES = listOf(
        "com.qihoo", "com.stub", "com.tencent.stubshell", "com.secneo", "com.bangcle",
        "com.netease.nis", "com.netease.nsh", "com.ali.mobisec", "com.baidu.protect",
        "com.nagain", "com.dexprotector", "com.appsealing", "com.virbox", "com.coral",
        "com.kw", "com.chaosv", "com.tencent.legu", "com.shell"
    )

    fun process(outDir: File): PostReport {
        val all = outDir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".dex", ignoreCase = true) }
            .sortedBy { it.path }
            .toList()

        // 1) MD5 去重，重复文件直接删掉，避免后续 AI 看到一堆相同 dex
        val byMd5 = LinkedHashMap<String, File>()
        var dup = 0
        all.forEach { f ->
            val h = UnpackEngine.md5(f)
            if (h.isBlank()) return@forEach
            if (byMd5.containsKey(h)) {
                runCatching { f.delete() }
                dup++
            } else {
                byMd5[h] = f
            }
        }
        val unique = byMd5.values.toList()

        // 2) 逐个解析
        val summaries = unique.mapNotNull { analyze(it) }.sortedByDescending { it.businessClasses }
        val shell = summaries.filter { it.shellLike }
        val business = summaries.filter { !it.shellLike && it.businessClasses > 0 }

        // 3) 业务 dex 单独放一份，方便直接喂给 ddc / r2 / AI
        var businessDir: File? = null
        if (business.isNotEmpty()) {
            val dir = File(outDir, "business")
            dir.mkdirs()
            business.forEachIndexed { index, s ->
                runCatching {
                    val name = if (index == 0) s.file.name else "${index}_${s.file.name}"
                    s.file.copyTo(File(dir, name), overwrite = true)
                }
            }
            businessDir = dir
        }

        // 4) 报告与类名索引
        val report = File(outDir, "report.txt")
        val index = File(outDir, "classes.tsv")
        runCatching {
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            report.writeText(
                buildString {
                    append("AiCode 脱壳结果\n")
                    append("生成时间：$time\n")
                    append("原始 dex：${all.size} 个；去重后：${unique.size} 个；重复删除：$dup 个\n")
                    append("业务 dex：${business.size} 个；壳 dex：${shell.size} 个\n")
                    append("业务 dex 副本：${businessDir?.absolutePath ?: "（无）"}\n")
                    append("\n%-44s %10s %8s %8s %8s  %s\n".format("文件", "大小", "类数", "业务类", "壳类", "判定"))
                    summaries.forEach { s ->
                        val rel = runCatching { s.file.relativeTo(outDir).path }.getOrDefault(s.file.name)
                        append(
                            "%-44s %9dK %8d %8d %8d  %s\n".format(
                                rel.take(44), s.size / 1024, s.classCount, s.businessClasses, s.shellClasses,
                                if (s.shellLike) "壳" else "业务"
                            )
                        )
                    }
                    append("\n各 dex 主要包名：\n")
                    summaries.forEach { s ->
                        val rel = runCatching { s.file.relativeTo(outDir).path }.getOrDefault(s.file.name)
                        append("· $rel：")
                        append(s.topPackages.take(6).joinToString { "${it.first}(${it.second})" })
                        append('\n')
                    }
                },
                Charsets.UTF_8
            )
            index.writeText(
                buildString {
                    summaries.forEach { s ->
                        val rel = runCatching { s.file.relativeTo(outDir).path }.getOrDefault(s.file.name)
                        s.classesPreview.forEach { c -> append(c).append('\t').append(rel).append('\n') }
                        if (s.classCount > s.classesPreview.size) {
                            append("…（该 dex 共 ${s.classCount} 类，仅列前 ${s.classesPreview.size}）\t").append(rel).append('\n')
                        }
                    }
                },
                Charsets.UTF_8
            )
        }

        val summary = buildString {
            append("后处理：去重后 ${unique.size} 个 dex（删除重复 $dup 个），业务 ${business.size} 个 / 壳 ${shell.size} 个。")
            if (businessDir != null) append("\n业务 dex：${businessDir.absolutePath}")
            if (report.exists()) append("\n报告：${report.absolutePath}")
            if (index.exists()) append("\n类名索引：${index.absolutePath}")
        }
        return PostReport(
            dexCount = all.size,
            uniqueCount = unique.size,
            duplicateCount = dup,
            shellCount = shell.size,
            businessCount = business.size,
            reportFile = report.takeIf { it.exists() },
            businessDir = businessDir,
            uniqueDex = unique,
            summary = summary
        )
    }

    /**
     * 解析 dex 头拿类名。只读 header / type_ids / string_ids / class_defs 四张表，
     * 上限 20000 个类，足够判定壳与业务。
     */
    fun analyze(file: File): DexSummary? = runCatching {
        if (file.length() < 0x70L || file.length() > 96L * 1024 * 1024) return null
        val bytes = file.readBytes()
        if (bytes.size < 0x70) return null
        if (bytes[0] != 'd'.code.toByte() || bytes[1] != 'e'.code.toByte() ||
            bytes[2] != 'x'.code.toByte() || bytes[3] != '\n'.code.toByte()
        ) {
            return null
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val stringIdsSize = buf.getInt(0x38)
        val stringIdsOff = buf.getInt(0x3C)
        val typeIdsSize = buf.getInt(0x40)
        val typeIdsOff = buf.getInt(0x44)
        val classDefsSize = buf.getInt(0x60)
        val classDefsOff = buf.getInt(0x64)
        if (stringIdsSize <= 0 || typeIdsSize <= 0 || classDefsSize <= 0) return null
        if (stringIdsOff <= 0 || typeIdsOff <= 0 || classDefsOff <= 0) return null
        if (stringIdsOff + stringIdsSize * 4 > bytes.size) return null
        if (typeIdsOff + typeIdsSize * 4 > bytes.size) return null
        if (classDefsOff + classDefsSize * 32 > bytes.size) return null

        val limit = minOf(classDefsSize, 20000)
        val packageCount = HashMap<String, Int>()
        val classes = ArrayList<String>(minOf(limit, 800))
        var shellClasses = 0
        for (i in 0 until limit) {
            val classIdx = buf.getInt(classDefsOff + i * 32)
            if (classIdx < 0 || classIdx >= typeIdsSize) continue
            val descIdx = buf.getInt(typeIdsOff + classIdx * 4)
            if (descIdx < 0 || descIdx >= stringIdsSize) continue
            val desc = readString(buf, bytes, stringIdsOff, descIdx) ?: continue
            if (!desc.startsWith("L")) continue
            val pkg = packageOf(desc)
            packageCount[pkg] = (packageCount[pkg] ?: 0) + 1
            if (isShellPackage(pkg) || desc.contains("StubApp")) shellClasses++
            if (classes.size < 800) classes.add(desc.removePrefix("L").substringBefore(';').replace('/', '.'))
        }

        val top = packageCount.entries.sortedByDescending { it.value }.take(12).map { it.key to it.value }
        val shellLike = classDefsSize > 0 && shellClasses * 2 >= classDefsSize
        DexSummary(
            file = file,
            md5 = UnpackEngine.md5(file),
            size = file.length(),
            classCount = classDefsSize,
            shellClasses = shellClasses,
            businessClasses = (classDefsSize - shellClasses).coerceAtLeast(0),
            topPackages = top,
            shellLike = shellLike,
            classesPreview = classes
        )
    }.getOrNull()

    private fun packageOf(desc: String): String {
        val body = desc.removePrefix("L").substringBefore(';')
        val slash = body.lastIndexOf('/')
        return if (slash > 0) body.substring(0, slash).replace('/', '.') else body.replace('/', '.')
    }

    private fun isShellPackage(pkg: String): Boolean {
        val p = pkg.lowercase()
        return SHELL_PACKAGE_PREFIXES.any { p.startsWith(it) }
    }

    private fun readString(buf: ByteBuffer, bytes: ByteArray, stringIdsOff: Int, idx: Int): String? {
        val off = buf.getInt(stringIdsOff + idx * 4)
        if (off < 0 || off >= bytes.size) return null
        var p = off
        var len = 0
        var shift = 0
        while (p < bytes.size) {
            val b = bytes[p].toInt() and 0xff
            len = len or ((b and 0x7f) shl shift)
            shift += 7
            p++
            if (b and 0x80 == 0) break
            if (shift > 28) return null
        }
        val start = p
        var end = start
        while (end < bytes.size && bytes[end].toInt() != 0) end++
        val byteLen = end - start
        if (byteLen <= 0) return ""
        return String(bytes, start, byteLen, Charsets.UTF_8)
    }
}
