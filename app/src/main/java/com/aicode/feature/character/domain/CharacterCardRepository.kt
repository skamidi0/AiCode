package com.aicode.feature.character.domain

import android.content.Context
import android.net.Uri
import com.aicode.core.util.FileLogger
import com.aicode.core.util.PickedUriReader
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 角色卡仓库：`filesDir/characters/<id>.json` 一条一张卡。
 *
 * 导入支持酒馆 JSON（v1/v2）与 PNG（tEXt `chara`）；导出统一写成 v2 JSON，
 * 需要分享时由 UI 层用 FileProvider 发 ACTION_SEND。
 */
@Singleton
class CharacterCardRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        const val BUILT_IN_ID = "builtin-control-assistant"
        private const val TAG = "CharacterCardRepository"
        private const val MAX_ENTRY_BYTES = 2 * 1024 * 1024
        private const val MAX_ARCHIVE_BYTES = 24 * 1024 * 1024
        private const val MAX_ARCHIVE_ENTRIES = 256
        private val AVATAR_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif")
        private val CARD_EXTENSIONS = setOf("json", "png", "md", "txt")
        private val CARD_DOC_EXTENSIONS = setOf("json", "md", "txt")
        private val JSON = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    }

    private val dir: File
        get() = File(context.filesDir, "characters").apply { mkdirs() }

    private val packageDir: File
        get() = File(context.filesDir, "character_packages").apply { mkdirs() }

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    init {
        seedBuiltInCard()
    }

    fun findById(id: String): CharacterCard? = listAll().firstOrNull { it.id == id }

    private fun seedBuiltInCard() = runCatching {
        val cardFile = File(dir, "$BUILT_IN_ID.json")
        if (cardFile.exists()) return@runCatching
        val identityPrompt = context.assets
            .open("characters/default-control-assistant.md")
            .bufferedReader()
            .use { it.readText() }
        val now = System.currentTimeMillis()
        save(
            CharacterCard(
                id = BUILT_IN_ID,
                name = "总控执行助手",
                description = "严谨、主动、守边界的默认执行助手：先读记忆、分析任务、查找技能，并在用户授权范围内执行。",
                identityPrompt = identityPrompt,
                tags = "执行助手,默认角色",
                createdAt = now,
                updatedAt = now
            )
        )
    }.onFailure { FileLogger.w(TAG, "内置默认角色卡写入失败", it) }

    fun listAll(): List<CharacterCard> = runCatching {
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.mapNotNull { file ->
                runCatching {
                    JSON.decodeFromString(CharacterCard.serializer(), file.readText()).let { card ->
                        card.copy(
                            name = CharacterCard.normalizeName(card.name),
                            description = CharacterCard.normalizeText(card.description),
                            personality = CharacterCard.normalizeText(card.personality),
                            scenario = CharacterCard.normalizeText(card.scenario),
                            firstMessage = CharacterCard.normalizeText(card.firstMessage),
                            exampleDialogue = CharacterCard.normalizeText(card.exampleDialogue),
                            creatorNotes = CharacterCard.normalizeText(card.creatorNotes),
                            identityPrompt = CharacterCard.normalizeText(card.identityPrompt),
                            tags = CharacterCard.normalizeText(card.tags)
                        )
                    }
                }
                    .onFailure { FileLogger.w(TAG, "解析角色卡失败: ${file.name}", it) }
                    .getOrNull()
            }
            ?.sortedByDescending { it.updatedAt }
            .orEmpty()
    }.getOrDefault(emptyList())

    fun save(card: CharacterCard): Boolean = runCatching {
        File(dir, "${card.id}.json")
            .writeText(JSON.encodeToString(CharacterCard.serializer(), card))
        _revision.value++
        true
    }.getOrElse {
        FileLogger.w(TAG, "保存角色卡失败: ${card.name}", it)
        false
    }

    fun delete(id: String): Boolean = runCatching {
        val ok = File(dir, "$id.json").let { it.exists() && it.delete() }
        if (ok) {
            File(packageDir, id).deleteRecursively()
            deleteAvatar(id)
            _revision.value++
        }
        ok
    }.getOrDefault(false)

    /** 从用户选中的文件导入一张卡；失败返回错误文案。 */
    /** 导入结果：成功时带卡片，失败时带可直接展示的错误文案。 */
    data class ImportOutcome(val card: CharacterCard? = null, val error: String? = null)

    fun importFromUri(uri: Uri): ImportOutcome = importArchiveUri(uri).firstOrNull()
        ?: ImportOutcome(error = "不是有效的角色卡（支持 JSON / PNG / .md / .txt / ZIP / 7z）")

    /** 导入压缩包或单文件；ZIP / 7z 内的多张角色卡会逐张返回。 */
    fun importArchiveUri(uri: Uri): List<ImportOutcome> {
        val bytes = runCatching {
            PickedUriReader.openInput(context, uri)?.use { it.readBytes() }
        }.getOrNull() ?: return listOf(ImportOutcome(error = "无法读取所选文件"))
        if (bytes.size > MAX_ARCHIVE_BYTES) return listOf(ImportOutcome(error = "压缩包超过 24 MB，已拒绝导入"))
        return runCatching { importBytes(bytes, displayNameOf(uri)) }
            .getOrElse { listOf(ImportOutcome(error = "读取压缩包失败：${it.message ?: "文件格式损坏"}")) }
    }

    private fun importBytes(bytes: ByteArray, fallbackName: String?): List<ImportOutcome> = when {
        isZipArchive(bytes) -> importZip(bytes)
        isSevenZArchive(bytes) -> importSevenZ(bytes)
        else -> listOf(importSingle(bytes, fallbackName, null))
    }

    private fun importZip(bytes: ByteArray): List<ImportOutcome> {
        val entries = mutableListOf<Pair<String, ByteArray>>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) entries += entry.name to readCapped(zip)
                zip.closeEntry()
            }
        }
        return importEntries(entries)
    }

    private fun importSevenZ(bytes: ByteArray): List<ImportOutcome> {
        val entries = mutableListOf<Pair<String, ByteArray>>()
        SeekableInMemoryByteChannel(bytes).use { channel ->
            SevenZFile(channel).use { archive ->
                while (true) {
                    val entry = archive.nextEntry ?: break
                    entries += (entry.name ?: "") to readSevenZCapped(archive, entry)
                }
            }
        }
        return importEntries(entries)
    }

    private fun importEntries(entries: List<Pair<String, ByteArray>>): List<ImportOutcome> {
        if (entries.size > MAX_ARCHIVE_ENTRIES) throw IOException("压缩包条目过多")
        val groups = entries.groupBy { archiveRoot(it.first) }
        val results = mutableListOf<ImportOutcome>()

        groups.forEach { (root, group) ->
            val avatars = group
                .filter { extensionOf(it.first) in AVATAR_EXTENSIONS }
                .associate { (name, data) -> baseNameOf(name) to data }
            group
                .filter { extensionOf(it.first) in CARD_EXTENSIONS }
                .forEach { (name, data) ->
                    val fallbackName = name.substringAfterLast('/').substringBeforeLast('.')
                    val avatar = avatars[baseNameOf(name)]
                        ?: avatars["avatar"]
                        ?: avatars["icon"]
                        ?: avatars.values.firstOrNull()
                    val outcome = importSingle(data, fallbackName, avatar)
                    val card = outcome.card
                    if (card == null) {
                        results += outcome
                    } else {
                        val assets = savePackageAssets(card.id, root, group)
                        val persisted = card.copy(packageDir = card.id, archiveAssets = assets)
                        save(persisted)
                        results += outcome.copy(card = persisted)
                    }
                }
        }

        return results.ifEmpty {
            listOf(ImportOutcome(error = "压缩包内没有有效的角色卡（JSON / PNG / MD / TXT）"))
        }
    }

    private fun importSingle(
        bytes: ByteArray,
        fallbackName: String?,
        archiveAvatar: ByteArray?
    ): ImportOutcome {
        val text = bytes.toString(Charsets.UTF_8)
        val card = if (CharacterCardCodec.isPng(bytes)) {
            CharacterCardCodec.parsePng(bytes)
        } else {
            CharacterCardCodec.parseJson(text)
                ?: CharacterCardCodec.parseMarkdown(text, fallbackName ?: "未命名角色")
        } ?: return ImportOutcome(error = "不是有效的角色卡（支持酒馆 JSON / 带 chara 段的 PNG / .md / .txt）")

        val existing = listAll().firstOrNull { it.name.equals(card.name, ignoreCase = true) }
        val finalCard = if (existing != null) card.copy(id = existing.id) else card
        val avatarPath = when {
            finalCard.avatarUri != null && finalCard.avatarUri.startsWith("data:") -> {
                val avatarBytes = decodeDataUrl(finalCard.avatarUri)
                    ?: return ImportOutcome(error = "角色卡头像解码失败")
                saveAvatarBytes(finalCard.id, avatarBytes)
            }
            archiveAvatar != null && archiveAvatar.isNotEmpty() -> saveAvatarBytes(finalCard.id, archiveAvatar)
            CharacterCardCodec.isPng(bytes) -> saveAvatarBytes(finalCard.id, bytes)
            else -> null
        }
        val namedCard = finalCard.copy(
            name = CharacterCard.normalizeName(finalCard.name),
            description = CharacterCard.normalizeText(finalCard.description),
            personality = CharacterCard.normalizeText(finalCard.personality),
            scenario = CharacterCard.normalizeText(finalCard.scenario),
            firstMessage = CharacterCard.normalizeText(finalCard.firstMessage),
            exampleDialogue = CharacterCard.normalizeText(finalCard.exampleDialogue),
            creatorNotes = CharacterCard.normalizeText(finalCard.creatorNotes),
            identityPrompt = CharacterCard.normalizeText(finalCard.identityPrompt),
            tags = CharacterCard.normalizeText(finalCard.tags)
        )
        val persistedCard = if (avatarPath != null) namedCard.copy(avatarUri = avatarPath) else namedCard
        return if (save(persistedCard)) ImportOutcome(card = persistedCard) else ImportOutcome(error = "保存角色卡失败")
    }

    /** 从 content URI 猜文件名（去掉扩展名），作为 md/txt 卡的兜底角色名。 */
    private fun displayNameOf(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                cursor.getString(idx)?.substringBeforeLast('.')?.trim()?.takeIf { it.isNotBlank() }
            } else null
        }
    }.getOrNull()

    /**
     * 把选中的头像图片复制到 `filesDir/character_avatars/<cardId>.img`。
     * 复制而不是只存 URI：外部 URI 的读权限会随重启失效，本地副本才能长期显示。
     * 返回绝对路径；失败返回 null。
     */
    fun saveAvatar(cardId: String, uri: Uri): String? = runCatching {
        val bytes = com.aicode.core.util.PickedUriReader.openInput(context, uri)?.use { it.readBytes() }
            ?: return null
        saveAvatarBytes(cardId, bytes)
    }.getOrNull()

    private fun saveAvatarBytes(cardId: String, bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        val dir = File(context.filesDir, "character_avatars").apply { mkdirs() }
        val target = File(dir, "$cardId.img")
        target.outputStream().use { it.write(bytes) }
        return target.absolutePath
    }

    private fun decodeDataUrl(dataUrl: String): ByteArray? {
        val comma = dataUrl.indexOf(',')
        if (comma < 0) return null
        return runCatching { Base64.getDecoder().decode(dataUrl.substring(comma + 1)) }.getOrNull()
    }

    private fun avatarDataUrl(path: String): String? = runCatching {
        val file = File(path)
        if (!file.exists() || file.length() == 0L) return null
        val bytes = file.readBytes()
        val mime = when {
            bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "image/png"
            bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "image/jpeg"
            bytes.size >= 12 && bytes.copyOfRange(0, 12).decodeToString().startsWith("RIFF") &&
                bytes.copyOfRange(8, 12).decodeToString() == "WEBP" -> "image/webp"
            else -> "image/png"
        }
        "data:$mime;base64," + Base64.getEncoder().encodeToString(bytes)
    }.getOrNull()

    /** 删除角色时一并清掉头像副本。 */
    fun deleteAvatar(cardId: String) {
        runCatching { File(context.filesDir, "character_avatars/$cardId.img").delete() }
    }

    /** 导出为酒馆 v2 JSON 文件（放 cache 供分享），头像以 data URL 一并写入；返回文件。 */
    fun exportToFile(card: CharacterCard): File? = runCatching {
        val exportedCard = card.avatarUri?.let { path ->
            avatarDataUrl(path)?.let { card.copy(avatarUri = it) }
        } ?: card
        val exports = File(context.cacheDir, "character_exports").apply { mkdirs() }
        val safeName = card.name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        File(exports, "$safeName.json").apply {
            writeText(CharacterCardCodec.toJson(exportedCard))
        }
    }.getOrNull()

    /** 导出 ZIP / 7z 迁移包：JSON 内仍带 data URL 头像，包内同时保留独立头像文件。 */
    fun exportToArchive(card: CharacterCard, format: String): File? = runCatching {
        val exportedCard = card.avatarUri?.let { path ->
            avatarDataUrl(path)?.let { card.copy(avatarUri = it) }
        } ?: card
        val json = CharacterCardCodec.toJson(exportedCard).toByteArray(Charsets.UTF_8)
        val exports = File(context.cacheDir, "character_exports").apply { mkdirs() }
        val rawName = CharacterCard.normalizeName(card.name)
        val safeName = rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { "character-card" }
        val avatarBytes = card.avatarUri?.let { path ->
            runCatching { File(path).takeIf { it.exists() && it.length() > 0 }?.readBytes() }.getOrNull()
        }
        val avatarExt = avatarExtension(avatarBytes)
        val assets = loadPackageAssets(card)
        when (format.lowercase()) {
            "7z" -> File(exports, "$safeName.7z").also {
                writeSevenZ(it, "$safeName.json", json, avatarBytes, avatarExt, assets)
            }
            else -> File(exports, "$safeName.zip").also {
                writeZip(it, "$safeName.json", json, avatarBytes, avatarExt, assets)
            }
        }
    }.getOrNull()

    private fun writeZip(
        target: File,
        jsonName: String,
        json: ByteArray,
        avatar: ByteArray?,
        avatarExt: String,
        assets: Map<String, ByteArray>
    ) {
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(jsonName))
            zip.write(json)
            zip.closeEntry()
            if (avatar != null && avatar.isNotEmpty()) {
                zip.putNextEntry(ZipEntry("avatar.$avatarExt"))
                zip.write(avatar)
                zip.closeEntry()
            }
            assets.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    private fun writeSevenZ(
        target: File,
        jsonName: String,
        json: ByteArray,
        avatar: ByteArray?,
        avatarExt: String,
        assets: Map<String, ByteArray>
    ) {
        SevenZOutputFile(target).use { archive ->
            fun writeEntry(name: String, bytes: ByteArray) {
                val entry = SevenZArchiveEntry()
                entry.setName(name)
                archive.putArchiveEntry(entry)
                archive.write(bytes)
                archive.closeArchiveEntry()
            }
            writeEntry(jsonName, json)
            if (avatar != null && avatar.isNotEmpty()) writeEntry("avatar.$avatarExt", avatar)
            assets.forEach { (name, bytes) -> writeEntry(name, bytes) }
        }
    }

    private fun avatarExtension(bytes: ByteArray?): String {
        if (bytes == null || bytes.isEmpty()) return "png"
        return when {
            bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "png"
            bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "jpg"
            bytes.size >= 12 && bytes.copyOfRange(0, 12).decodeToString().startsWith("RIFF") &&
                bytes.copyOfRange(8, 12).decodeToString() == "WEBP" -> "webp"
            else -> "png"
        }
    }

    private fun extensionOf(name: String): String =
        name.substringAfterLast('.', "").trim().lowercase()

    private fun baseNameOf(name: String): String =
        name.substringBeforeLast('.').trim().lowercase()

    /** 压缩包按最外层目录分组；根目录散放的文件归到同一角色包。 */
    private fun archiveRoot(path: String): String {
        val segments = path.trim('/').split('/')
        return if (segments.size > 1) segments.first() else ""
    }

    private fun stripRoot(root: String, path: String): String {
        val cleaned = path.trim('/')
        return if (root.isEmpty()) cleaned else cleaned.removePrefix("$root/")
    }

    /** 保存角色卡随包资产（图片、世界书、辅助文本等），保持压缩包内相对目录不拆散。 */
    private fun savePackageAssets(
        cardId: String,
        root: String,
        group: List<Pair<String, ByteArray>>
    ): List<String> {
        val target = File(packageDir, cardId)
        val targetRoot = runCatching { target.canonicalPath }.getOrDefault(target.absolutePath)
        val saved = mutableListOf<String>()
        group.forEach { (path, data) ->
            if (extensionOf(path) in CARD_DOC_EXTENSIONS) return@forEach
            val relative = stripRoot(root, path)
            val out = File(target, relative)
            val outPath = runCatching { out.canonicalPath }.getOrDefault(out.absolutePath)
            if (!outPath.startsWith(targetRoot)) return@forEach
            out.parentFile?.mkdirs()
            out.writeBytes(data)
            saved += relative
        }
        return saved
    }

    private fun loadPackageAssets(card: CharacterCard): Map<String, ByteArray> {
        val rootName = card.packageDir ?: card.id
        val root = File(packageDir, rootName)
        if (!root.exists() || !root.isDirectory) return emptyMap()
        val result = mutableMapOf<String, ByteArray>()
        root.walkTopDown().filter { it.isFile }.forEach { file ->
            val relative = root.toPath().relativize(file.toPath()).toString().replace('\\', '/')
            runCatching { file.readBytes() }.getOrNull()?.let { result[relative] = it }
        }
        return result
    }

    private fun isZipArchive(bytes: ByteArray): Boolean = bytes.size >= 4 &&
        bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()

    private fun isSevenZArchive(bytes: ByteArray): Boolean = bytes.size >= 6 &&
        bytes[0].toInt() and 0xFF == 0x37 && bytes[1].toInt() and 0xFF == 0x7A &&
        bytes[2].toInt() and 0xFF == 0xBC && bytes[3].toInt() and 0xFF == 0xAF &&
        bytes[4].toInt() and 0xFF == 0x27 && bytes[5].toInt() and 0xFF == 0x1C

    private fun readCapped(input: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() < MAX_ENTRY_BYTES) {
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        if (out.size() >= MAX_ENTRY_BYTES) throw IOException("压缩包条目过大")
        return out.toByteArray()
    }

    private fun readSevenZCapped(archive: SevenZFile, entry: SevenZArchiveEntry): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() < MAX_ENTRY_BYTES) {
            val read = archive.read(buffer, 0, buffer.size)
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        if (out.size() >= MAX_ENTRY_BYTES) throw IOException("压缩包条目过大")
        return out.toByteArray()
    }
}
