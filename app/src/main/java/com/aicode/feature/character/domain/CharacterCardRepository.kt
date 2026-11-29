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
import java.io.File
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
        private const val TAG = "CharacterCardRepository"
        private val JSON = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    }

    private val dir: File
        get() = File(context.filesDir, "characters").apply { mkdirs() }

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    fun listAll(): List<CharacterCard> = runCatching {
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.mapNotNull { file ->
                runCatching { JSON.decodeFromString(CharacterCard.serializer(), file.readText()) }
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
        if (ok) _revision.value++
        ok
    }.getOrDefault(false)

    /** 从用户选中的文件导入一张卡；失败返回错误文案。 */
    /** 导入结果：成功时带卡片，失败时带可直接展示的错误文案。 */
    data class ImportOutcome(val card: CharacterCard? = null, val error: String? = null)

    fun importFromUri(uri: Uri): ImportOutcome {
        val bytes = runCatching {
            PickedUriReader.openInput(context, uri)?.use { it.readBytes() }
        }.getOrNull() ?: return ImportOutcome(error = "无法读取所选文件")

        val text = bytes.toString(Charsets.UTF_8)
        val card = if (CharacterCardCodec.isPng(bytes)) {
            CharacterCardCodec.parsePng(bytes)
        } else {
            // 先按酒馆 JSON 试；失败再按 .md / .txt 身份卡解析（AiVerse 风格）。
            CharacterCardCodec.parseJson(text)
                ?: CharacterCardCodec.parseMarkdown(text, displayNameOf(uri) ?: "未命名角色")
        } ?: return ImportOutcome(error = "不是有效的角色卡（支持酒馆 JSON / 带 chara 段的 PNG / .md / .txt）")

        val existing = listAll().firstOrNull { it.name.equals(card.name, ignoreCase = true) }
        val finalCard = if (existing != null) card.copy(id = existing.id) else card
        return if (save(finalCard)) ImportOutcome(card = finalCard) else ImportOutcome(error = "保存角色卡失败")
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
        val dir = File(context.filesDir, "character_avatars").apply { mkdirs() }
        val target = File(dir, "$cardId.img")
        com.aicode.core.util.PickedUriReader.openInput(context, uri)?.use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        } ?: return null
        if (target.length() == 0L) { target.delete(); null } else target.absolutePath
    }.getOrNull()

    /** 删除角色时一并清掉头像副本。 */
    fun deleteAvatar(cardId: String) {
        runCatching { File(context.filesDir, "character_avatars/$cardId.img").delete() }
    }

    /** 导出为酒馆 v2 JSON 文件（放 cache 供分享），返回文件。 */
    fun exportToFile(card: CharacterCard): File? = runCatching {
        val exports = File(context.cacheDir, "character_exports").apply { mkdirs() }
        val safeName = card.name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        File(exports, "$safeName.json").apply {
            writeText(CharacterCardCodec.toJson(card))
        }
    }.getOrNull()
}
