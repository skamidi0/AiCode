package com.aicode.feature.agent.domain.audit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审计 G2：续段原因 / 台账状态 / 动作性质枚举与持久化 code 之间的往返映射。
 * 纯 JVM 单测，不依赖 Android / Room。
 */
class ContinuationReasonTest {

    @Test
    fun continuationReasonCodesRoundTrip() {
        ContinuationReason.entries.forEach { reason ->
            assertEquals(reason, ContinuationReason.fromCode(reason.code))
        }
    }

    @Test
    fun continuationReasonUnknownOrBlankCodeReturnsNull() {
        assertNull(ContinuationReason.fromCode(null))
        assertNull(ContinuationReason.fromCode(""))
        assertNull(ContinuationReason.fromCode("   "))
        assertNull(ContinuationReason.fromCode("not_a_real_reason"))
    }

    @Test
    fun sideEffectStatusCodesRoundTrip() {
        SideEffectStatus.entries.forEach { status ->
            assertEquals(status, SideEffectStatus.fromCode(status.code))
        }
        assertNull(SideEffectStatus.fromCode(null))
        assertNull(SideEffectStatus.fromCode(""))
        assertNull(SideEffectStatus.fromCode("unknown_status"))
    }

    @Test
    fun toolNatureCodesRoundTrip() {
        ToolNature.entries.forEach { nature ->
            assertEquals(nature, ToolNature.fromCode(nature.code))
        }
        assertNull(ToolNature.fromCode(null))
        assertNull(ToolNature.fromCode(""))
        assertNull(ToolNature.fromCode("unknown_nature"))
    }

    @Test
    fun stopReasonCodesMatchDesignContract() {
        assertEquals("MAX_TURNS", StopReason.MAX_TURNS_CODE)
        assertEquals("NO_PROGRESS", StopReason.NO_PROGRESS_CODE)
        assertEquals("BUDGET_EXCEEDED", StopReason.BUDGET_EXCEEDED_CODE)
    }

    @Test
    fun continuationRecordEntityRetainsAllFields() {
        val entity = com.aicode.feature.agent.data.local.entity.AgentContinuationRecordEntity(
            id = "rec-1",
            sessionId = "session-1",
            runId = "run-1",
            iteration = 3,
            reasonCode = ContinuationReason.TOOL_OBSERVATION_PENDING.code,
            callId = "call-1",
            latestStateSummary = "goal=fix || evidence=ok || tools=2",
            inputTokens = 120,
            outputTokens = 45,
            elapsedMillis = 820L,
            budgetSnapshotJson = """{"elapsedMs":820,"inputTokens":120,"outputTokens":45,"stateChars":310,"pendingIrreversible":0}""",
            terminalReasonCode = StopReason.NO_PROGRESS_CODE,
            createdAt = 1_700_000_000_000L
        )

        assertEquals("session-1", entity.sessionId)
        assertEquals("run-1", entity.runId)
        assertEquals(3, entity.iteration)
        assertEquals(ContinuationReason.TOOL_OBSERVATION_PENDING.code, entity.reasonCode)
        assertEquals("call-1", entity.callId)
        assertEquals("goal=fix || evidence=ok || tools=2", entity.latestStateSummary)
        assertEquals(120, entity.inputTokens)
        assertEquals(45, entity.outputTokens)
        assertEquals(820L, entity.elapsedMillis)
        assertTrue(entity.budgetSnapshotJson!!.contains("stateChars"))
        assertEquals(StopReason.NO_PROGRESS_CODE, entity.terminalReasonCode)
        assertEquals(1_700_000_000_000L, entity.createdAt)
    }
}
