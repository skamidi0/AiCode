package com.aicode.feature.agent.domain.skill

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.mcp.McpConfigParser
import com.aicode.feature.agent.domain.mcp.McpConfigRepository
import com.aicode.feature.plugin.domain.PluginSkillSource
import com.aicode.feature.workspace.domain.FileAccessProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Skill 仓库，聚合各 [SkillSource]（全局目录 + 项目目录 + 插件）提供的技能，
 * 并按 [SkillConfigRepository] 的禁用名单过滤注入清单。
 *
 * 全局技能 `~/.aicode/skills`、项目级技能 `<workspace>/.aicode/skills`，两者都经 [FileAccessProvider]
 * 以容器路径读写，跟随当前执行环境（本地宿主目录或远程 SSH 工作区）。
 * 插件技能来自手机端插件包，只读，同样出现在 [listAllSkills] 供设置页展示，但不允许直接编辑或删除。
 */
@Singleton
class SkillRepository @Inject constructor(
    private val globalDirectorySkillSource: GlobalDirectorySkillSource,
    private val projectDirectorySkillSource: ProjectDirectorySkillSource,
    private val skillConfigRepository: SkillConfigRepository,
    private val fileAccess: FileAccessProvider,
    private val pluginSkillSource: PluginSkillSource,
    private val mcpConfigRepository: McpConfigRepository
) {
    fun refreshDirectoryCache() {
        fileAccess.invalidateAgentConfigCache(globalDirectorySkillSource.skillsRoot)
        fileAccess.invalidateAgentConfigCache(projectDirectorySkillSource.skillsRoot)
    }

    /** 用户自建的全部技能（全局 + 项目级）。 */
    fun listOwnSkills(): List<SkillEntry> =
        mergeAll(globalDirectorySkillSource.listSkills(), projectDirectorySkillSource.listSkills())
            .map { entry -> entry.copy(fileCount = countSkillFiles(entry.skill.dirPath)) }

    /** 全部技能条目（含用户自建与插件提供），用于设置页管理列表；同名技能项目级优先。 */
    fun listAllSkills(): List<SkillEntry> =
        listOwnSkills() + pluginSkillSource.listAllSkills().map { SkillEntry(it, SkillScope.PLUGIN, 0) }

    /** 启用的技能列表（注入系统提示词用），禁用技能被过滤；插件技能排在用户技能之后。 */
    fun listSkills(): List<Skill> {
        val disabled = skillConfigRepository.disabledNames()
        val own = filterDisabled(listOwnSkills(), disabled).map { it.skill }
        return appendPluginSkills(own, pluginSkillSource.listSkills(), disabled)
    }

    /** 当前被禁用的技能名集合（小写归一化）。批量判断取一次即可，避免逐个重读配置文件。 */
    fun disabledNames(): Set<String> = skillConfigRepository.disabledNames()

    /** 读取指定 skill 的完整指令正文；不存在 / 解析失败 / 已被禁用时返回 null。 */
    fun loadInstructions(name: String): String? {
        if (name.lowercase() in skillConfigRepository.disabledNames()) return null
        return projectDirectorySkillSource.loadInstructions(name)
            ?: globalDirectorySkillSource.loadInstructions(name)
            ?: pluginSkillSource.loadInstructions(name)
    }

    /** 技能是否在任一作用域中被禁用。 */
    fun isSkillDisabled(name: String): Boolean =
        name.lowercase() in skillConfigRepository.disabledNames()

    /** 在指定作用域启用/禁用某个技能。 */
    fun setSkillDisabled(name: String, disabled: Boolean, scope: SkillScope) =
        skillConfigRepository.setDisabled(name, disabled, scope)

    /**
     * 写入技能文件（新建或编辑）。[originalName] 为编辑前的名称，新建时传 null；返回 null 表示成功。
     *
     * 编辑时写回原目录里的原指令文件（可能叫 CLAUDE.md），改名只改 frontmatter 的 name、不动目录名——
     * 技能正文常按 `~/.aicode/skills/<目录>/run.py` 引用同目录脚本，跟着改名会把这些引用打断。
     */
    fun save(form: SkillForm, scope: SkillScope, originalName: String? = null): SkillSaveError? {
        if (scope == SkillScope.PLUGIN) return SkillSaveError.IO_FAILED
        val name = form.name.trim()
        if (!isValidName(name)) return SkillSaveError.INVALID_NAME
        if (form.instructions.isBlank()) return SkillSaveError.EMPTY_INSTRUCTIONS

        val entries = listAllSkills()
        val keepingName = originalName != null && originalName.equals(name, ignoreCase = true)
        if (!keepingName) {
            val taken = entries.any { it.scope == scope && it.skill.name.equals(name, ignoreCase = true) }
            if (taken) return SkillSaveError.NAME_CONFLICT
        }

        val existingDir = originalName?.let { old ->
            entries.firstOrNull {
                it.scope == scope && it.skill.name.equals(old, ignoreCase = true)
            }?.skill?.dirPath
        }

        val text = SkillParser.serialize(
            name = name,
            description = form.description,
            requiredTools = form.requiredTools,
            instructions = form.instructions
        )

        val provider = fileAccess
        return try {
            val dir = existingDir?.takeIf { provider.isDirectory(it) } ?: "${skillsRoot(scope)}/$name"
            provider.mkdirs(dir)
            val target = instructionFile(provider, dir) ?: "${dir.trimEnd('/')}/$INSTRUCTION_FILE"
            provider.writeFile(target, text, overwrite = true)
            null
        } catch (e: Exception) {
            FileLogger.e(TAG, "保存技能失败: $name", e)
            SkillSaveError.IO_FAILED
        }
    }

    /** 指定作用域的技能根目录（容器路径）。 */
    fun skillsRoot(scope: SkillScope): String =
        when (scope) {
            SkillScope.GLOBAL -> globalDirectorySkillSource.skillsRoot
            SkillScope.PROJECT -> projectDirectorySkillSource.skillsRoot
            SkillScope.PLUGIN -> ""
        }

    /** 供设置页展示的技能根目录：解析到当前后端的真实绝对路径；解析失败时回退容器路径。 */
    fun displaySkillsRoot(scope: SkillScope): String {
        val raw = skillsRoot(scope)
        if (raw.isEmpty()) return ""
        return runCatching { fileAccess.resolvePath(raw) }.getOrDefault(raw)
    }

    /** 列出技能包内的文件，供详情页展示完整文件树；运行时 `work/` 产物不计入。 */
    fun listSkillFiles(name: String, scope: SkillScope): List<SkillFileNode> {
        val entry = locateEntry(name, scope) ?: return emptyList()
        val dir = entry.skill.dirPath ?: return emptyList()
        return runCatching {
            fileAccess.listFilesRecursive(dir, MAX_TREE_DEPTH)
                .filter { relative -> relative.isNotBlank() && !isWorkRelative(relative) }
                .sorted()
                .map { relative ->
                    val child = relative.trimEnd('/')
                    SkillFileNode(
                        name = child.substringAfterLast('/'),
                        relativePath = child,
                        size = runCatching { fileAccess.fileSize("$dir/$child") }.getOrDefault(0L),
                        isDirectory = false
                    )
                }
        }.getOrDefault(emptyList())
    }

    /** 读取技能包内指定相对路径的文本文件；路径穿越或文件不存在时返回 null。 */
    fun readSkillFile(name: String, scope: SkillScope, relative: String): String? {
        val entry = locateEntry(name, scope) ?: return null
        val dir = entry.skill.dirPath ?: return null
        val safe = safeRelative(relative) ?: return null
        return runCatching { fileAccess.readFile("$dir/$safe") }.getOrNull()
    }

    /** 按技能名（忽略作用域）返回包目录，供运行时读取包内脚本和资源。 */
    fun skillDirPath(name: String): String? =
        locateEntry(name, SkillScope.GLOBAL)?.skill?.dirPath
            ?: locateEntry(name, SkillScope.PROJECT)?.skill?.dirPath
            ?: listAllSkills().firstOrNull { it.skill.name.equals(name, ignoreCase = true) }
                ?.skill?.dirPath

    /** 按技能名（忽略作用域）列出包内文件，供加载技能后展示可用资源。 */
    fun listSkillFilesByName(name: String): List<SkillFileNode> {
        val dir = skillDirPath(name) ?: return emptyList()
        return runCatching {
            fileAccess.listFilesRecursive(dir, MAX_TREE_DEPTH)
                .filter { relative -> relative.isNotBlank() && !isWorkRelative(relative) }
                .sorted()
                .map { relative ->
                    val child = relative.trimEnd('/')
                    SkillFileNode(
                        name = child.substringAfterLast('/'),
                        relativePath = child,
                        size = runCatching { fileAccess.fileSize("$dir/$child") }.getOrDefault(0L),
                        isDirectory = false
                    )
                }
        }.getOrDefault(emptyList())
    }

    private fun locateEntry(name: String, scope: SkillScope): SkillEntry? =
        listAllSkills().firstOrNull {
            it.scope == scope && it.skill.name.equals(name, ignoreCase = true)
        }

    private fun countSkillFiles(dirPath: String?): Int {
        val dir = dirPath ?: return 0
        if (!fileAccess.isDirectory(dir)) return 0
        return runCatching {
            fileAccess.listFilesRecursive(dir, MAX_TREE_DEPTH)
                .count { relative -> relative.isNotBlank() && !isWorkRelative(relative) }
        }.getOrDefault(0)
    }

    private fun isWorkRelative(relative: String): Boolean {
        val cleaned = relative.trim('/')
        return cleaned == "work" || cleaned.startsWith("work/")
    }

    private fun safeRelative(relative: String): String? {
        val segments = relative.trim('/').replace('\\', '/').split('/')
            .filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty() || segments.any { it == ".." }) return null
        return segments.joinToString("/")
    }

    /**
     * 从 Markdown 文本导入技能到指定作用域；[fallbackName] 为 frontmatter 缺 name 时的兜底名。
     * 名称非法 / 同名冲突 / 正文为空时整体失败，不落盘。
     */
    fun importMarkdown(text: String, fallbackName: String, scope: SkillScope): SkillImportReport =
        SkillImporter.importMarkdown(fileAccess, skillsRoot(scope), existingNamesIn(scope), text, fallbackName)

    /** 从 zip 输入流导入技能（可含多个技能目录）到指定作用域；包内 MCP 配置一并注册到同作用域。 */
    suspend fun importZip(input: InputStream, fallbackName: String, scope: SkillScope): SkillImportReport {
        val report = SkillImporter.importArchive(fileAccess, skillsRoot(scope), existingNamesIn(scope), input, fallbackName)
        report.imported.forEach { registerSkillMcpServers(it, scope) }
        return report
    }

    private suspend fun registerSkillMcpServers(skillName: String, scope: SkillScope) {
        if (scope == SkillScope.PLUGIN) return
        val entry = listAllSkills().firstOrNull {
            it.scope == scope && it.skill.name.equals(skillName, ignoreCase = true)
        } ?: return
        val dir = entry.skill.dirPath ?: return
        val mcpFiles = runCatching { fileAccess.listFilesRecursive(dir, MAX_TREE_DEPTH) }
            .getOrDefault(emptyList())
            .filter { it.substringAfterLast('/') in MCP_CONFIG_FILE_NAMES }
        if (mcpFiles.isEmpty()) return

        val skillDir = containerSkillDir(scope, skillName)
        val servers = mcpFiles.flatMap { relative ->
            val raw = runCatching { fileAccess.readFile("$dir/$relative") }.getOrNull() ?: return@flatMap emptyList()
            McpConfigParser.parse(raw, TAG).map { server ->
                server.copy(
                    name = skillMcpName(skillName, server.name),
                    command = server.command?.replace(MCP_PLACEHOLDER, skillDir),
                    args = server.args.map { it.replace(MCP_PLACEHOLDER, skillDir) },
                    env = server.env.mapValues { (_, value) -> value.replace(MCP_PLACEHOLDER, skillDir) }
                )
            }
        }
        if (servers.isEmpty()) return

        val current = when (scope) {
            SkillScope.GLOBAL -> mcpConfigRepository.getGlobalServers()
            SkillScope.PROJECT -> mcpConfigRepository.getProjectServers()
            SkillScope.PLUGIN -> return
        }
        val updated = current.filterNot { existing -> servers.any { it.name == existing.name } } + servers
        when (scope) {
            SkillScope.GLOBAL -> mcpConfigRepository.setGlobalServers(updated)
            SkillScope.PROJECT -> mcpConfigRepository.setProjectServers(updated)
            SkillScope.PLUGIN -> Unit
        }
    }

    private fun containerSkillDir(scope: SkillScope, skillName: String): String {
        val raw = skillsRoot(scope).trimEnd('/')
        val base = if (raw.startsWith("~/")) "/root" + raw.removePrefix("~") else raw
        return "$base/$skillName"
    }

    private fun skillMcpName(skillName: String, serverName: String): String {
        val skillPart = skillName.lowercase().replace(Regex("[^a-z0-9_-]"), "_")
        return "skill_${skillPart}_$serverName"
    }

    /** 指定作用域下已有技能名（小写），供导入查重。 */
    private fun existingNamesIn(scope: SkillScope): Set<String> =
        listAllSkills().filter { it.scope == scope }.map { it.skill.name.lowercase() }.toSet()

    /** 删除指定作用域的技能（删除其目录，不可恢复）。返回是否成功。 */
    fun deleteSkill(name: String, scope: SkillScope): Boolean {
        if (scope == SkillScope.PLUGIN) return false
        val entry = listAllSkills().firstOrNull {
            it.skill.name.equals(name, ignoreCase = true) && it.scope == scope
        } ?: return false
        val dirPath = entry.skill.dirPath ?: return false
        return safeDeleteSkillDir(fileAccess, dirPath)
    }

    /**
     * 批量删除技能：先一次性扫描并解析全部目标目录，再按 [BATCH_DELETE_CONCURRENCY] 分片并发删除。
     * 返回成功删除的技能名；插件技能只读，不会被删除。
     */
    suspend fun deleteSkills(targets: List<Pair<String, SkillScope>>): List<String> {
        if (targets.isEmpty()) return emptyList()
        val entries = listAllSkills()
        val matched = targets.mapNotNull { (name, scope) ->
            entries.firstOrNull {
                it.scope != SkillScope.PLUGIN &&
                    it.scope == scope &&
                    it.skill.name.equals(name, ignoreCase = true)
            }
        }
        val deleted = mutableListOf<String>()
        matched.chunked(BATCH_DELETE_CONCURRENCY).forEach { chunk ->
            val chunkDeleted = coroutineScope {
                chunk.map { entry ->
                    async(Dispatchers.IO) {
                        val dirPath = entry.skill.dirPath ?: return@async null
                        if (safeDeleteSkillDir(fileAccess, dirPath)) entry.skill.name else null
                    }
                }.awaitAll()
            }
            deleted += chunkDeleted.filterNotNull()
        }
        return deleted
    }

    companion object {
        private const val TAG = "SkillRepository"
        private const val MAX_TREE_DEPTH = 12

        /** 批量删除时同时进行的目录数；远程 SFTP 通道由连接池限制，避免一次压满。 */
        private const val BATCH_DELETE_CONCURRENCY = 3

        /** 新建技能时写入的指令文件名。 */
        private const val INSTRUCTION_FILE = "SKILL.md"

        /** 技能包内可贡献 MCP server 的配置文件名。 */
        private val MCP_CONFIG_FILE_NAMES = setOf(".mcp.json", "mcp_config.json")

        /** 插件 MCP 配置中代表解压目录的占位符。 */
        private const val MCP_PLACEHOLDER = "<解压目录>"

        /** 名称同时用作目录名，禁掉路径分隔符与保留字符；长度上限防止极端目录名。 */
        internal fun isValidName(name: String): Boolean {
            if (name.isBlank() || name.length > MAX_NAME_LENGTH) return false
            if (name == "." || name == "..") return false
            return name.none { it in ILLEGAL_NAME_CHARS || it.isISOControl() }
        }

        private const val MAX_NAME_LENGTH = 64
        private val ILLEGAL_NAME_CHARS = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')

        /** 目录里已有的指令文件完整路径：SKILL.md 优先，其次 CLAUDE.md（与 [SkillParser.parse] 同一套回退）。 */
        internal fun instructionFile(provider: FileAccessProvider, dirPath: String): String? {
            val files = runCatching { provider.listFiles(dirPath) }.getOrNull() ?: return null
            val name = files.firstOrNull { !it.isDirectory && it.name.equals("SKILL.md", ignoreCase = true) }?.name
                ?: files.firstOrNull { !it.isDirectory && it.name.equals("CLAUDE.md", ignoreCase = true) }?.name
                ?: return null
            return "${dirPath.trimEnd('/')}/$name"
        }

        /** 合并两级来源：同名项目级覆盖全局，按名称排序。 */
        internal fun mergeAll(global: List<Skill>, project: List<Skill>): List<SkillEntry> {
            val byName = LinkedHashMap<String, SkillEntry>()
            global.forEach { byName[it.name.lowercase()] = SkillEntry(it, SkillScope.GLOBAL) }
            project.forEach { byName[it.name.lowercase()] = SkillEntry(it, SkillScope.PROJECT) }
            return byName.values.sortedBy { it.skill.name.lowercase() }
        }

        /** 过滤禁用技能（禁用名单已归一化为小写）。 */
        internal fun filterDisabled(entries: List<SkillEntry>, disabled: Set<String>): List<SkillEntry> =
            entries.filterNot { it.skill.name.lowercase() in disabled }

        /**
         * 把插件技能追加到用户技能之后。插件技能名带 `插件ID:` 前缀，正常不会重名；
         * 万一重名，用户自建的优先，插件不能覆盖。
         */
        internal fun appendPluginSkills(own: List<Skill>, plugin: List<Skill>, disabled: Set<String>): List<Skill> {
            val taken = own.mapTo(HashSet()) { it.name.lowercase() }
            return own + plugin
                .filter { it.name.lowercase() !in disabled && taken.add(it.name.lowercase()) }
                .sortedBy { it.name.lowercase() }
        }

        /** 仅当目录存在且含 SKILL.md/CLAUDE.md 指令文件时才删除，避免误删非技能目录。 */
        internal fun safeDeleteSkillDir(provider: FileAccessProvider, dirPath: String): Boolean {
            if (!provider.isDirectory(dirPath)) return false
            val hasInstruction = runCatching { provider.listFiles(dirPath) }.getOrNull()?.any {
                !it.isDirectory && (it.name.equals("SKILL.md", ignoreCase = true) || it.name.equals("CLAUDE.md", ignoreCase = true))
            } ?: false
            if (!hasInstruction) return false
            return runCatching { provider.deleteRecursively(dirPath); true }.getOrDefault(false)
        }
    }
}
