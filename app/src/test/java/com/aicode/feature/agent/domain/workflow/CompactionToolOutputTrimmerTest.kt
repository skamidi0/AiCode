package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.tool.ToolCall
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactionToolOutputTrimmerTest {
    @Test
    fun trimsLongOutputAndKeepsErrorsPathsExitCodeAndFinalTail() {
        val head = "HEAD_KEEP_MARKER\n".repeat(40)
        val middle = buildString {
            append("error: build failed while compiling module\n")
            append("exit code 127\n")
            append("path=/tmp/very/long/build/output.log\n")
            repeat(400) { append("noise line $it\n") }
        }
        val tail = "t".repeat(900) + "FINAL_CONCLUSION_KEEP"
        val raw = head + middle + tail

        val result = CompactionToolOutputTrimmer.trim(raw)

        assertTrue(result.truncated)
        assertTrue(result.omittedWindowChars > 0)
        assertTrue(result.omittedWindowRows > 0)
        assertTrue(result.retainedSignals >= 3)
        assertTrue(result.text.contains("HEAD_KEEP_MARKER"))
        assertTrue(result.text.contains("FINAL_CONCLUSION_KEEP"))
        assertTrue(result.text.contains("error: build failed"))
        assertTrue(result.text.contains("exit code 127"))
        assertTrue(result.text.contains("/tmp/very/long/build/output.log"))
        assertTrue(
            result.text.contains("truncated ${result.omittedWindowChars} chars/~${result.omittedWindowRows} rows")
        )
    }

    @Test
    fun extractsNestedJsonStatusExitCodeAndPath() {
        val raw = buildString {
            append("""{"status":"error","exitCode":7,"data":{"path":"/var/log/app.log","message":"boom"},""")
            append("padding\":\"${"a".repeat(3_000)}\",")
            append("\"conclusion\":\"FINAL_JSON_CONCLUSION\"}")
        }

        val result = CompactionToolOutputTrimmer.trim(raw)

        assertTrue(result.text.contains("status=error"))
        assertTrue(result.text.contains("exitCode=7"))
        assertTrue(result.text.contains("path=/var/log/app.log"))
        assertTrue(result.text.contains("FINAL_JSON_CONCLUSION"))
        assertTrue(result.text.contains("truncated"))
    }

    @Test
    fun olderBatchResultKeepsPairIdAndKeySignalsButDropsNoiseBody() {
        val raw = buildString {
            repeat(80) { append("OLD_SECRET_NOISE_$it\n") }
            append("exit code 2\n")
            append("path=/old/workspace/error.log\n")
            append("final failure summary")
        }

        val result = CompactionToolOutputTrimmer.trim(raw, compactOlderResult = true)

        assertTrue(result.truncated)
        assertTrue(result.text.contains("older tool result body omitted"))
        assertTrue(result.text.contains("exit code 2"))
        assertTrue(result.text.contains("/old/workspace/error.log"))
        assertTrue(result.text.contains("final failure summary"))
        assertFalse(result.text.contains("OLD_SECRET_NOISE_0"))
    }

    @Test
    fun unitsKeepRecentToolResultsAndPairHeadersForOlderResults() {
        val calls = (1..6).map { ToolCall("call-$it", "readFile", emptyMap()) }
        val messages = listOf(
            AgentMessage.AssistantMessage(id = "assistant", content = "", toolCalls = calls)
        ) + (1..6).map { index ->
            AgentMessage.ToolResultMessage(
                id = "call-$index",
                toolName = "readFile",
                result = "RECENT_OR_OLD_BODY_$index " + "x".repeat(1_400)
            )
        }

        val unit = CompactionText.units(messages).single()

        (1..6).forEach { index ->
            assertTrue(unit.contains("[tool-call id=call-$index name=readFile]"))
            assertTrue(unit.contains("[tool-result call=call-$index name=readFile]"))
        }
        assertTrue(unit.contains("older tool result body omitted"))
        assertTrue(unit.contains("RECENT_OR_OLD_BODY_4"))
        assertTrue(unit.contains("RECENT_OR_OLD_BODY_5"))
        assertTrue(unit.contains("RECENT_OR_OLD_BODY_6"))
    }

    @Test
    fun cursorExposesProcessedProgress() {
        val cursor = CompactionText.Cursor(listOf("a".repeat(100), "b".repeat(50)))

        val first = cursor.next(40)

        assertTrue(first.isNotEmpty())
        assertTrue(cursor.totalChars == 150L)
        assertTrue(cursor.processedChars in 1L..150L)
        assertTrue(cursor.processedUnits in 0..2)
    }
}
