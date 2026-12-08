package com.aicode.feature.vscreen

import com.aicode.feature.vscreen.domain.VScreenControlLease
import com.aicode.feature.vscreen.domain.VScreenOverlayAppearance
import com.aicode.feature.vscreen.domain.VScreenProtectedPackages
import com.aicode.feature.vscreen.domain.VScreenSessionState
import com.aicode.feature.vscreen.domain.VScreenOverlayState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VScreenModelsTest {
    @Test
    fun `protected packages cover system UI launcher and current app`() {
        assertTrue(VScreenProtectedPackages.isProtected("com.android.systemui"))
        assertTrue(VScreenProtectedPackages.isProtected("com.android.phone"))
        assertTrue(VScreenProtectedPackages.isProtected("com.aicode"))
        assertFalse(VScreenProtectedPackages.isProtected("com.example.test"))
    }

    @Test
    fun `empty package name is protected against uninstall`() {
        assertTrue(VScreenProtectedPackages.isProtected(""))
        assertTrue(VScreenProtectedPackages.isProtected(null))
    }

    @Test
    fun `overlay takeover control only released when user holds lease`() {
        val agentLease = VScreenOverlayState(lease = VScreenControlLease.AGENT)
        val userLease = VScreenOverlayState(lease = VScreenControlLease.USER)

        assertFalse(agentLease.canReleaseTakeover)
        assertTrue(userLease.canReleaseTakeover)
    }

    @Test
    fun `default overlay appearance stays within configured bounds`() {
        val appearance = VScreenOverlayAppearance()

        assertTrue(appearance.widthDp in VScreenOverlayAppearance.MIN_PREVIEW_WIDTH_DP..VScreenOverlayAppearance.MAX_PREVIEW_WIDTH_DP)
        assertTrue(appearance.heightDp in VScreenOverlayAppearance.MIN_PREVIEW_HEIGHT_DP..VScreenOverlayAppearance.MAX_PREVIEW_HEIGHT_DP)
        assertTrue(appearance.opacity in VScreenOverlayAppearance.MIN_OPACITY..VScreenOverlayAppearance.MAX_OPACITY)
    }

    @Test
    fun `session inactive starts without visible frame`() {
        val state = VScreenOverlayState(sessionState = VScreenSessionState.INACTIVE)

        assertFalse(state.visible)
        assertFalse(state.frameAvailable)
        assertFalse(state.canTakeover)
        assertFalse(state.canStop)
    }
}
