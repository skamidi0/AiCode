package com.aicode.feature.vscreen.domain

import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VScreenAuditRecorderTest {

    private fun newRecorder() = VScreenAuditRecorder(mockk())

    @Test
    fun `records audit entry with session backend package action channel result`() {
        val recorder = newRecorder()
        recorder.record(
            sessionId = "session-1",
            backendType = "NONE",
            packageName = "com.example.app",
            action = VScreenAuditAction.LAUNCH_APP,
            channel = "IN_PROCESS",
            result = VScreenAuditResult.SUCCEEDED
        )

        val entries = recorder.snapshot()
        assertEquals(1, entries.size)
        val entry = entries.first()
        assertEquals("session-1", entry.sessionId)
        assertEquals("com.example.app", entry.packageName)
        assertEquals(VScreenAuditAction.LAUNCH_APP, entry.action)
        assertEquals(VScreenAuditResult.SUCCEEDED, entry.result)
    }

    @Test
    fun `recorded snapshot is an immutable copy`() {
        val recorder = newRecorder()
        recorder.record(
            sessionId = "session-1",
            backendType = "NONE",
            packageName = null,
            action = VScreenAuditAction.SESSION_START,
            channel = "IN_PROCESS",
            result = VScreenAuditResult.SUCCEEDED
        )
        val first = recorder.snapshot()
        recorder.record(
            sessionId = "session-2",
            backendType = "NONE",
            packageName = null,
            action = VScreenAuditAction.SESSION_STOP,
            channel = "IN_PROCESS",
            result = VScreenAuditResult.SUCCEEDED
        )
        assertEquals(1, first.size)
        assertEquals(2, recorder.size())
    }

    @Test
    fun `queue keeps latest entries only and bounds memory`() {
        val recorder = newRecorder()
        repeat(600) { index ->
            recorder.record(
                sessionId = "session-$index",
                backendType = "NONE",
                packageName = null,
                action = VScreenAuditAction.SESSION_START,
                channel = "IN_PROCESS",
                result = VScreenAuditResult.SUCCEEDED
            )
        }
        assertEquals(500, recorder.size())
        val entries = recorder.snapshot()
        assertTrue(entries.first().sessionId == "session-100")
        assertTrue(entries.last().sessionId == "session-599")
    }

    @Test
    fun `clear empties audit log`() {
        val recorder = newRecorder()
        recorder.record(
            sessionId = "session-1",
            backendType = "NONE",
            packageName = null,
            action = VScreenAuditAction.SESSION_START,
            channel = "IN_PROCESS",
            result = VScreenAuditResult.SUCCEEDED
        )
        recorder.clear()
        assertEquals(0, recorder.size())
    }
}
