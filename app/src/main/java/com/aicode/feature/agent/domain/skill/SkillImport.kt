package com.aicode.feature.agent.domain.skill

import com.aicode.core.util.FileLogger
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.readBytesBounded
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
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

/** 压缩包内随技能一起注册的 MCP 配置；导入阶段直接保留内容，避免落盘后再次扫盘读取。 */
data class SkillMcpConfig(val relativePath: String, val content: String)

/** 导入进度：已处理文件数、候选文件总数、当前技能名和已用毫秒数。 */
data class SkillImportProgress(
    val processedFiles: Int,
    val totalFiles: Int,
    val currentSkill: String?,
    val elapsedMillis: Long
)

/**
 * 一次导入的结果：[imported] 为成功写入的技能名；[failures] 为被跳过的技能及原因；
 * [fatal] 非空表示整体失败（一个技能都没导入，如压缩包非法或包内无技能）。
 */
data class SkillImportReport(
    val imported: List<String>,
    val failures: List<SkillImportFailure> = emptyList(),
    val fatal: SkillImportError? = null,
    val fileCounts: Map<String, Int> = emptyMap(),
    val mcpConfigs: Map<String, List<SkillMcpConfig>> = emptyMap()
)

/** 压缩包元数据条目：只保留路径与类型标记，文件内容按需读取，避免整包条目字节长期驻留内存。 */
private data class ArchiveEntry(
    val path: String,
    val size: Long,
    val instruction: Boolean,
    val mcp: Boolean
)

/** 已归属到某个技能目录的压缩包条目。 */
private data class GroupedEntry(val entry: ArchiveEntry, val relativePath: String)

private data class GroupedTarget(val ownerDir: String, val grouped: GroupedEntry)

private class PlannedSkill(
    val archiveDir: String,
    val name: String,
    val entries: List<GroupedEntry>,
    val instructionBytes: ByteArray,
    val primaryRelative: String,
    val fileNames: MutableList<String> = mutableListOf(),
    val mcpConfigs: MutableList<SkillMcpConfig> = mutableListOf()
)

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

    /** 批量写盘并发度；本地 IO 与远程 SFTP 都由连接池/磁盘承担压力，避免一次压满。 */
    private const val WRITE_CONCURRENCY = 3

    private val MCP_CONFIG_FILE_NAMES = setOf(".mcp.json", "mcp_config.json")
    private val IGNORED_DIRECTORIES = setOf("__MACOSX", ".git", "work", "__pycache__", "build", ".gradle")

    private val writeExecutor = Executors.newFixedThreadPool(WRITE_CONCURRENCY)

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
            SkillImportReport(emptyList(), fatal = SkillImportError.IO_FAILED)
        }
    }

    /** 从压缩包输入流导入技能（一个包内可含多个技能目录）。 */
    fun importArchive(
        provider: FileAccessProvider,
        skillsRoot: String,
        existingNames: Set<String>,
        input: InputStream,
        fallbackName: String,
        onProgress: (SkillImportProgress) -> Unit = {}
    ): SkillImportReport {
        val startNano = System.nanoTime()
        val archiveBytes = readArchiveBytes(input)
            ?: return SkillImportReport(emptyList(), fatal = SkillImportError.INVALID_ARCHIVE)
        var totalBytes = 0L
        try {
            val metadata = readMetadata(archiveBytes)
            if (metadata.isEmpty()) return SkillImportReport(emptyList(), fatal = SkillImportError.INVALID_ARCHIVE)

            // 技能目录：含指令文件的条目所在目录（相对路径，根目录为 ""）。
            val skillDirs = metadata
                .filter { it.instruction }
                .map { it.path.substringBeforeLast('/', "") }
                .distinct()
            if (skillDirs.isEmpty()) return SkillImportReport(emptyList(), fatal = SkillImportError.NO_SKILL_FOUND)

            val grouped = groupEntries(metadata, skillDirs)
            val groupedByPath = grouped.flatMap { (dir, entries) ->
                entries.map { groupedEntry -> groupedEntry.entry.path to GroupedTarget(dir, groupedEntry) }
            }.toMap()

            val planned = mutableListOf<PlannedSkill>()
            val failures = mutableListOf<SkillImportFailure>()
            // 同批导入里已占用的名称，避免一个包内两个同名技能互相覆盖。
            val used = existingNames.toMutableSet()

            readInstructionEntries(
                archiveBytes = archiveBytes,
                grouped = grouped,
                groupedByPath = groupedByPath,
                planned = planned,
                failures = failures,
                used = used,
                fallbackName = fallbackName,
                onBytes = { bytes ->
                    totalBytes += bytes.size
                    checkTotalBytes(totalBytes)
                }
            )

            if (planned.isEmpty()) {
                return SkillImportReport(imported = emptyList(), failures = failures)
            }

            val totalFiles = planned.sumOf { it.entries.size }
            val parents = planned.flatMap { skill ->
                skill.entries.map { targetPath(skillsRoot, skill.name, it.relativePath) }
            }.mapNotNull { path -> path.substringBeforeLast('/', "").ifEmpty { null } }.distinct()
            val mkdirError = runCatching { parents.forEach { parent -> provider.mkdirs(parent) } }.exceptionOrNull()
            if (mkdirError != null) {
                FileLogger.e(TAG, "创建技能目录失败", mkdirError)
                planned.forEach { skill -> failures += SkillImportFailure(skill.name, SkillImportError.IO_FAILED) }
                return SkillImportReport(imported = emptyList(), failures = failures)
            }

            val futuresBySkill = LinkedHashMap<PlannedSkill, MutableList<java.util.concurrent.Future<Unit>>>()
            var processed = 0
            val contentReader = openReader(archiveBytes) ?: return SkillImportReport(emptyList(), fatal = SkillImportError.INVALID_ARCHIVE)
            contentReader.use { reader ->
                while (true) {
                    val meta = reader.next() ?: break
                    val target = groupedByPath[meta.path] ?: continue
                    val skill = planned.firstOrNull { it.archiveDir == target.ownerDir } ?: continue
                    val bytes = if (meta.instruction && target.grouped.relativePath == skill.primaryRelative) {
                        skill.instructionBytes
                    } else {
                        reader.readBytes().also { readBytes ->
                            totalBytes += readBytes.size
                            checkTotalBytes(totalBytes)
                        }
                    }
                    if (meta.mcp) {
                        skill.mcpConfigs += SkillMcpConfig(
                            relativePath = target.grouped.relativePath,
                            content = bytes.toString(Charsets.UTF_8)
                        )
                    }
                    skill.fileNames += target.grouped.relativePath
                    val writeTarget = targetPath(skillsRoot, skill.name, target.grouped.relativePath)
                    val future = writeExecutor.submit<Unit> {
                        provider.writeStream(writeTarget, ByteArrayInputStream(bytes), overwrite = true)
                    }
                    futuresBySkill.getOrPut(skill) { mutableListOf() } += future
                    processed++
                    onProgress(
                        SkillImportProgress(
                            processedFiles = processed,
                            totalFiles = totalFiles,
                            currentSkill = skill.name,
                            elapsedMillis = (System.nanoTime() - startNano) / 1_000_000
                        )
                    )
                }
            }

            val imported = mutableListOf<String>()
            val fileCounts = mutableMapOf<String, Int>()
            val mcpConfigs = mutableMapOf<String, List<SkillMcpConfig>>()
            planned.forEach { skill ->
                var skillError: Exception? = null
                futuresBySkill[skill].orEmpty().forEach { future ->
                    runCatching { future.get() }.onFailure { error ->
                        if (skillError == null) skillError = error as? Exception ?: IOException(error)
                    }
                }
                if (skillError != null) {
                    FileLogger.e(TAG, "写入技能文件失败: ${skill.name}", skillError)
                    failures += SkillImportFailure(skill.name, SkillImportError.IO_FAILED)
                } else {
                    imported += skill.name
                    fileCounts[skill.name] = skill.fileNames.size
                    mcpConfigs[skill.name] = skill.mcpConfigs.toList()
                }
            }
            return SkillImportReport(
                imported = imported,
                failures = failures,
                fileCounts = fileCounts,
                mcpConfigs = mcpConfigs
            )
        } catch (e: Exception) {
            FileLogger.w(TAG, "读取压缩包失败", e)
            return SkillImportReport(emptyList(), fatal = SkillImportError.INVALID_ARCHIVE)
        }
    }

    private fun readInstructionEntries(
        archiveBytes: ByteArray,
        grouped: Map<String, List<GroupedEntry>>,
        groupedByPath: Map<String, GroupedTarget>,
        planned: MutableList<PlannedSkill>,
        failures: MutableList<SkillImportFailure>,
        used: MutableSet<String>,
        fallbackName: String,
        onBytes: (ByteArray) -> Unit
    ) {
        val reader = openReader(archiveBytes) ?: return
        reader.use { archiveReader ->
            while (true) {
                val meta = archiveReader.next() ?: break
                val target = groupedByPath[meta.path] ?: continue
                if (!meta.instruction) continue
                if (planned.any { it.archiveDir == target.ownerDir }) continue

                val bytes = archiveReader.readBytes()
                onBytes(bytes)
                val text = bytes.toString(Charsets.UTF_8)
                val dirFallback = target.ownerDir.substringAfterLast('/').ifBlank { fallbackName }
                val parsed = SkillParser.parseText(text, dirFallback)
                val name = parsed.name.trim()
                val error = validate(name, used)
                if (error != null) {
                    failures += SkillImportFailure(name, error)
                    continue
                }
                val entries = grouped.getValue(target.ownerDir)
                val primaryEntry = entries.firstOrNull { it.entry.instruction } ?: continue
                planned += PlannedSkill(
                    archiveDir = target.ownerDir,
                    name = name,
                    entries = entries,
                    instructionBytes = bytes,
                    primaryRelative = primaryEntry.relativePath
                )
                used += name.lowercase()
            }
        }
    }

    private fun validate(name: String, existingNames: Set<String>): SkillImportError? = when {
        !SkillRepository.isValidName(name) -> SkillImportError.INVALID_NAME
        name.lowercase() in existingNames -> SkillImportError.NAME_CONFLICT
        else -> null
    }

    private fun rootFor(skillsRoot: String, name: String) = "${skillsRoot.trimEnd('/')}/$name"

    private fun targetPath(skillsRoot: String, name: String, relative: String) =
        "${rootFor(skillsRoot, name)}/$relative"

    private fun readArchiveBytes(input: InputStream): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0L
        return try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_TOTAL_BYTES) throw IOException("压缩包体积过大")
                output.write(buffer, 0, read)
            }
            if (output.size() == 0) null else output.toByteArray()
        } catch (e: Exception) {
            FileLogger.w(TAG, "读取压缩包字节失败", e)
            null
        }
    }

    private fun readMetadata(archiveBytes: ByteArray): List<ArchiveEntry> {
        val reader = openReader(archiveBytes) ?: return emptyList()
        return reader.use { archiveReader ->
            val entries = mutableListOf<ArchiveEntry>()
            while (true) {
                val entry = archiveReader.next() ?: break
                if (entries.size >= MAX_ENTRIES) throw IOException("压缩包条目过多")
                entries += entry
            }
            entries
        }
    }

    /**
     * 归属：每个文件归到最深的祖先技能目录（根目录技能兜底匹配全部）。
     * 只有一个技能时，技能目录外的插件脚本、图标、预设等配套文件也要保留；多技能包仍按目录隔离。
     */
    private fun groupEntries(
        entries: List<ArchiveEntry>,
        skillDirs: List<String>
    ): Map<String, List<GroupedEntry>> {
        val archiveRoot = commonRoot(entries.map { it.path })
        val retainOutsideSkillDir = skillDirs.size == 1
        val grouped = skillDirs.associateWith { mutableListOf<GroupedEntry>() }
        entries.forEach { entry ->
            val owner = skillDirs
                .filter { it.isEmpty() || entry.path.startsWith("$it/") }
                .maxByOrNull { it.length }
                ?: if (retainOutsideSkillDir) skillDirs.first() else return@forEach
            val relative = when {
                owner.isEmpty() -> entry.path
                entry.path.startsWith("$owner/") -> entry.path.substring(owner.length + 1)
                retainOutsideSkillDir -> relativeToRoot(entry.path, archiveRoot)
                else -> return@forEach
            }
            grouped.getValue(owner) += GroupedEntry(entry, relative)
        }
        return grouped
    }

    private fun openReader(archiveBytes: ByteArray): ArchiveReader? {
        val head = archiveBytes.copyOf(8)
        return when {
            looksLikeZip(head) -> ZipArchiveReader(archiveBytes)
            looksLikeSevenZ(head) -> SevenZipArchiveReader(archiveBytes)
            looksLikeGzip(head) -> StreamArchiveReader(
                TarArchiveInputStream(GzipCompressorInputStream(ByteArrayInputStream(archiveBytes)))
            )
            looksLikeXz(head) -> StreamArchiveReader(
                TarArchiveInputStream(XZCompressorInputStream(ByteArrayInputStream(archiveBytes)))
            )
            else -> runCatching {
                StreamArchiveReader(TarArchiveInputStream(ByteArrayInputStream(archiveBytes)))
            }.getOrNull()
        }
    }

    private fun archiveEntry(path: String, size: Long): ArchiveEntry? {
        val normalized = normalize(path) ?: return null
        if (isIgnoredArchivePath(normalized)) return null
        return ArchiveEntry(
            path = normalized,
            size = size,
            instruction = isInstructionFile(normalized.substringAfterLast('/')),
            mcp = isMcpFile(normalized.substringAfterLast('/'))
        )
    }

    private fun checkTotalBytes(total: Long) {
        if (total > MAX_TOTAL_BYTES) throw IOException("压缩包解压后体积过大")
    }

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
        val segments = cleaned.split('/')
        return cleaned == ".DS_Store" ||
            cleaned.endsWith("/.DS_Store") ||
            segments.any { it in IGNORED_DIRECTORIES }
    }

    private fun isInstructionFile(name: String): Boolean =
        name.equals(SKILL_FILE, ignoreCase = true) || name.equals(CLAUDE_FILE, ignoreCase = true)

    private fun isMcpFile(name: String): Boolean = name in MCP_CONFIG_FILE_NAMES

    private interface ArchiveReader : AutoCloseable {
        fun next(): ArchiveEntry?
        fun readBytes(): ByteArray
        override fun close()
    }

    private class ZipArchiveReader(archiveBytes: ByteArray) : ArchiveReader {
        private val zip = ZipInputStream(ByteArrayInputStream(archiveBytes))
        private var current: ZipEntry? = null

        override fun next(): ArchiveEntry? {
            while (true) {
                val entry = zip.nextEntry ?: return null
                if (entry.isDirectory) continue
                current = entry
                return archiveEntry(entry.name, entry.size)
            }
        }

        override fun readBytes(): ByteArray {
            val entry = current ?: throw IOException("no current zip entry")
            val bytes = zip.readBytesBounded(MAX_TOTAL_BYTES)
            zip.closeEntry()
            return bytes
        }

        override fun close() = zip.close()
    }

    private class SevenZipArchiveReader(archiveBytes: ByteArray) : ArchiveReader {
        private val archive = SevenZFile(SeekableInMemoryByteChannel(archiveBytes))
        private var current: SevenZArchiveEntry? = null

        override fun next(): ArchiveEntry? {
            while (true) {
                val entry = archive.nextEntry ?: return null
                if (entry.isDirectory) continue
                current = entry
                return archiveEntry(entry.name ?: "", entry.size)
            }
        }

        override fun readBytes(): ByteArray {
            val entry = current ?: throw IOException("no current 7z entry")
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val read = archive.read(buffer, 0, buffer.size)
                if (read < 0) break
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }

        override fun close() = archive.close()
    }

    private class StreamArchiveReader(private val stream: TarArchiveInputStream) : ArchiveReader {
        private var current: TarArchiveEntry? = null

        override fun next(): ArchiveEntry? {
            while (true) {
                val entry = stream.nextEntry ?: return null
                if (entry.isDirectory) continue
                current = entry
                return archiveEntry(entry.name, entry.size)
            }
        }

        override fun readBytes(): ByteArray = stream.readBytesBounded(MAX_TOTAL_BYTES)

        override fun close() = stream.close()
    }
}
