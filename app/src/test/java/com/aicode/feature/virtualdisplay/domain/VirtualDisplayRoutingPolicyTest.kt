package com.aicode.feature.virtualdisplay.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplayRoutingPolicyTest {
    @Test
    fun disabledOrUnavailableBackendFallsBackToMain() {
        val plan = VirtualDisplayRoutingPolicy.decideLaunchPlan(
            virtualDisplayEnabled = false,
            backendAvailable = true,
            targetPackage = "com.example.app",
            ownPackage = "com.aicode"
        )
        assertEquals(VirtualDisplayRoutingPolicy.CanvasTarget.MAIN_DISPLAY, plan.target)
        assertEquals("virtual_disabled", plan.reason)

        val backendMissing = VirtualDisplayRoutingPolicy.decideLaunchPlan(
            virtualDisplayEnabled = true,
            backendAvailable = false,
            targetPackage = "com.example.app",
            ownPackage = "com.aicode"
        )
        assertEquals(VirtualDisplayRoutingPolicy.CanvasTarget.MAIN_DISPLAY, backendMissing.target)
        assertEquals("backend_unavailable", backendMissing.reason)
    }

    @Test
    fun systemAndOwnPackagesStayOnMainDisplay() {
        val own = VirtualDisplayRoutingPolicy.decideLaunchPlan(
            virtualDisplayEnabled = true,
            backendAvailable = true,
            requested = VirtualDisplayRoutingPolicy.RequestedDisplay.VIRTUAL,
            targetPackage = "com.aicode",
            ownPackage = "com.aicode"
        )
        assertEquals(VirtualDisplayRoutingPolicy.CanvasTarget.MAIN_DISPLAY, own.target)
        assertEquals("main_only_package", own.reason)

        val launcher = VirtualDisplayRoutingPolicy.decideLaunchPlan(
            virtualDisplayEnabled = true,
            backendAvailable = true,
            targetPackage = "com.android.launcher3",
            ownPackage = "com.aicode"
        )
        assertEquals(VirtualDisplayRoutingPolicy.CanvasTarget.MAIN_DISPLAY, launcher.target)
    }

    @Test
    fun foregroundPackageOnMainDoesNotJumpToVirtualDisplay() {
        val plan = VirtualDisplayRoutingPolicy.decideLaunchPlan(
            virtualDisplayEnabled = true,
            backendAvailable = true,
            targetPackage = "com.example.app",
            foregroundPackageOnMainDisplay = "com.example.app",
            ownPackage = "com.aicode"
        )
        assertEquals(VirtualDisplayRoutingPolicy.CanvasTarget.MAIN_DISPLAY, plan.target)
        assertEquals("already_on_main", plan.reason)
    }

    @Test
    fun virtualRequestRoutesThirdPartyToVirtualWhenBackendReady() {
        val plan = VirtualDisplayRoutingPolicy.decideLaunchPlan(
            virtualDisplayEnabled = true,
            backendAvailable = true,
            requested = VirtualDisplayRoutingPolicy.RequestedDisplay.VIRTUAL,
            targetPackage = "com.example.app",
            ownPackage = "com.aicode"
        )
        assertEquals(VirtualDisplayRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY, plan.target)
        assertEquals("requested_virtual", plan.reason)
    }

    @Test
    fun displayFlagsAreCheckedWithoutCreatingSystemDisplay() {
        val flags = VirtualDisplayRoutingPolicy.DISPLAY_FLAG_TRUSTED or
            VirtualDisplayRoutingPolicy.DISPLAY_FLAG_OWN_FOCUS or
            VirtualDisplayRoutingPolicy.DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED
        assertTrue(VirtualDisplayRoutingPolicy.hasRequiredDisplayFlags(flags))
        assertFalse(VirtualDisplayRoutingPolicy.hasRequiredDisplayFlags(0))
        assertTrue(VirtualDisplayRoutingPolicy.missingDisplayFlagsDescription(0).contains("TRUSTED"))
    }

    @Test
    fun parseRequestedDisplayKeepsMainAndVirtualAliases() {
        assertEquals(VirtualDisplayRoutingPolicy.RequestedDisplay.AUTO, VirtualDisplayRoutingPolicy.RequestedDisplay.parse("auto"))
        assertEquals(VirtualDisplayRoutingPolicy.RequestedDisplay.VIRTUAL, VirtualDisplayRoutingPolicy.RequestedDisplay.parse("background"))
        assertEquals(VirtualDisplayRoutingPolicy.RequestedDisplay.MAIN, VirtualDisplayRoutingPolicy.RequestedDisplay.parse("physical"))
        assertEquals(null, VirtualDisplayRoutingPolicy.RequestedDisplay.parse("sidecar"))
    }
}
