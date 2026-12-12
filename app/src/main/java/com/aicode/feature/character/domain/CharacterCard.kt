package com.aicode.feature.character.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 一张角色卡。
 *
 * 字段命名对齐酒馆（SillyTavern）v2 角色卡的 `data` 段（description/personality/scenario/
 * first_mes/mes_example/creator_notes），因此导入导出可以无损往返；额外记录了本应用自己的
 * 绑定关系（模型、记忆空间），以及头像 URI。
 */
@Serializable
data class CharacterCard(
    val id: String,
    val name: String,
    val description: String = "",
    val personality: String = "",
    val scenario: String = "",
    val firstMessage: String = "",
    val exampleDialogue: String = "",
    val creatorNotes: String = "",
    val avatarUri: String? = null,
    /** 绑定的模型 provider / 模型名；null 表示跟随会话默认。 */
    val providerId: String? = null,
    val model: String? = null,
    /** 绑定的记忆空间名；null 表示不绑定。 */
    val memorySpace: String? = null,
    /**
     * 身份正文（.md / .txt 角色卡）：整段原样注入系统提示词最前，优先于 description/personality 拼装。
     * 对齐 AiVerse 的「身份 Prompt」概念。
     */
    val identityPrompt: String = "",
    /** 标签，逗号分隔存储，展示时拆分。 */
    val tags: String = "",
    /** 压缩包导入后保留的角色包目录名（位于 character_packages 下）。 */
    val packageDir: String? = null,
    /** 角色包内随包资产的相对路径列表。 */
    val archiveAssets: List<String> = emptyList(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L
) {
    companion object {
        const val MAX_NAME_LENGTH = 40
        const val MAX_FIELD_LENGTH = 4_000

        /** 空名、字面量 null/NULL 统一兜底，避免导出文件名变成 NULL.zip。 */
        fun normalizeName(raw: String?): String {
            val value = raw?.trim().orEmpty()
            val normalized = if (value.isBlank() || value.equals("null", ignoreCase = true)) "未命名角色" else value
            return normalized.take(MAX_NAME_LENGTH)
        }

        /** 正文字段里的字面量 null/NULL 清空，避免列表副标题显示成 NULL。 */
        fun normalizeText(raw: String?): String {
            val value = raw?.trim().orEmpty()
            return if (value.equals("null", ignoreCase = true)) "" else value
        }
    }
}

/**
 * 角色卡与酒馆格式的互转：
 * - JSON：兼容 v2（`{"spec":"chara_card_v2","data":{...}}`）与 v1（顶层直接放字段）；
 * - PNG：酒馆把角色卡 base64 写进 `tEXt`/`iTXt` 的 `chara` 关键字，这里做提取。
 */
object CharacterCardCodec {

    private val JSON = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    /** 从文本解析（JSON 或裸 JSON 片段）。失败返回 null。 */
    fun parseJson(text: String): CharacterCard? {
        val root = runCatching { JSON.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
        val data = (root["data"] as? JsonObject) ?: root
        // 字段别名：v2 用 name/description/personality/scenario/first_mes/mes_example，
        // 老 v1 与部分第三方导出用 char_name/char_persona/world_scenario/char_greeting 等，都要认。
        val name = data.firstStr("name", "char_name", "nickname")?.trim().orEmpty()
        if (name.isBlank()) return null
        val identityPrompt = data.firstStr(
            "identityPrompt", "identity_prompt",
            "system_prompt", "systemPrompt",
            "post_history_instructions", "postHistoryInstructions"
        )?.trim().orEmpty().take(MAX_IDENTITY_LENGTH)
        val avatar = data.firstStr("avatar", "avatarUri", "avatar_url")?.takeIf { it.startsWith("data:") }
        return CharacterCard(
            id = newId(),
            name = name.take(CharacterCard.MAX_NAME_LENGTH),
            description = data.firstStr("description", "char_persona", "description_text").orEmpty(),
            personality = data.firstStr("personality", "char_personality").orEmpty(),
            scenario = data.firstStr("scenario", "world_scenario").orEmpty(),
            firstMessage = data.firstStr("first_mes", "char_greeting", "first_message").orEmpty(),
            exampleDialogue = data.firstStr("mes_example", "example_dialogue", "examples").orEmpty(),
            creatorNotes = data.firstStr("creator_notes", "creatorcomment").orEmpty(),
            avatarUri = avatar,
            identityPrompt = identityPrompt,
            tags = data.parseTags(),
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis()
        )
    }

    /** 导出为酒馆 v2 JSON 文本。 */
    fun toJson(card: CharacterCard): String = buildJsonObject {
        put("spec", "chara_card_v2")
        put("spec_version", "2.0")
        putJsonObject("data") {
            put("name", card.name)
            put("description", card.description)
            put("personality", card.personality)
            put("scenario", card.scenario)
            put("first_mes", card.firstMessage)
            put("mes_example", card.exampleDialogue)
            put("creator_notes", card.creatorNotes)
            if (card.identityPrompt.isNotBlank()) put("identityPrompt", card.identityPrompt)
            if (card.tags.isNotBlank()) put("tags", card.tags)
            if (!card.avatarUri.isNullOrBlank() && card.avatarUri.startsWith("data:")) {
                put("avatar", card.avatarUri)
            }
        }
    }.let { JSON.encodeToString(JsonObject.serializer(), it) }

    /** 从 PNG 字节里提取 `chara`（酒馆角色卡）字段并解析。 */
    fun parsePng(bytes: ByteArray): CharacterCard? {
        val payload = extractTextChunks(bytes)["chara"] ?: return null
        val json = runCatching {
            String(java.util.Base64.getDecoder().decode(payload.trim()), Charsets.UTF_8)
        }.getOrNull() ?: payload
        return parseJson(json)
    }

    fun isPng(bytes: ByteArray): Boolean =
        bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte()

    /**
     * 解析 PNG 的 tEXt / zTXt / iTXt 块，返回 keyword -> 文本。
     * 只做流式扫描，不需要完整解码图片；块损坏时立即停止并返回已读到的部分。
     */
    private fun extractTextChunks(bytes: ByteArray): Map<String, String> {
        val out = mutableMapOf<String, String>()
        var pos = 8 // 跳过 PNG 签名
        while (pos + 8 <= bytes.size) {
            val length = readInt(bytes, pos)
            val type = String(bytes, pos + 4, 4, Charsets.US_ASCII)
            val dataStart = pos + 8
            val dataEnd = dataStart + length
            if (length < 0 || dataEnd > bytes.size) break

            when (type) {
                "tEXt" -> {
                    val chunk = bytes.copyOfRange(dataStart, dataEnd)
                    val sep = chunk.indexOf(0)
                    if (sep > 0) {
                        val keyword = String(chunk, 0, sep, Charsets.ISO_8859_1)
                        out[keyword] = String(chunk, sep + 1, chunk.size - sep - 1, Charsets.ISO_8859_1)
                    }
                }
                "zTXt" -> {
                    // keyword\0 compressionMethod(1) + zlib 压缩文本；标准角色卡若使用压缩文本块也需兼容。
                    val chunk = bytes.copyOfRange(dataStart, dataEnd)
                    val sep = chunk.indexOf(0)
                    if (sep > 0 && chunk.size > sep + 2) {
                        val keyword = String(chunk, 0, sep, Charsets.ISO_8859_1)
                        val compressed = chunk.copyOfRange(sep + 2, chunk.size)
                        out[keyword] = runCatching {
                            java.util.zip.InflaterInputStream(compressed.inputStream()).readBytes().toString(Charsets.UTF_8)
                        }.getOrElse { "" }
                    }
                }
                "iTXt" -> {
                    // keyword\0 compFlag compMethod languageTag\0 translatedKeyword\0 text
                    val chunk = bytes.copyOfRange(dataStart, dataEnd)
                    val kEnd = chunk.indexOf(0)
                    if (kEnd > 0) {
                        val keyword = String(chunk, 0, kEnd, Charsets.ISO_8859_1)
                        var p = kEnd + 1
                        val compressed = p < chunk.size && chunk[p].toInt() == 1
                        p += 2 // compFlag + compMethod
                        val langEnd = indexOfZero(chunk, p)
                        if (langEnd > 0) {
                            val transEnd = indexOfZero(chunk, langEnd + 1)
                            if (transEnd > 0) {
                                val text = chunk.copyOfRange(transEnd + 1, chunk.size)
                                out[keyword] = if (compressed) {
                                    runCatching {
                                        java.util.zip.InflaterInputStream(text.inputStream()).readBytes()
                                            .toString(Charsets.UTF_8)
                                    }.getOrElse { "" }
                                } else {
                                    String(text, Charsets.UTF_8)
                                }
                            }
                        }
                    }
                }
            }
            pos = dataEnd + 4 // 跳过 CRC
            if (type == "IEND") break
        }
        return out
    }

    /** 从 [from] 起找第一个 0 字节；找不到返回 -1。 */
    private fun indexOfZero(bytes: ByteArray, from: Int): Int {
        var i = from
        while (i < bytes.size) {
            if (bytes[i].toInt() == 0) return i
            i++
        }
        return -1
    }

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** 依次尝试多个键，返回第一个非空字符串。 */
    private fun JsonObject.firstStr(vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key -> str(key)?.takeIf { it.isNotBlank() } }

    /** tags 兼容逗号/顿号分隔字符串与字符串数组；归一化为逗号分隔字符串，空则空串。 */
    private fun JsonObject.parseTags(): String {
        val el = this["tags"] ?: return ""
        return when (el) {
            is JsonArray -> el.mapNotNull { item ->
                (item as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            }.filter { it.isNotEmpty() }.joinToString(",")
            is JsonPrimitive -> el.content.split(',', '，', '、')
                .map { it.trim().trim('"', '\'') }
                .filter { it.isNotEmpty() }
                .joinToString(",")
            else -> ""
        }
    }

    /** 身份正文上限：比常规字段宽松，长设定文档也能整份塞进来。 */
    const val MAX_IDENTITY_LENGTH = 32_000

    /**
     * 解析 .md / .txt 角色卡（AiVerse 风格）。
     *
     * 支持两种写法：
     * 1. 纯正文：整份文件就是身份 Prompt，首个 `# 标题` 作为角色名，否则用文件名；
     * 2. 带头部：`name: xxx` / `description: xxx` / `tags: a,b`，可用 `---` 包裹（front-matter）。
     */
    fun parseMarkdown(text: String, fallbackName: String): CharacterCard? {
        val raw = text.replace("\r\n", "\n").trim()
        if (raw.isBlank()) return null

        var name: String? = null
        var description = ""
        var tags = ""
        var body = raw
        val lines = raw.lines()

        fun applyHead(key: String, value: String) {
            val v = value.trim().trim('"', '\'')
            when (key) {
                "name", "名称" -> name = v
                "description", "简介" -> description = v
                "tags", "标签" -> tags = v
            }
        }

        if (lines.firstOrNull()?.trim() == "---") {
            val end = lines.drop(1).indexOfFirst { it.trim() == "---" }
            if (end >= 0) {
                lines.subList(1, end + 1).forEach { line ->
                    val idx = line.indexOf(':')
                    if (idx > 0) applyHead(line.substring(0, idx).trim().lowercase(), line.substring(idx + 1))
                }
                body = lines.drop(end + 2).joinToString("\n").trim()
            }
        } else {
            val headRegex = Regex("^(name|description|tags|名称|简介|标签)\\s*[:：]\\s*(.+)$")
            var cut = 0
            for (line in lines) {
                val t = line.trim()
                if (t.isEmpty()) { cut++; continue }
                val m = headRegex.find(t) ?: break
                applyHead(m.groupValues[1].lowercase(), m.groupValues[2])
                cut++
            }
            if (cut > 0) body = lines.drop(cut).joinToString("\n").trim()
        }

        if (name.isNullOrBlank()) {
            val heading = Regex("^#{1,2}\\s+(.+)$", RegexOption.MULTILINE).find(body)
            if (heading != null && heading.range.first == 0) {
                name = heading.groupValues[1].trim()
                body = body.removeRange(heading.range).trim()
            }
        }

        // 正文被头部/标题裁空时，回退整份文件，避免导入后一片空白。
        val finalBody = body.ifBlank { raw }
        val finalName = CharacterCard.normalizeName(name?.takeIf { it.isNotBlank() } ?: fallbackName)
        val now = System.currentTimeMillis()
        return CharacterCard(
            id = newId(),
            name = finalName,
            description = description.take(CharacterCard.MAX_FIELD_LENGTH),
            identityPrompt = finalBody.take(MAX_IDENTITY_LENGTH),
            tags = tags.take(200),
            createdAt = now,
            updatedAt = now
        )
    }

    fun newId(): String = "card_" + java.util.UUID.randomUUID().toString().take(8)
}
