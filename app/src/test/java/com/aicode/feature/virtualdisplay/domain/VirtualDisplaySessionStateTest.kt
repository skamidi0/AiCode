package com.aicode.feature.virtualdisplay.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplaySessionStateTest {
    @Test
    fun activateAndInvalidateCurrentToken() {
        val state = VirtualDisplaySessionState()
        val token = state.begin()
        assertTrue(state.activate(token, 10))
        assertEquals(10, state.active?.displayId)
        assertTrue(state.isCurrent(token))
        assertTrue(state.invalidate(token))
        assertNull(state.active)
    }

    @Test
    fun staleTokenCannotActivateOrInvalidateNewSession() {
        val state = VirtualDisplaySessionState()
        val oldToken = state.begin()
        state.invalidate(oldToken)

        val newToken = state.begin()
        assertFalse(state.activate(oldToken, 11))
        assertFalse(state.invalidate(oldToken))
        assertTrue(state.activate(newToken, 11))
        assertEquals(11, state.active?.displayId)
    }

    @Test(expected = IllegalStateException::class)
    fun beginRejectsSecondSessionWithoutInvalidation() {
        val state = VirtualDisplaySessionState()
        state.begin()
        state.begin()
    }
}
