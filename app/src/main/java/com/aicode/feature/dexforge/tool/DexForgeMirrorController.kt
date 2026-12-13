package com.aicode.feature.dexforge.tool

import com.aicode.feature.agent.domain.tool.ToolPagination
import com.aicode.feature.reverse.MirrorChannel
import com.aicode.feature.reverse.MirrorFilter
import com.aicode.feature.reverse.ReverseDownloadConfig
import com.aicode.feature.reverse.ReverseDownloadMode
import com.aicode.feature.reverse.ReverseDownloadSettingsRepository
import com.aicode.feature.reverse.ReverseToolsInstaller
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * DEXFORGE Control 的镜像线路 Handler：镜像列表、模式、选择、过滤、启停、回退、增删和测速。
 */
internal class DexForgeMirrorController(
    private val downloadSettings: ReverseDownloadSettingsRepository,
    private val mirrorTester: ReverseToolsInstaller
) {
    suspend fun handle(action: String, args: Map<String, JsonElement>): JsonObject = when (action) {
        "mirrors" -> mirrorPayload(args = args)
        "mirrormode" -> mirrorModePayload(args)
        "mirrorselect" -> mirrorSelectPayload(args)
        "mirrorfilter" -> mirrorFilterPayload(args)
        "mirrortoggle" -> mirrorTogglePayload(args)
        "mirrorfallback" -> mirrorFallbackPayload(args)
        "mirroradd" -> mirrorAddPayload(args)
        "mirrordelete" -> mirrorDeletePayload(args)
        "mirrortest" -> mirrorTestPayload(args)
        "mirrortestall" -> mirrorTestAllPayload()
        else -> throw DexForgeControlException("未知镜像线路动作：$action", "BAD_ARGS")
    }

    private fun mirrorPayload(
        config: ReverseDownloadConfig = downloadSettings.load(),
        args: Map<String, JsonElement> = emptyMap()
    ): JsonObject {
        val (text, pagination) = ToolPagination.paginate(config.mirrors, args) { mirror ->
            val selected = mirror.id == config.selectedMirrorId
            "${mirror.id} | ${mirror.name} | channel=${mirror.channel.name} | enabled=${mirror.enabled} | apiCapable=${mirror.apiCapable} | selected=$selected | speed=${mirror.speedLabel} | error=${mirror.lastTestError.orEmpty()}"
        }
        return JsonObject(
            mapOf(
                "mode" to JsonPrimitive(config.mode.name),
                "filter" to JsonPrimitive(config.filter.name),
                "selectedMirrorId" to JsonPrimitive(config.selectedMirrorId.orEmpty()),
                "fallbackToOfficial" to JsonPrimitive(config.fallbackToOfficial),
                "mirrors" to JsonPrimitive(text),
                "pagination" to pagination
            )
        )
    }

    private fun mirrorModePayload(args: Map<String, JsonElement>): JsonObject {
        val raw = args["value"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase().orEmpty()
        val mode = runCatching { ReverseDownloadMode.valueOf(raw) }.getOrNull()
            ?: throw DexForgeControlException("mode 必须是 OFFICIAL / MIRROR / AUTO", "BAD_ARGS")
        return mirrorPayload(downloadSettings.update { it.copy(mode = mode) })
    }

    private fun mirrorSelectPayload(args: Map<String, JsonElement>): JsonObject {
        val mirrorId = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val config = downloadSettings.load()
        if (config.mirrors.none { it.id == mirrorId }) throw DexForgeControlException("镜像不存在：$mirrorId", "BAD_ARGS")
        return mirrorPayload(
            downloadSettings.update {
                it.copy(mode = ReverseDownloadMode.MIRROR, selectedMirrorId = mirrorId)
            }
        )
    }

    private fun mirrorFilterPayload(args: Map<String, JsonElement>): JsonObject {
        val raw = args["value"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase().orEmpty()
        val filter = runCatching { MirrorFilter.valueOf(raw) }.getOrNull()
            ?: throw DexForgeControlException("filter 必须是 ALL / FAST / STABLE", "BAD_ARGS")
        return mirrorPayload(downloadSettings.update { it.copy(filter = filter) })
    }

    private fun mirrorTogglePayload(args: Map<String, JsonElement>): JsonObject {
        val mirrorId = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val enabled = (args["value"]?.jsonPrimitive?.contentOrNull?.trim() ?: "").toBool()
        val config = downloadSettings.load()
        if (config.mirrors.none { it.id == mirrorId }) throw DexForgeControlException("镜像不存在：$mirrorId", "BAD_ARGS")
        return mirrorPayload(
            downloadSettings.update { current ->
                current.copy(
                    mirrors = current.mirrors.map { mirror ->
                        if (mirror.id == mirrorId) mirror.copy(enabled = enabled) else mirror
                    }
                )
            }
        )
    }

    private fun mirrorFallbackPayload(args: Map<String, JsonElement>): JsonObject {
        val enabled = (args["value"]?.jsonPrimitive?.contentOrNull?.trim() ?: "").toBool()
        return mirrorPayload(downloadSettings.update { it.copy(fallbackToOfficial = enabled) })
    }

    private fun mirrorAddPayload(args: Map<String, JsonElement>): JsonObject {
        val name = args["name"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val template = args["urlTemplate"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: args["value"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val channelRaw = args["channel"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().uppercase()
        val channel = runCatching { MirrorChannel.valueOf(channelRaw) }.getOrDefault(MirrorChannel.FAST)
        val apiCapable = args["apiCapable"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.let { it.toBool() } ?: true
        if (name.isBlank()) throw DexForgeControlException("镜像名称不能为空", "BAD_ARGS")
        if (!template.startsWith("http://") && !template.startsWith("https://")) {
            throw DexForgeControlException("镜像地址必须以 http:// 或 https:// 开头", "BAD_ARGS")
        }
        val mirror = ReverseDownloadConfig.newMirror(name, template, channel).copy(apiCapable = apiCapable)
        return mirrorPayload(
            downloadSettings.update { old ->
                old.copy(
                    mirrors = old.mirrors + mirror,
                    selectedMirrorId = old.selectedMirrorId ?: mirror.id
                )
            }
        )
    }

    private fun mirrorDeletePayload(args: Map<String, JsonElement>): JsonObject {
        val mirrorId = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (downloadSettings.load().mirrors.none { it.id == mirrorId }) {
            throw DexForgeControlException("镜像不存在：$mirrorId", "BAD_ARGS")
        }
        return mirrorPayload(
            downloadSettings.update { old ->
                val next = old.mirrors.filterNot { it.id == mirrorId }
                old.copy(
                    mirrors = next,
                    selectedMirrorId = old.selectedMirrorId?.takeIf { selected -> next.any { it.id == selected } }
                        ?: next.firstOrNull()?.id
                )
            }
        )
    }

    private suspend fun mirrorTestPayload(args: Map<String, JsonElement>): JsonObject {
        val mirrorId = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val source = downloadSettings.load().mirrors.firstOrNull { it.id == mirrorId }
            ?: throw DexForgeControlException("镜像不存在：$mirrorId", "BAD_ARGS")
        val tested = mirrorTester.testMirrors(listOf(source)) { }.firstOrNull() ?: source
        val updated = downloadSettings.update { old ->
            old.copy(mirrors = old.mirrors.map { mirror -> if (mirror.id == mirrorId) tested else mirror })
        }
        return mirrorPayload(updated)
    }

    private suspend fun mirrorTestAllPayload(): JsonObject {
        val config = downloadSettings.load()
        val tested = mirrorTester.testMirrors(config.mirrors) { }
        val updated = downloadSettings.update { old -> old.copy(mirrors = tested) }
        return mirrorPayload(updated)
    }

    private fun String.toBool(): Boolean = trim().lowercase() in listOf("true", "1", "on", "yes")
}
