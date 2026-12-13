package com.aicode.feature.agent.domain.tool

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 工具结果分页协议：列表类结果统一返回 total/offset/limit/hasMore/nextOffset，
 * 避免应用列表、镜像列表、脚本清单或产物日志一次撑满 Agent 上下文。
 */
object ToolPagination {
    const val DEFAULT_LIMIT = 50L
    const val MAX_LIMIT = 200L

    fun offset(args: Map<String, JsonElement>): Long =
        (args["offset"]?.jsonPrimitive?.longOrNull ?: 0L).coerceAtLeast(0L)

    fun limit(args: Map<String, JsonElement>): Long =
        (args["limit"]?.jsonPrimitive?.longOrNull ?: DEFAULT_LIMIT)
            .coerceIn(1L, MAX_LIMIT)

    fun pageMeta(total: Int, offset: Long, limit: Long): JsonObject {
        val safeOffset = offset.coerceAtMost(total.toLong())
        val hasMore = safeOffset + limit < total
        val nextOffset = if (hasMore) safeOffset + limit else null
        return JsonObject(
            mapOf(
                "total" to JsonPrimitive(total),
                "offset" to JsonPrimitive(safeOffset),
                "limit" to JsonPrimitive(limit),
                "hasMore" to JsonPrimitive(hasMore),
                "nextOffset" to JsonPrimitive(nextOffset)
            )
        )
    }

    fun <T> paginate(
        items: List<T>,
        args: Map<String, JsonElement>,
        line: (T) -> String
    ): Pair<String, JsonObject> {
        val offset = offset(args)
        val limit = limit(args)
        val page = items.drop(offset.toInt()).take(limit.toInt())
        return page.joinToString("\n") { line(it) } to pageMeta(items.size, offset, limit)
    }
}
