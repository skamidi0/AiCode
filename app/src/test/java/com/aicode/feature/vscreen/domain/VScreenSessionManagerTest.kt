package com.aicode.feature.vscreen.domain

import com.aicode.feature.vscreen.backend.BackendCapabilities
import com.aicode.feature.vscreen.backend.BackendResult
import com.aicode.feature.vscreen.backend.CreateSessionResult
import com.aicode.feature.vscreen.backend.NoneVScreenBackend
import com.aicode.feature.vscreen.backend.SessionHandle
import com.aicode.feature.vscreen.backend.VScreenBackend
import com.aicode.feature.vscreen.backend.VScreenBackendType
import com.aicode.feature.vscreen.backend.VScreenCapability
import com.aicode.feature.vscreen.data.VScreenSettingsRepository
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VScreenSessionManagerTest {

    private val repository = mockk<VScreenSettingsRepository>(relaxed = true)
    private val audit = VScreenAuditRecorder(mockk())

    private fun newManager(backend: VScreenBackend): VScreenSessionManager {
        val manager = VScreenSessionManager(repository, audit, NoneVScreenBackend())
        manager.attachBackend(backend)
        return manager
    }

    private fun stubBackend(): VScreenBackend {
        val backend = mockk<VScreenBackend>()
        val capabilities = BackendCapabilities(
            type = VScreenBackendType.NONE,
            available = true,
            supported = setOf(VScreenCapability.DISPLAY_CREATE, VScreenCapability.FRAME_CAPTURE)
        )
        every { backend.probe() } returns capabilities
        every { backend.createSession(any()) } returns CreateSessionResult(
            ok = true,
            session = SessionHandle(sessionId = "session-handle", displayId = 5, logicalWidth = 720, logicalHeight = 1280),
            capabilities = capabilities,
            code = BackendResult.CODE_OK,
            message = "ok"
        )
        every { backend.closeSession(any()) } just runs
        every { backend.release() } just runs
        return backend
    }

    @Test
    fun `fresh session reports inactive before start`() {
        val manager = newManager(stubBackend())
        assertEquals(VScreenErrorCode.SESSION_INACTIVE, manager.checkGeneration(1L))
        assertFalse(manager.canAgentInput())
    }

    @Test
    fun `stale generation from previous session is rejected`() {
        val manager = newManager(stubBackend())

        assertNull(manager.startSession(720, 1280, 320, 0))
        val firstGeneration = manager.currentRecord().generation
        assertNull(manager.checkGeneration(firstGeneration))

        assertNull(manager.startSession(720, 1280, 320, 0))
        assertEquals(VScreenErrorCode.GENERATION_EXPIRED, manager.checkGeneration(firstGeneration))
        assertNull(manager.checkGeneration(manager.currentRecord().generation))
    }

    @Test
    fun `lease moves agent to user and back while marking observation stale`() {
        val manager = newManager(stubBackend())
        assertNull(manager.startSession(720, 1280, 320, 0))

        assertEquals(VScreenControlLease.AGENT, manager.currentRecord().lease)
        assertTrue(manager.canAgentInput())

        manager.takeover()
        assertEquals(VScreenSessionState.TAKEOVER, manager.currentRecord().state)
        assertEquals(VScreenControlLease.USER, manager.currentRecord().lease)
        assertFalse(manager.canAgentInput())

        manager.releaseTakeover()
        assertEquals(VScreenSessionState.RUNNING, manager.currentRecord().state)
        assertEquals(VScreenControlLease.AGENT, manager.currentRecord().lease)
        assertTrue(manager.canAgentInput())
        assertTrue(manager.currentRecord().observationStale)
    }

    @Test
    fun `takeover ignored outside running state and release ignored without user lease`() {
        val manager = newManager(stubBackend())

        manager.takeover()
        assertEquals(VScreenControlLease.NONE, manager.currentRecord().lease)

        assertNull(manager.startSession(720, 1280, 320, 0))
        manager.releaseTakeover()
        assertEquals(VScreenControlLease.AGENT, manager.currentRecord().lease)
    }

    @Test
    fun `stop releases session and returns to inactive`() {
        val manager = newManager(stubBackend())
        assertNull(manager.startSession(720, 1280, 320, 0))

        manager.stop()
        assertEquals(VScreenSessionState.INACTIVE, manager.currentRecord().state)
        assertEquals(VScreenControlLease.NONE, manager.currentRecord().lease)
        assertEquals(VScreenErrorCode.SESSION_INACTIVE, manager.checkGeneration(manager.currentRecord().generation))
    }

    @Test
    fun `failed backend creation records error code and error state`() {
        val backend = mockk<VScreenBackend>()
        every { backend.probe() } returns BackendCapabilities(
            type = VScreenBackendType.NONE,
            available = false,
            supported = emptySet()
        )
        every { backend.createSession(any()) } returns CreateSessionResult(
            ok = false,
            session = null,
            capabilities = BackendCapabilities(VScreenBackendType.NONE, false, emptySet()),
            code = BackendResult.CODE_DISPLAY_REJECTED,
            message = "display rejected"
        )
        every { backend.closeSession(any()) } just runs
        every { backend.release() } just runs

        val manager = newManager(backend)
        val code = manager.startSession(720, 1280, 320, 0)

        assertEquals(VScreenErrorCode.DISPLAY_REJECTED, code)
        assertEquals(VScreenSessionState.ERROR, manager.currentRecord().state)
        assertEquals(VScreenErrorCode.DISPLAY_REJECTED, manager.currentRecord().errorCode)
    }
}
