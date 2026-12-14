package com.aicode.feature.virtualdisplay.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualFrameThrottlePolicyTest {
    @Test
    fun keepsControlStateAndAppliesLastFrameAtExpansionBoundary() {
        val policy = VirtualFrameThrottlePolicy(
            collapsedIntervalMs = 160L,
            expandedIntervalMs = 34L,
            nowMs = 1_000L,
            lastFrameAtMs = 900L,
            controlling = false,
            expanded = false
        )
        assertFalse(policy.shouldPublish())
        assertEquals(1_060L, policy.nextDueAtMs(nowMs = 1_000L))

        val expanded = policy.copy(expanded = true)
        assertTrue(expanded.shouldPublish())
        assertEquals(1_000L, expanded.nextDueAtMs(nowMs = 1_000L))
    }

    @Test
    fun collapsedStateUsesCoarserIntervalAndAlwaysHonorsControlSwitch() {
        val collapsed = VirtualFrameThrottlePolicy(
            collapsedIntervalMs = 160L,
            expandedIntervalMs = 34L,
            nowMs = 1_100L,
            lastFrameAtMs = 950L,
            controlling = false,
            expanded = false
        )
        assertFalse(collapsed.shouldPublish())
        assertEquals(1_110L, collapsed.nextDueAtMs(nowMs = 1_100L))

        val controlling = collapsed.copy(controlling = true, expanded = false)
        assertTrue(controlling.shouldPublish())
        assertEquals(1_100L, controlling.nextDueAtMs(nowMs = 1_100L))
    }
}
