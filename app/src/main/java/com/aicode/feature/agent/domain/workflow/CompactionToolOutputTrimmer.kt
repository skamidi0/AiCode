package com.aicode.feature.agent.domain.workflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Deterministic, compaction-only projection for oversized tool results.
 *
 * The original Room message and the full tool result remain untouched. This is applied only when
 * building text sent to the summary model, so replay, tool pairing persistence, fork and the
 * message list retained by the workflow are not affected.
 */
internal data class CompactionToolOutputTrim(
    val text: String,
    val originalChars: Int,
    val omittedWindowChars: Int,
    val omittedWindowRows: Int,
    val retainedSignals: Int,
    val truncated: Boolean
)

internal object CompactionToolOutputTrimmer {
    const val MAX_CHARS = 2_000
    const val HEAD_CHARS = 650
    const val TAIL_CHARS = 850
    const val MAX_SIGNAL_LINES = 12
    const val MAX_SIGNAL_CHARS = 1_200
    const val MAX_SIGNAL_LINE_CHARS = 320
    const val OLD_RESULT_TAIL_CHARS = 500

    private val json = Json { ignoreUnknownKeys = true }

    private val exitCodeRegex = Regex(
        """(?i)(?:exit(?:\s+code|status)?|return\s+code|退出码)\s*[:=]?\s*(-?\d+)"""
    )
    private val pathRegex = Regex(
        """(?:^|[\s=:("'])([A-Za-z]:[\\/][^\s"',;<>|]+|/[^\s"',;<>|]+)"""
    )
    private val errorRegex = Regex(
        """(?i)(error|failed|failure|exception|panic|fatal|denied|timeout|timed out|""" +
            """not found|cannot|unable|拒绝|失败|错误|异常|超时|不存在)"""
    )
    private val jsonSignalKeys = setOf(
        "status", "success", "ok", "error", "message", "errorMessage", "stderr",
        "exitCode", "exit_code", "returnCode", "code", "path", "filePath", "outputPath",
        "summary", "conclusion", "result"
    )
    private val jsonFieldRegex = Regex(
        """(?i)"([A-Za-z_]+)"\s*:\s*("(?:[^"\\]|\\.)*"|-?\d+(?:\.\d+)?|true|false|null)"""
    )

    fun trim(raw: String, compactOlderResult: Boolean = false): CompactionToolOutputTrim {
        if (raw.isEmpty()) {
            return CompactionToolOutputTrim("", 0, 0, 0, 0, false)
        }
        if (!compactOlderResult && raw.length <= MAX_CHARS) {
            return CompactionToolOutputTrim(raw, raw.length, 0, 0, 0, false)
        }

        if (compactOlderResult) {
            return trimOlderResult(raw)
        }

        val head = raw.take(HEAD_CHARS)
        val tail = raw.takeLast(TAIL_CHARS)
        val middle = if (raw.length > HEAD_CHARS + TAIL_CHARS) {
            raw.substring(HEAD_CHARS, raw.length - TAIL_CHARS)
        } else {
            ""
        }
        val middleRows = middle.count { it == '\n' }
        val signals = extractSignals(raw, middle, head, tail)
        val signalBlock = if (signals.isEmpty()) {
            ""
        } else {
            buildString {
                append("[retained tool-result signals]\n")
                signals.forEach { append(it).append('\n') }
            }
        }
        val marker = buildString {
            append("…[truncated ")
            append(middle.length)
            append(" chars/~")
            append(middleRows)
            append(" rows in the middle window; retained error/path/exit-code/final-summary signals")
            if (signals.isNotEmpty()) append(" below")
            append("]…")
        }
        val text = buildString {
            append(head)
            if (middle.isNotEmpty()) {
                append("\n").append(marker).append('\n')
            }
            if (signalBlock.isNotEmpty()) append(signalBlock)
            append(tail)
        }
        return CompactionToolOutputTrim(
            text = text,
            originalChars = raw.length,
            omittedWindowChars = middle.length,
            omittedWindowRows = middleRows,
            retainedSignals = signals.size,
            truncated = middle.isNotEmpty()
        )
    }

    private fun trimOlderResult(raw: String): CompactionToolOutputTrim {
        val signals = extractSignals(raw, raw, "", "")
        val signalBlock = if (signals.isEmpty()) {
            ""
        } else {
            signals.joinToString("\n") + "\n"
        }
        val finalTail = raw.takeLast(OLD_RESULT_TAIL_CHARS)
        val marker = "…[older tool result body omitted for compaction: ${raw.length} chars/~" +
            "${raw.count { it == '\n' } + 1} rows; original result remains persisted; " +
            "retained key signals/final tail below]…"
        val text = "$marker\n$signalBlock$finalTail"
        return CompactionToolOutputTrim(
            text = text,
            originalChars = raw.length,
            omittedWindowChars = raw.length,
            omittedWindowRows = raw.count { it == '\n' } + 1,
            retainedSignals = signals.size,
            truncated = true
        )
    }

    private fun extractSignals(
        raw: String,
        middle: String,
        head: String,
        tail: String
    ): List<String> {
        val signals = LinkedHashSet<String>()

        collectJsonSignals(raw).forEach(signals::add)

        middle.lineSequence().forEach { line ->
            val trimmedLine = line.trim()
            if (trimmedLine.isEmpty()) return@forEach
            val source = when {
                trimmedLine.length <= MAX_SIGNAL_LINE_CHARS -> trimmedLine
                errorRegex.containsMatchIn(trimmedLine) ->
                    "...${trimmedLine.takeLast(MAX_SIGNAL_LINE_CHARS - 3)}"
                else -> trimmedLine.take(MAX_SIGNAL_LINE_CHARS)
            }
            val isSignal = exitCodeRegex.containsMatchIn(trimmedLine) ||
                pathRegex.containsMatchIn(trimmedLine) ||
                errorRegex.containsMatchIn(trimmedLine)
            if (isSignal && !head.contains(source) && !tail.contains(source)) {
                signals.add(source)
            }

            if (signals.size >= MAX_SIGNAL_LINES) return@forEach
        }

        // Paths and exit codes can occur inside a very long JSON line that is not itself selected.
        if (signals.size < MAX_SIGNAL_LINES) {
            exitCodeRegex.findAll(middle).take(3).forEach { match ->
                val value = match.value.take(MAX_SIGNAL_LINE_CHARS)
                if (!head.contains(value) && !tail.contains(value)) signals.add(value)
            }
        }
        if (signals.size < MAX_SIGNAL_LINES) {
            pathRegex.findAll(middle).take(6).forEach { match ->
                val value = "path=${match.groupValues[1].take(MAX_SIGNAL_LINE_CHARS)}"
                if (!head.contains(value) && !tail.contains(value)) signals.add(value)
            }
        }

        var usedChars = 0
        return signals.take(MAX_SIGNAL_LINES).takeWhile { signal ->
            usedChars += signal.length + 1
            usedChars <= MAX_SIGNAL_CHARS
        }.toList()
    }

    private fun collectJsonSignals(raw: String): List<String> {
        val result = LinkedHashSet<String>()
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

        if (root != null) {
            fun visit(obj: JsonObject, depth: Int) {
                if (depth > 3 || result.size >= MAX_SIGNAL_LINES) return
                for ((key, element) in obj) {
                    if (key in jsonSignalKeys && element is JsonPrimitive) {
                        result.add(formatJsonSignal(key, element.content))
                    }
                    if (element is JsonObject) visit(element, depth + 1)
                }
            }
            visit(root, 0)
        }

        // Malformed JSON, long single-line payloads, and fields inside arrays are still useful.
        // This regex is a bounded fallback and also normalizes fields retained in head/tail.
        if (result.size < MAX_SIGNAL_LINES) {
            jsonFieldRegex.findAll(raw).take(MAX_SIGNAL_LINES).forEach { match ->
                val key = match.groupValues[1]
                if (key in jsonSignalKeys) {
                    val value = match.groupValues[2].removeSurrounding("\"")
                        .replace("\\\"", "\"")
                        .replace("\\\\", "\\")
                        .take(MAX_SIGNAL_LINE_CHARS)
                    result.add(formatJsonSignal(key, value))
                }
            }
        }

        return result.take(MAX_SIGNAL_LINES).toList()
    }

    private fun formatJsonSignal(key: String, value: String): String {
        return "$key=${value.take(MAX_SIGNAL_LINE_CHARS)}"
    }
}
