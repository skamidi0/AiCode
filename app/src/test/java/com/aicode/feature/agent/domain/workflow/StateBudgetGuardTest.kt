package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.AgentMessage.AssistantMessage
import com.aicode.feature.agent.domain.model.AgentMessage.ToolResultMessage
import com.aicode.feature.agent.domain.model.AgentMessage.UserMessage
import com.aicode.feature.agent.domain.model.id
import com.aicode.feature.agent.domain.tool.ToolCall
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 状态字符预算本地裁剪器的纯 JVM 回归测试。
 *
 * 不依赖 Android/Room/网络；覆盖：口径修正（modelResult vs result、不双算）、
 * 旧工具结果/思考裁剪、当前轮与工具配对保留、Anthropic 签名保留、
 * 无可用压缩载荷/备份失败的硬上限、幂等与备份可恢复。
 */
class StateBudgetGuardTest {

    private val sink = StateBudgetGuard.InMemoryBudgetBackupSink()

    private fun toolResult(id: String, result: String, modelResult: String? = null) =
        ToolResultMessage(
            id = "msg_$id",
            messageId = "msg_$id",
            toolName = "shell",
            result = result,
            modelResult = modelResult
        )

    private fun assistant(id: String, content: String = "ok", reasoning: String = "", withCall: Boolean = false) =
        AssistantMessage(
            id = "msg_$id",
            content = content,
            reasoning = reasoning,
            toolCalls = if (withCall) {
                listOf(ToolCall(id = "call_$id", name = "shell", arguments = mapOf("cmd" to JsonPrimitive("ls"))))
            } else {
                emptyList()
            },
            signature = "sig_$id",
            thinkingBlocksJson = "{\"type\":\"thinking\"}"
        )

    @Test
    fun metrics_prefersModelResult_andNeverDoubleCounts() {
        val full = "x".repeat(10_000)
        val slim = "y".repeat(100)
        val messages = listOf(toolResult("1", full, slim))

        val m = StateBudgetGuard.metrics(messages)

        // 喂模型口径用 modelResult；持久化/UI 口径用全量 result。
        assertEquals(100, m.modelFacingChars)
        assertEquals(10_000, m.persistedChars)
        // 两个口径独立，不能相加（否则同一工具结果被双算）。
        assertTrue(m.persistedChars > m.modelFacingChars)
    }

    @Test
    fun metrics_countsAnthropicSignatureAndThinkingBlocks() {
        val call = ToolCall(id = "c1", name = "shell", arguments = mapOf("cmd" to JsonPrimitive("ls")))
        val messages = listOf(assistant("a", content = "c", reasoning = "r").copy(toolCalls = listOf(call)))
        val m = StateBudgetGuard.metrics(messages)
        val expected = "c".length + "r".length + "sig_a".length +
            "{\"type\":\"thinking\"}".length +
            call.name.length + call.arguments.toString().length
        assertEquals(expected, m.modelFacingChars)
    }

    @Test
    fun trim_oldToolResultsAndReasoning_keepsCurrentTurnAndPairing() {
        // 3 个旧工具单元（位于最后一条用户消息之前），每个都很大。
        val messages = mutableListOf<AgentMessage>()
        repeat(3) { i ->
            messages += assistant("old_a$i", reasoning = "think".repeat(2000))
            messages += toolResult("old_t$i", "OUT".repeat(3000))
        }
        // 当前轮：最新用户指令 + 带工具调用的 Assistant + 其工具结果，必须原样保留。
        messages += UserMessage(id = "user_now", content = "最新指令：修复预算超限")
        messages += assistant("now_a", content = "正在处理", withCall = true)
        messages += toolResult("now_t", "当前轮关键结果，必须保留".repeat(5))

        val before = StateBudgetGuard.metrics(messages).modelFacingChars
        assertTrue(before > 2_000)

        // 裁剪前约 57k 字符；小窗口（200/200、100/100）裁剪后约 3k，故软上限取 5k。
        val outcome = StateBudgetGuard.trimForBudget(
            messages,
            sink,
            softCeiling = 5_000,
            protectedFrom = StateBudgetGuard.computeProtectedFrom(messages),
            toolKeepHead = 200,
            toolKeepTail = 200,
            reasoningKeepHead = 100,
            reasoningKeepTail = 100
        )

        val compacted = outcome as StateBudgetGuard.BudgetTrimResult.Compacted
        assertTrue("裁剪后应回到软上限内: ${compacted.afterModelChars}", compacted.afterModelChars <= 5_000)
        assertTrue("应归档旧条目", compacted.archived.isNotEmpty())

        // 消息数量/顺序/id 不变，工具调用与结果配对不被破坏。
        assertEquals(messages.size, compacted.messages.size)
        assertEquals(messages.map { it.id }, compacted.messages.map { it.id })
        val nowAssistant = compacted.messages.first { it.id == "msg_now_a" } as AssistantMessage
        assertTrue("当前轮工具调用保留", nowAssistant.toolCalls.single().id == "call_now_a")
        val nowResult = compacted.messages.first { it.id == "msg_now_t" } as ToolResultMessage
        assertEquals(
            "当前轮工具结果不裁剪",
            "当前轮关键结果，必须保留".repeat(5),
            nowResult.modelResult ?: nowResult.result
        )
        val userNow = compacted.messages.last { it is UserMessage } as UserMessage
        assertEquals("最新用户指令保留", "最新指令：修复预算超限", userNow.content)

        // 旧工具结果的持久化全量 result 不变，仅喂模型字段被裁剪；marker 可机读且可恢复。
        val oldResult = compacted.messages.first { it.id == "msg_old_t0" } as ToolResultMessage
        assertEquals("OUT".repeat(3000), oldResult.result)
        val feed = oldResult.modelResult!!
        assertTrue(feed.startsWith("【预算裁剪 v1 kind=tool_result"))
        assertTrue(feed.contains("originalChars="))
        assertTrue(feed.contains("backupRef="))
        val ref = compacted.archived.first { it.messageId == "msg_old_t0" }.backupRef
        assertEquals("OUT".repeat(3000), sink.archive[ref])

        // 旧思考被裁剪，但 Anthropic 必需字段保留。
        val oldAssistant = compacted.messages.first { it.id == "msg_old_a0" } as AssistantMessage
        assertTrue(oldAssistant.reasoning.startsWith("【预算裁剪 v1 kind=reasoning"))
        assertEquals("sig_old_a0", oldAssistant.signature)
        assertEquals("{\"type\":\"thinking\"}", oldAssistant.thinkingBlocksJson)
    }

    @Test
    fun trim_whenOnlyProtectedCurrentTurnCompressible_returnsHardLimitAndNoMutation() {
        val messages = listOf(
            UserMessage(id = "u", content = "当前轮"),
            toolResult("active", "X".repeat(10_000))
        )
        val outcome = StateBudgetGuard.trimForBudget(
            messages, sink, softCeiling = 100, protectedFrom = 0
        )

        val hard = outcome as StateBudgetGuard.BudgetTrimResult.HardLimit
        assertEquals("ACTIVE_TURN_PROTECTED", hard.reason)
        // 未修改入参：当前轮工具结果没有被写入 modelResult。
        val active = messages[1] as ToolResultMessage
        assertNull(active.modelResult)
        assertTrue(sink.archive.isEmpty())
    }

    @Test
    fun trim_whenBackupUnavailable_returnsHardLimitAndDoesNotMutate() {
        val failingSink = object : StateBudgetGuard.BudgetBackupSink {
            override fun archive(messageId: String, kind: String, fullText: String): String? =
                throw java.io.IOException("disk full")
        }
        // 旧工具结果在前，最新用户在后，protectedFrom 指向用户，旧结果可被尝试裁剪。
        val messages = listOf(
            toolResult("old", "Y".repeat(5000)),
            UserMessage(id = "u", content = "最新指令")
        )
        val outcome = StateBudgetGuard.trimForBudget(
            messages, failingSink, softCeiling = 100, protectedFrom = 1,
            toolKeepHead = 10, toolKeepTail = 10
        )
        val hard = outcome as StateBudgetGuard.BudgetTrimResult.HardLimit
        assertTrue(hard.reason.startsWith("BACKUP_UNAVAILABLE"))
        // 备份失败时不得把原文替换成无法恢复的 marker。
        val result = messages[0] as ToolResultMessage
        assertNull(result.modelResult)
        assertEquals("Y".repeat(5000), result.result)
    }

    @Test
    fun trim_isIdempotent_afterFirstCompact() {
        val messages = listOf(
            toolResult("t", "Z".repeat(8000)),
            UserMessage(id = "u", content = "最新指令")
        )
        val first = StateBudgetGuard.trimForBudget(
            messages, sink, softCeiling = 2_000, protectedFrom = 1,
            toolKeepHead = 200, toolKeepTail = 200
        )
        val compacted = first as StateBudgetGuard.BudgetTrimResult.Compacted
        assertTrue(compacted.afterModelChars <= 2_000)

        // 第二次：marker 已很短，应判定为已在阈值内，不重复归档。
        val second = StateBudgetGuard.trimForBudget(
            compacted.messages, sink, softCeiling = 2_000, protectedFrom = 1
        )
        assertTrue(second is StateBudgetGuard.BudgetTrimResult.AlreadyWithin)
    }

    @Test
    fun computeProtectedFrom_usesLastUserOtherwiseActiveToolUnit() {
        val withUser = listOf(
            assistant("a0"), UserMessage(id = "u1", content = "hi"), assistant("a1")
        )
        assertEquals(1, StateBudgetGuard.computeProtectedFrom(withUser))

        val noUser = listOf(
            assistant("a0"), assistant("a1", withCall = true), toolResult("t1", "r")
        )
        assertEquals(1, StateBudgetGuard.computeProtectedFrom(noUser))

        assertEquals(0, StateBudgetGuard.computeProtectedFrom(emptyList<AgentMessage>()))
    }

    @Test
    fun fileBackupSink_writesRecoverableFileAndManifest() {
        val dir = createTempDir("budget-backup")
        val fileSink = StateBudgetGuard.FileBudgetBackupSink(dir)
        val ref = fileSink.archive("msg/1", "tool_result", "原文ABC")
        assertNotNull(ref)
        val file = File(ref)
        assertTrue(file.exists())
        assertEquals("原文ABC", file.readText(Charsets.UTF_8))
        val manifest = File(dir, "manifest.jsonl").readText(Charsets.UTF_8)
        assertTrue(manifest.contains("\"kind\":\"tool_result\""))
        assertTrue(manifest.contains("\"chars\":5"))
    }
}
