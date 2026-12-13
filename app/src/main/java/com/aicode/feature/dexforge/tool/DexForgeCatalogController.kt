package com.aicode.feature.dexforge.tool

import android.content.Context
import com.aicode.feature.agent.domain.tool.ToolPagination
import com.aicode.feature.dexforge.domain.DexForgeCatalog
import com.aicode.feature.dexforge.domain.DexForgeEngine
import com.aicode.feature.dexforge.domain.DexForgeFridaEngine
import com.aicode.feature.dexforge.domain.DexForgeUpstreamChecker
import com.aicode.feature.unpack.UnpackEngine
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * DEXFORGE Control 的目录与脚本 Handler：引擎列表、壳库目录、Frida 脚本内容/导出和上游版本检查。
 */
internal class DexForgeCatalogController(
    private val context: Context
) {
    suspend fun handle(action: String, args: Map<String, JsonElement>): JsonObject = when (action) {
        "engines" -> enginesPayload()
        "catalog" -> catalogPayload()
        "scripts" -> scriptsPayload(args)
        "scriptcontent" -> scriptContentPayload(args)
        "exportscript" -> exportScriptPayload(args)
        "upstream" -> upstreamPayload()
        else -> throw DexForgeControlException("未知目录动作：$action", "BAD_ARGS")
    }

    private fun enginesPayload(): JsonObject = JsonObject(
        mapOf(
            "engines" to JsonPrimitive(
                DexForgeEngine.entries.joinToString("\n") { engine ->
                    "${engine.id} | ${engine.label} | root=${engine.rootRequired} | launch=${engine.needsLaunch} | ${engine.description}"
                }
            )
        )
    )

    private fun catalogPayload(): JsonObject = JsonObject(
        mapOf(
            "packers" to JsonPrimitive(
                DexForgeCatalog.packers.joinToString("\n") { entry ->
                    buildString {
                        append("${entry.id} | ${entry.vendor} | alias=${entry.alias}")
                        append(" | difficulty=${entry.difficulty} | enterprise=${entry.enterprise}")
                        append(" | engine=${entry.engineId} | script=${entry.script} | waitBonusSec=${entry.waitBonusSec}")
                        append(" | chain=${entry.chain.joinToString("→")}")
                        append(" | protections=${entry.protections.joinToString(",")}")
                        append(" | dexLocation=${entry.dexLocation}")
                        append(" | evidence=${entry.evidence.joinToString(",")}")
                        append(" | note=${entry.note}")
                    }
                }
            )
        )
    )

    private fun scriptsPayload(args: Map<String, JsonElement>): JsonObject {
        val (text, pagination) = ToolPagination.paginate(DexForgeCatalog.scripts, args) { script ->
            "${script.name} | ${script.title} | ${script.tag} | ${script.summary}"
        }
        return JsonObject(mapOf("scripts" to JsonPrimitive(text), "pagination" to pagination))
    }

    private fun scriptContentPayload(args: Map<String, JsonElement>): JsonObject {
        val name = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (name !in DexForgeFridaEngine.SCRIPT_NAMES) throw DexForgeControlException("未知 Frida 脚本：$name", "BAD_ARGS")
        val entry = DexForgeCatalog.scripts.firstOrNull { it.name == name }
        val content = context.assets.open("dexforge/scripts/$name").bufferedReader().use { it.readText() }
        return JsonObject(
            mapOf(
                "name" to JsonPrimitive(name),
                "title" to JsonPrimitive(entry?.title.orEmpty()),
                "tag" to JsonPrimitive(entry?.tag.orEmpty()),
                "summary" to JsonPrimitive(entry?.summary.orEmpty()),
                "content" to JsonPrimitive(content)
            )
        )
    }

    private suspend fun exportScriptPayload(args: Map<String, JsonElement>): JsonObject {
        val name = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (name !in DexForgeFridaEngine.SCRIPT_NAMES) throw DexForgeControlException("未知 Frida 脚本：$name", "BAD_ARGS")
        val scriptDir = File(context.filesDir, "dexforge/scripts")
        scriptDir.mkdirs()
        val target = File(scriptDir, name)
        context.assets.open("dexforge/scripts/$name").use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        val exported = UnpackEngine.exportToExternal(context, scriptDir, "dexforge-scripts")
        return JsonObject(
            mapOf(
                "name" to JsonPrimitive(name),
                "localPath" to JsonPrimitive(target.absolutePath),
                "externalPath" to JsonPrimitive(exported?.let { File(it, name).absolutePath }.orEmpty())
            )
        )
    }

    private suspend fun upstreamPayload(): JsonObject {
        val result = DexForgeUpstreamChecker.check()
        return JsonObject(
            mapOf(
                "checked" to JsonPrimitive(result.checked),
                "hasUpdate" to JsonPrimitive(result.hasUpdate),
                "latestCommit" to JsonPrimitive(result.latestCommit),
                "localCommit" to JsonPrimitive(result.localCommit),
                "commitChanged" to JsonPrimitive(result.commitChanged),
                "commitMessage" to JsonPrimitive(result.commitMessage),
                "commitAuthor" to JsonPrimitive(result.commitAuthor),
                "commitDate" to JsonPrimitive(result.commitDate),
                "commitUrl" to JsonPrimitive(result.commitUrl),
                "repoUrl" to JsonPrimitive(result.repoUrl),
                "message" to JsonPrimitive(result.message),
                "changedCoreFiles" to JsonPrimitive(result.changedCoreFiles.joinToString("\n") { "${it.path} ${it.note}" }),
                "changedScripts" to JsonPrimitive(result.changedScripts.joinToString("\n") { "${it.path} ${it.note}" })
            )
        )
    }
}
