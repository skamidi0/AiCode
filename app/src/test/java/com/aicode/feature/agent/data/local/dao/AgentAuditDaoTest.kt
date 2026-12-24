package com.aicode.feature.agent.data.local.dao

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentContinuationRecordEntity
import com.aicode.feature.agent.data.local.entity.SideEffectLedgerMapper.toDomain
import com.aicode.feature.agent.data.local.entity.ToolSideEffectLedgerEntity
import com.aicode.feature.agent.domain.audit.ContinuationReason
import com.aicode.feature.agent.domain.audit.SideEffectStatus
import com.aicode.feature.agent.domain.audit.StopReason
import com.aicode.feature.agent.domain.audit.ToolNature
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 审计 G2 / G4：续段记录与副作用台账记录在 in-memory Room 中的插入、按会话读取、状态回填往返。
 * 风格对齐 [AgentMessageDaoRewindTest]（Robolectric + in-memory Room + runTest）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class AgentAuditDaoTest {

    private lateinit var db: AgentDatabase
    private lateinit var continuationDao: AgentContinuationDao
    private lateinit var ledgerDao: ToolSideEffectLedgerDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AgentDatabase::class.java
        ).allowMainThreadQueries().build()
        continuationDao = db.agentContinuationDao()
        ledgerDao = db.toolSideEffectLedgerDao()
    }

    @After
    fun tearDown() = db.close()

    private fun continuationRecord(
        id: String,
        sessionId: String,
        iteration: Int,
        reasonCode: String,
        terminalReasonCode: String? = null
    ) = AgentContinuationRecordEntity(
        id = id,
        sessionId = sessionId,
        runId = "run-1",
        iteration = iteration,
        reasonCode = reasonCode,
        callId = "call-$id",
        latestStateSummary = "goal=fix || evidence=ok || tools=2",
        inputTokens = 100 + iteration,
        outputTokens = 20 + iteration,
        elapsedMillis = 500L + iteration,
        budgetSnapshotJson = """{"elapsedMs":${500L + iteration},"inputTokens":${100 + iteration},"outputTokens":${20 + iteration},"stateChars":300,"pendingIrreversible":0}""",
        terminalReasonCode = terminalReasonCode,
        createdAt = 1_700_000_000_000L + iteration
    )

    private fun ledgerEntity(
        callId: String,
        statusCode: String,
        resultSummary: String? = null
    ) = ToolSideEffectLedgerEntity(
        id = "ledger-$callId",
        sessionId = "session-1",
        runId = "run-1",
        callId = callId,
        toolName = "writeFile",
        argsHash = "args-hash",
        resourceRefsJson = """["/tmp/a.txt"]""",
        natureCode = ToolNature.WRITE.code,
        statusCode = statusCode,
        resultPaired = resultSummary != null,
        resultSummary = resultSummary,
        replayOfCallId = null,
        createdAt = 1_700_000_000_000L,
        finishedAt = if (resultSummary != null) 1_700_000_001_000L else null
    )

    @Test
    fun continuationRecordsInsertedAndReadBackBySessionOrderedByIteration() = runTest {
        continuationDao.insert(continuationRecord("rec-2", "session-1", 2, ContinuationReason.GOAL_UNMET_NEXT_STEP.code))
        continuationDao.insert(continuationRecord("rec-1", "session-1", 0, ContinuationReason.TOOL_OBSERVATION_PENDING.code))
        continuationDao.insert(
            continuationRecord(
                "rec-3",
                "session-1",
                3,
                ContinuationReason.PLAIN_CONTINUATION.code,
                terminalReasonCode = StopReason.BUDGET_EXCEEDED_CODE
            )
        )
        continuationDao.insert(continuationRecord("rec-other", "session-2", 0, ContinuationReason.PLAIN_CONTINUATION.code))

        val records = continuationDao.getBySession("session-1")

        assertEquals(listOf(0, 2, 3), records.map { it.iteration })
        assertEquals(ContinuationReason.TOOL_OBSERVATION_PENDING.code, records.first().reasonCode)
        assertEquals(StopReason.BUDGET_EXCEEDED_CODE, records.last().terminalReasonCode)
        assertTrue(records.last().budgetSnapshotJson!!.contains("stateChars"))
        assertEquals("run-1", records.first().runId)
    }

    @Test
    fun continuationRecordFieldsSurviveRoundTrip() = runTest {
        val record = continuationRecord(
            id = "rec-full",
            sessionId = "session-1",
            iteration = 5,
            reasonCode = ContinuationReason.OUTPUT_TRUNCATED.code,
            terminalReasonCode = StopReason.NO_PROGRESS_CODE
        )
        continuationDao.insert(record)

        val read = continuationDao.getBySession("session-1").single()
        assertEquals(record.id, read.id)
        assertEquals(record.sessionId, read.sessionId)
        assertEquals(record.iteration, read.iteration)
        assertEquals(record.reasonCode, read.reasonCode)
        assertEquals(record.callId, read.callId)
        assertEquals(record.latestStateSummary, read.latestStateSummary)
        assertEquals(record.inputTokens, read.inputTokens)
        assertEquals(record.outputTokens, read.outputTokens)
        assertEquals(record.elapsedMillis, read.elapsedMillis)
        assertEquals(record.budgetSnapshotJson, read.budgetSnapshotJson)
        assertEquals(record.terminalReasonCode, read.terminalReasonCode)
        assertEquals(record.createdAt, read.createdAt)
    }

    @Test
    fun ledgerRecordPendingInsertThenSuccessStatusBackfillIsQueryable() = runTest {
        ledgerDao.insert(ledgerEntity("call-1", SideEffectStatus.PENDING.code))

        assertNull(ledgerDao.findSuccess("session-1", "writeFile", "args-hash"))
        assertEquals(SideEffectStatus.PENDING.code, ledgerDao.statusCodeOf("call-1"))

        ledgerDao.updateStatus(
            callId = "call-1",
            statusCode = SideEffectStatus.SUCCESS.code,
            summary = "written /tmp/a.txt",
            resultPaired = true,
            finishedAt = 1_700_000_001_000L
        )

        val success = ledgerDao.findSuccess("session-1", "writeFile", "args-hash")
        assertTrue(success != null)
        assertEquals(SideEffectStatus.SUCCESS.code, success!!.statusCode)
        assertEquals("written /tmp/a.txt", success.resultSummary)
        assertEquals(SideEffectStatus.SUCCESS.code, ledgerDao.statusCodeOf("call-1"))

        val domain = success.toDomain()
        assertEquals("call-1", domain.callId)
        assertEquals(SideEffectStatus.SUCCESS, domain.status)
        assertEquals(ToolNature.WRITE, domain.nature)
        assertEquals(listOf("/tmp/a.txt"), domain.resourceRefs)
    }

    @Test
    fun ledgerRecordsListedBySessionInCreationOrder() = runTest {
        ledgerDao.insert(ledgerEntity("call-2", SideEffectStatus.FAILED.code, "boom"))
        ledgerDao.insert(ledgerEntity("call-1", SideEffectStatus.SUCCESS.code, "ok"))

        val listed = ledgerDao.getBySession("session-1")
        assertEquals(listOf("call-2", "call-1"), listed.map { it.callId })
    }
}
