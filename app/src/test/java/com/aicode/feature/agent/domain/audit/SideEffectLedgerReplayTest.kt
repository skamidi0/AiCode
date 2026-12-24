package com.aicode.feature.agent.domain.audit

import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolCall
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审计 G4：台账防重复执行、UNKNOWN 禁止盲重放、参数稳定哈希、动作性质判定。
 * 纯 JVM 单测；台账契约用内存 fake 实现，不触碰 Room。
 */
class SideEffectLedgerReplayTest {

    private class FakeLedger(
        var completed: SideEffectRecord? = null
    ) : SideEffectLedger {
        override suspend fun begin(record: SideEffectRecord) = Unit
        override suspend fun markSuccess(callId: String, resultSummary: String) = Unit
        override suspend fun markFailed(callId: String, reason: String) = Unit
        override suspend fun markRejected(callId: String, reason: String) = Unit
        override suspend fun markUnknown(callId: String, reason: String) = Unit
        override suspend fun findCompleted(
            sessionId: String,
            toolName: String,
            argsHash: String
        ): SideEffectRecord? = completed
        override suspend fun statusOf(callId: String): SideEffectStatus? = null
    }

    private fun record(
        status: SideEffectStatus,
        nature: ToolNature = ToolNature.WRITE,
        callId: String = "call-1"
    ): SideEffectRecord = SideEffectRecord(
        id = "id-$callId",
        sessionId = "session-1",
        runId = "run-1",
        callId = callId,
        toolName = "writeFile",
        argsHash = "args-hash",
        resourceRefs = emptyList(),
        nature = nature,
        status = status,
        resultPaired = false,
        createdAt = 1L
    )

    // ---- 场景 3：台账防重复执行 ----

    @Test
    fun decideReplaySkipsDuplicateWhenExistingSucceeded() = runTest {
        val ledger = FakeLedger(completed = record(SideEffectStatus.SUCCESS))
        val pending = record(SideEffectStatus.PENDING)

        assertEquals(
            ReplayDecision.SKIP_DUPLICATE,
            ledger.decideReplay(pending, ledger.findCompleted("session-1", "writeFile", "args-hash"))
        )
    }

    @Test
    fun decideReplayAllowsWhenNoExistingRecord() = runTest {
        val ledger = FakeLedger(completed = null)
        val pending = record(SideEffectStatus.PENDING)

        assertEquals(
            ReplayDecision.ALLOW,
            ledger.decideReplay(pending, ledger.findCompleted("session-1", "writeFile", "args-hash"))
        )
    }

    @Test
    fun decideReplayAllowsForFailedRejectedAndPendingExisting() = runTest {
        listOf(SideEffectStatus.FAILED, SideEffectStatus.REJECTED, SideEffectStatus.PENDING).forEach { status ->
            val ledger = FakeLedger(completed = record(status))
            val pending = record(SideEffectStatus.PENDING, callId = "call-$status")

            assertEquals(
                "existing=$status 应允许重放",
                ReplayDecision.ALLOW,
                ledger.decideReplay(pending, ledger.findCompleted("session-1", "writeFile", "args-hash"))
            )
        }
    }

    @Test
    fun completedSuccessRecordDrivesSkipDuplicateDecision() = runTest {
        val existing = record(SideEffectStatus.SUCCESS, callId = "old-call")
        val ledger = FakeLedger(completed = existing)
        val replay = record(SideEffectStatus.PENDING, callId = "new-call")

        val found = ledger.findCompleted("session-1", "writeFile", "args-hash")
        assertEquals(existing, found)
        assertEquals(ReplayDecision.SKIP_DUPLICATE, ledger.decideReplay(replay, found))
    }

    // ---- 场景 4：UNKNOWN 结果禁止盲重放 ----

    @Test
    fun decideReplayBlocksUnknownExistingRecord() = runTest {
        val ledger = FakeLedger(completed = record(SideEffectStatus.UNKNOWN))
        val pending = record(SideEffectStatus.PENDING)

        assertEquals(
            ReplayDecision.BLOCK_UNKNOWN,
            ledger.decideReplay(pending, ledger.findCompleted("session-1", "writeFile", "args-hash"))
        )
    }

    @Test
    fun irreversibleActionsAreClassifiedIrreversible() {
        val deleteTool = mockk<AgentTool>(relaxed = true)
        every { deleteTool.name } returns "deleteFile"
        every { deleteTool.capabilities } returns setOf(ToolCapability.WRITE_WORKSPACE)
        every { deleteTool.effectiveCapabilities(any()) } returns setOf(ToolCapability.WRITE_WORKSPACE)

        assertEquals(
            ToolNature.IRREVERSIBLE,
            SideEffectNatureClassifier.classify(deleteTool, emptyMap())
        )

        val bashTool = mockk<AgentTool>(relaxed = true)
        every { bashTool.name } returns "Bash"
        every { bashTool.capabilities } returns setOf(ToolCapability.EXECUTE_COMMANDS)
        every { bashTool.effectiveCapabilities(any()) } returns setOf(ToolCapability.EXECUTE_COMMANDS)
        val rmArgs = mapOf<String, JsonElement>(
            "command" to JsonPrimitive("rm -rf /tmp/old")
        )

        assertEquals(
            ToolNature.IRREVERSIBLE,
            SideEffectNatureClassifier.classify(bashTool, rmArgs)
        )
    }

    @Test
    fun hasherProducesStableHashIndependentOfKeyOrder() {
        val argsA = JsonObject(
            mapOf(
                "path" to JsonPrimitive("/tmp/a.txt"),
                "mode" to JsonPrimitive("overwrite")
            )
        )
        val argsB = JsonObject(
            mapOf(
                "mode" to JsonPrimitive("overwrite"),
                "path" to JsonPrimitive("/tmp/a.txt")
            )
        )

        assertEquals(SideEffectHasher.argsHash("writeFile", argsA), SideEffectHasher.argsHash("writeFile", argsB))
    }

    @Test
    fun hasherChangesHashWhenArgumentValueChanges() {
        val argsA = JsonObject(mapOf("path" to JsonPrimitive("/tmp/a.txt")))
        val argsB = JsonObject(mapOf("path" to JsonPrimitive("/tmp/b.txt")))

        assertNotEquals(SideEffectHasher.argsHash("writeFile", argsA), SideEffectHasher.argsHash("writeFile", argsB))
    }

    @Test
    fun hasherIncludesToolNameInHash() {
        val args = JsonObject(mapOf("path" to JsonPrimitive("/tmp/a.txt")))

        assertNotEquals(SideEffectHasher.argsHash("writeFile", args), SideEffectHasher.argsHash("editFile", args))
    }

    // ---- 性质判定与资源引用 ----

    @Test
    fun nullToolConservativelyClassifiedWrite() {
        assertEquals(ToolNature.WRITE, SideEffectNatureClassifier.classify(null, emptyMap()))
    }

    @Test
    fun readCapabilityToolClassifiedRead() {
        val readTool = mockk<AgentTool>(relaxed = true)
        every { readTool.name } returns "readFile"
        every { readTool.capabilities } returns setOf(ToolCapability.READ_WORKSPACE)
        every { readTool.effectiveCapabilities(any()) } returns setOf(ToolCapability.READ_WORKSPACE)

        assertEquals(ToolNature.READ, SideEffectNatureClassifier.classify(readTool, emptyMap()))
        assertFalse(SideEffectNatureClassifier.touchesWrite(readTool, emptyMap()))
    }

    @Test
    fun writeCapabilityToolClassifiedWriteAndTouchesWrite() {
        val writeTool = mockk<AgentTool>(relaxed = true)
        every { writeTool.name } returns "writeFile"
        every { writeTool.capabilities } returns setOf(ToolCapability.WRITE_WORKSPACE)
        every { writeTool.effectiveCapabilities(any()) } returns setOf(ToolCapability.WRITE_WORKSPACE)

        assertEquals(ToolNature.WRITE, SideEffectNatureClassifier.classify(writeTool, emptyMap()))
        assertTrue(SideEffectNatureClassifier.touchesWrite(writeTool, emptyMap()))
    }

    @Test
    fun resourceRefsExtractPathAndCommandTargets() {
        val call = ToolCall(
            id = "call-1",
            name = "Bash",
            arguments = mapOf(
                "path" to JsonPrimitive("/tmp/a.txt"),
                "command" to JsonPrimitive("ls /tmp")
            )
        )

        val refs = SideEffectNatureClassifier.resourceRefs(call)
        assertTrue(refs.contains("/tmp/a.txt"))
        assertTrue(refs.any { it.startsWith("cmd:") })
    }
}
