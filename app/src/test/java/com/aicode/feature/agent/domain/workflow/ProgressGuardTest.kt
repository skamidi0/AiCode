package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.tool.ToolCall
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审计 §4-5：无进展空转守卫纯函数回归。直接构造消息列表与 ToolCall 列表，
 * 断言结果指纹、动作签名、streak 递增 / 清零与阈值判定；无 Android / Room 依赖。
 */
class ProgressGuardTest {

    private fun toolCall(id: String, name: String, arg: String = "x"): ToolCall =
        ToolCall(id = id, name = name, arguments = JsonObject(mapOf("path" to JsonPrimitive(arg))))

    private fun result(id: String, toolName: String, result: String): AgentMessage.ToolResultMessage =
        AgentMessage.ToolResultMessage(id = id, toolName = toolName, result = result)

    @Test
    fun fingerprintIsDeterministicAndChangesWithResult() {
        val messages = listOf(result("r1", "readFile", "content-a"))
        val first = ProgressGuard.factFingerprint(messages)
        val same = ProgressGuard.factFingerprint(messages)
        assertEquals(first, same)

        val changed = listOf(result("r1", "readFile", "content-b"))
        assertNotEquals(first, ProgressGuard.factFingerprint(changed))
    }

    @Test
    fun signatureIsOrderIndependentAndChangesWithNameOrArgs() {
        val a = listOf(toolCall("c1", "readFile", "/a"), toolCall("c2", "writeFile", "/b"))
        val b = listOf(toolCall("c2", "writeFile", "/b"), toolCall("c1", "readFile", "/a"))
        assertEquals(ProgressGuard.actionSignature(a), ProgressGuard.actionSignature(b))

        assertNotEquals(
            ProgressGuard.actionSignature(a),
            ProgressGuard.actionSignature(listOf(toolCall("c1", "readFile", "/other")))
        )
        assertNotEquals(
            ProgressGuard.actionSignature(a),
            ProgressGuard.actionSignature(listOf(toolCall("c1", "writeFile", "/a")))
        )
    }

    @Test
    fun streakResetsOnProgressAndIncrementsWhenIdentical() {
        // 第一轮：无历史指纹 / 签名，视为产生进展，streak 清零。
        val first = ProgressGuard.evaluateProgress(
            previousMessages = emptyList(),
            currentMessages = listOf(result("r1", "readFile", "result-1")),
            toolCalls = listOf(toolCall("c1", "readFile", "/a")),
            previousFactFingerprint = null,
            previousActionSignature = null,
            previousStreak = 0
        )
        assertEquals(0, first.noProgressStreak)
        assertTrue(first.factFingerprint != null)
        assertTrue(first.actionSignature != null)

        // 重复相同结果与动作：无新事实 / 动作，streak 递增。
        val second = ProgressGuard.evaluateProgress(
            previousMessages = listOf(result("r1", "readFile", "result-1")),
            currentMessages = listOf(result("r1", "readFile", "result-1")),
            toolCalls = listOf(toolCall("c1", "readFile", "/a")),
            previousFactFingerprint = first.factFingerprint,
            previousActionSignature = first.actionSignature,
            previousStreak = first.noProgressStreak
        )
        assertEquals(1, second.noProgressStreak)

        // 出现新结果：streak 清零。
        val third = ProgressGuard.evaluateProgress(
            previousMessages = listOf(result("r1", "readFile", "result-1")),
            currentMessages = listOf(result("r2", "readFile", "result-2")),
            toolCalls = listOf(toolCall("c1", "readFile", "/a")),
            previousFactFingerprint = second.factFingerprint,
            previousActionSignature = second.actionSignature,
            previousStreak = second.noProgressStreak
        )
        assertEquals(0, third.noProgressStreak)
    }

    @Test
    fun appendedIdenticalToolResultDoesNotResetFactProgress() {
        val firstResult = result("r1", "readFile", "same-error")
        val first = ProgressGuard.evaluateProgress(
            previousMessages = emptyList(),
            currentMessages = listOf(firstResult),
            toolCalls = listOf(toolCall("c1", "readFile", "/a")),
            previousFactFingerprint = null,
            previousActionSignature = null,
            previousStreak = 0
        )

        // 下一轮把内容完全相同的工具观察作为新消息追加；条数增加不等于产生了新事实。
        val appendedDuplicate = ProgressGuard.evaluateProgress(
            previousMessages = listOf(firstResult),
            currentMessages = listOf(firstResult, result("r2", "readFile", "same-error")),
            toolCalls = listOf(toolCall("c1", "readFile", "/a")),
            previousFactFingerprint = first.factFingerprint,
            previousActionSignature = first.actionSignature,
            previousStreak = first.noProgressStreak
        )

        assertEquals(1, appendedDuplicate.noProgressStreak)
        assertEquals(first.factFingerprint, appendedDuplicate.factFingerprint)
    }

    @Test
    fun noProgressFinishedTriggersOnlyAtThreshold() {
        // 生产条件为 streak >= MAX_NO_PROGRESS_TURNS(3)；低于阈值不终止。
        assertFalse(ProgressGuard.noProgressFinished(2, 3))
        assertTrue(ProgressGuard.noProgressFinished(3, 3))
        assertTrue(ProgressGuard.noProgressFinished(4, 3))
    }
}
