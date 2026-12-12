package com.aicode.feature.agent.domain.skill

import com.aicode.core.util.FileLogger
import com.aicode.feature.workspace.domain.FileAccessProvider
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/** 导入单个技能失败的原因。 */
enum class SkillImportError {
    /** 名称为空、过长或含不能做目录名的字符。 */
    INVALID_NAME,

    /** 同作用域已有同名技能。 */
    NAME_CONFLICT,

    /** 指令正文为空。 */
    EMPTY_CONTENT,

    /** 压缩包里没有找到任何技能（缺少 SKILL.md / CLAUDE.md）。 */
    NO_SKILL_FOUND,

    /** 压缩包无法读取（非合法 zip、条目越界或超出体积上限）。 */
    INVALID_ARCHIVE,

    /** 所选文件类型不支持（如把非 zip 当压缩包导入）。 */
    UNSUPPORTED_FILE,

    /** 写盘失败。 */
    IO_FAILED
}

/** 批量导入中某个技能的失败记录。 */
data class SkillImportFailure(val name: String, val error: SkillImportError)

/**
 * 一次导入的结果：[imported] 为成功写入的技能名；[failures] 为被跳过的技能及原因；
 * [fatal] 非空表示整体失败（一个技能都没导入，如压缩包非法或包内无技能）。
 */
data class SkillImportReport(
    val imported: List<String>,
    val failures: List<SkillImportFailure> = emptyList(),
    val fatal: SkillImportError? = null,
    val detail: String? = null
)

/** 从压缩包解析出的单个技能：名称 + 该技能目录下的文件（相对技能根，`/` 分隔）。 */
internal data class ArchivedSkill(val name: String, val files: Map<String, ByteArray>)

/**
 * 技能导入的核心逻辑：把一份 Markdown 文本或一个 zip 压缩包写入指定作用域的技能根目录。
 *
 * 只依赖 [FileAccessProvider] + 技能根路径 + 已存在名称集合，本地与远程（SSH）同一套逻辑，便于单测。
 * 名称校验、同名冲突判定与 App 内新建保持一致；冲突不覆盖，直接跳过并记入失败清单。
 */
internal object SkillImporter {
    private const val TAG = "SkillImporter"
    private const val SKILL_FILE = "SKILL.md"
    private const val CLAUDE_FILE = "CLAUDE.md"

    /** 解压总量与条目数上限，防止异常压缩包耗尽内存。 */
    private const val MAX_TOTAL_BYTES = 64L * 1024 * 1024
    private const val MAX_ENTRIES = 2000

    /**
     * 从 Markdown 文本导入单个技能：解析 frontmatter 取名称/描述/工具，再归一化为 SKILL.md 落盘。
     * [fallbackName] 用于正文缺 name 时兜底（如源文件名）。
     */
    fun importMarkdown(
        provider: FileAccessProvider,
        skillsRoot: String,
        existingNames: Set<String>,
        text: String,
        fallbackName: String
    ): SkillImportReport {
        val parsed = SkillParser.parseText(text, fallbackName)
        val name = parsed.name.trim()
        validate(name, existingNames)?.let { return SkillImportReport(emptyList(), fatal = it) }
        if (parsed.instructions.isBlank()) {
            return SkillImportReport(emptyList(), fatal = SkillImportError.EMPTY_CONTENT)
        }
        val content = SkillParser.serialize(name, parsed.description, parsed.requiredTools, parsed.instructions)
        return try {
            provider.writeFile("${rootFor(skillsRoot, name)}/$SKILL_FILE", content, overwrite = true)
            SkillImportReport(imported = listOf(name))
        } catch (e: Exception) {
            FileLogger.e(TAG, "导入技能失败: $name", e)
            SkillImportReport(emptyList(), fatal = SkillImportError.IO_FAILED, detail = describe(e))
        }
    }

    /** 从 zip 输入流导入技能（一个包内可含多个技能目录）。 */
    fun importArchive(
        provider: FileAccessProvider,
        skillsRoot: String,
        existingNames: Set<String>,
        input: InputStream,
        fallbackName: String
    ): SkillImportReport {
        val skills = when (val read = readArchive(input, fallbackName)) {
            is ArchiveRead.Failed -> return SkillImportReport(emptyList(), fatal = read.error, detail = read.detail)
            is ArchiveRead.Ok -> read.skills
        }

        val imported = mutableListOf<String>()
        val failures = mutableListOf<SkillImportFailure>()
        // 同批导入里已占用的名称，避免一个包内两个同名技能互相覆盖。
        val used = existingNames.toMutableSet()

        for (skill in skills) {
            val name = skill.name.trim()
            val error = validate(name, used) ?: if (skill.files.isEmpty()) SkillImportError.EMPTY_CONTENT else null
            if (error != null) {
                failures += SkillImportFailure(name, error)
                continue
            }
            try {
                skill.files.forEach { (relative, bytes) ->
                    provider.writeBytes("${rootFor(skillsRoot, name)}/$relative", bytes, overwrite = true)
                }
                used += name.lowercase()
                imported += name
            } catch (e: Exception) {
                FileLogger.e(TAG, "导入技能失败: $name", e)
                failures += SkillImportFailure(name, SkillImportError.IO_FAILED)
            }
        }
        return SkillImportReport(imported = imported, failures = failures)
    }

    private fun validate(name: String, existingNames: Set<String>): SkillImportError? = when {
        !SkillRepository.isValidName(name) -> SkillImportError.INVALID_NAME
        name.lowercase() in existingNames -> SkillImportError.NAME_CONFLICT
        else -> null
    }

    private fun rootFor(skillsRoot: String, name: String) = "${skillsRoot.trimEnd('/')}/$name"

    private sealed interface ArchiveRead {
        data class Ok(val skills: List<ArchivedSkill>) : ArchiveRead
        data class Failed(val error: SkillImportError, val detail: String? = null) : ArchiveRead
    }

    /**
     * 读取 zip 到内存并按「最深的、是其祖先目录的技能目录」把每个文件归属到一个技能，避免嵌套技能父子重复。
     * 防 zip-slip、限制条目数与总量；非法包或包内无技能返回 [ArchiveRead.Failed]。
     */
    private fun readArchive(input: InputStream, fallbackName: String): ArchiveRead {
        val entries = LinkedHashMap<String, ByteArray>()
        var total = 0L
        try {
            val all = input.readBytes()
            if (all.isEmpty()) return ArchiveRead.Failed(SkillImportError.INVALID_ARCHIVE)
            when {
                looksLikeZip(all) -> readZipEntries(all, entries)
                looksLikeSevenZ(all) -> readSevenZEntries(all, entries)
                looksLikeGzip(all) -> readTarEntries(GzipCompressorInputStream(ByteArrayInputStream(all)), entries)
                looksLikeXz(all) -> readTarEntries(XZCompressorInputStream(ByteArrayInputStream(all)), entries)
                else -> runCatching {
                    readTarEntries(ByteArrayInputStream(all), entries)
                }.getOrElse { return ArchiveRead.Failed(SkillImportError.INVALID_ARCHIVE) }
            }
            entries.forEach { (_, bytes) -> total += bytes.size }
            if (total > MAX_TOTAL_BYTES) return ArchiveRead.Failed(SkillImportError.INVALID_ARCHIVE)
        } catch (e: Exception) {
            FileLogger.w(TAG, "读取压缩包失败", e)
            return ArchiveRead.Failed(SkillImportError.INVALID_ARCHIVE, describe(e))
        }
        if (entries.isEmpty()) return ArchiveRead.Failed(SkillImportError.INVALID_ARCHIVE, "压缩包内没有可读取的文件")

        // 技能目录：含指令文件的条目所在目录（相对路径，根目录为 ""）。
        val skillDirs = entries.keys
            .filter { isInstructionFile(it.substringAfterLast('/')) }
            .map { it.substringBeforeLast('/', "") }
            .distinct()
        if (skillDirs.isEmpty()) return ArchiveRead.Failed(SkillImportError.NO_SKILL_FOUND)

        // 压缩包常见外层目录（如 `JFlow-Studio/...`）需要整体剥掉；包内其他插件、脚本、资源仍保留在技能目录下。
        val archiveRoot = commonRoot(entries.keys)
        val grouped = skillDirs.associateWith { mutableMapOf<String, ByteArray>() }
        entries.forEach { (key, bytes) ->
            // 单技能包中，包根目录下的 lib、assets、adapters、locale 等同级资源不属于指令文件子目录，
            // 也要归到该技能；多技能包中无法归属到任一技能目录的共享资源先归入第一个技能。
            val owner = skillDirs
                .filter { it.isEmpty() || key.startsWith("$it/") }
                .maxByOrNull { it.length } ?: skillDirs.first()
            grouped.getValue(owner)[relativeToRoot(key, archiveRoot)] = bytes
        }

        val skills = skillDirs.map { dir ->
            val files = grouped.getValue(dir)
            val instructionText = files.entries
                .firstOrNull { isInstructionFile(it.key.substringAfterLast('/')) }
                ?.value?.toString(Charsets.UTF_8).orEmpty()
            val dirFallback = dir.substringAfterLast('/').ifBlank { fallbackName }
            ArchivedSkill(name = SkillParser.parseText(instructionText, dirFallback).name, files = files)
        }
        return ArchiveRead.Ok(skills)
    }

    private fun readZipEntries(bytes: ByteArray, entries: MutableMap<String, ByteArray>) {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) addArchiveEntry(entries, entry.name, zip.readBytes())
                zip.closeEntry()
            }
        }
    }

    private fun readSevenZEntries(bytes: ByteArray, entries: MutableMap<String, ByteArray>) {
        SeekableInMemoryByteChannel(bytes).use { channel ->
            SevenZFile(channel).use { archive ->
                while (true) {
                    val entry = archive.nextEntry ?: break
                    if (!entry.isDirectory) addArchiveEntry(entries, entry.name ?: "", readSevenZ(archive, entry))
                }
            }
        }
    }

    private fun readSevenZ(archive: SevenZFile, entry: SevenZArchiveEntry): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = archive.read(buffer, 0, buffer.size)
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun readTarEntries(stream: InputStream, entries: MutableMap<String, ByteArray>) {
        TarArchiveInputStream(stream).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                if (!entry.isDirectory) addArchiveEntry(entries, entry.name, tar.readBytes())
            }
        }
    }

    private fun addArchiveEntry(
        entries: MutableMap<String, ByteArray>,
        rawPath: String,
        bytes: ByteArray
    ) {
        if (entries.size >= MAX_ENTRIES) throw java.io.IOException("压缩包条目过多")
        val path = normalize(rawPath) ?: return
        if (!isIgnoredArchivePath(path)) entries[path] = bytes
    }

    /** 供选择器在扩展名被改成 `.txt` 等兜底后缀时，按文件魔数识别压缩包。 */
    fun looksLikeArchive(bytes: ByteArray): Boolean =
        looksLikeZip(bytes) || looksLikeSevenZ(bytes) || looksLikeGzip(bytes) || looksLikeXz(bytes)

    private fun looksLikeZip(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()

    private fun looksLikeSevenZ(bytes: ByteArray): Boolean =
        bytes.size >= 6 && bytes[0] == 0x37.toByte() && bytes[1] == 0x7A.toByte() &&
            bytes[2] == 0xBC.toByte() && bytes[3] == 0xAF.toByte() &&
            bytes[4] == 0x27.toByte() && bytes[5] == 0x1C.toByte()

    private fun looksLikeGzip(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()

    private fun looksLikeXz(bytes: ByteArray): Boolean =
        bytes.size >= 6 && bytes[0] == 0xFD.toByte() && bytes[1] == 0x37.toByte() &&
            bytes[2] == 0x7A.toByte() && bytes[3] == 0x58.toByte() &&
            bytes[4] == 0x5A.toByte() && bytes[5] == 0x00.toByte()

    private fun commonRoot(paths: Collection<String>): String {
        if (paths.isEmpty()) return ""
        var root = paths.first().substringBeforeLast('/', "")
        paths.drop(1).forEach { path ->
            while (root.isNotEmpty() && !path.startsWith("$root/")) {
                root = root.substringBeforeLast('/', "")
            }
        }
        return root
    }

    private fun relativeToRoot(path: String, root: String): String =
        if (root.isEmpty()) path else path.removePrefix("$root/")

    /** 归一化 zip 条目路径：反斜杠转正斜杠、去前导 `./`；拒绝绝对路径与含 `..` 的越界条目。 */
    private fun normalize(raw: String): String? {
        val path = raw.replace('\\', '/').trimStart('/').removePrefix("./")
        val segments = path.split('/')
        if (segments.any { it == ".." }) return null
        val cleaned = segments.filter { it.isNotEmpty() && it != "." }
        return if (cleaned.isEmpty()) null else cleaned.joinToString("/")
    }

    private fun isIgnoredArchivePath(path: String): Boolean {
        val cleaned = path.trim('/')
        return cleaned.startsWith("__MACOSX/") ||
            cleaned == ".DS_Store" ||
            cleaned.endsWith("/.DS_Store") ||
            cleaned.startsWith(".git/")
    }

    private fun isInstructionFile(name: String): Boolean =
        name.equals(SKILL_FILE, ignoreCase = true) || name.equals(CLAUDE_FILE, ignoreCase = true)

    private fun describe(e: Throwable): String {
        val message = e.message?.trim().orEmpty()
        return "${e.javaClass.simpleName}: $message".take(240)
    }
}
