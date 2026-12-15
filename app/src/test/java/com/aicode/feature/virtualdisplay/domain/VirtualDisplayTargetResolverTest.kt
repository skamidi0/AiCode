package com.aicode.feature.virtualdisplay.domain

import android.view.Display
import com.aicode.feature.virtualdisplay.domain.VirtualDisplayTargetResolver.Companion.DISPLAY_MAIN
import com.aicode.feature.virtualdisplay.domain.VirtualDisplayTargetResolver.Companion.DISPLAY_VIRTUAL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplayTargetResolverTest {
    @Test
    fun resolvesAliasAndKeepsValidVirtualDisplayId() {
        assertEquals(Display.DEFAULT_DISPLAY, VirtualDisplayTargetResolver.resolveDisplayId(DISPLAY_MAIN, null))
        assertEquals(Display.INVALID_DISPLAY, VirtualDisplayTargetResolver.resolveDisplayId(DISPLAY_VIRTUAL, null))
        assertEquals(12, VirtualDisplayTargetResolver.resolveDisplayId(DISPLAY_VIRTUAL, 12))
        assertEquals(Display.DEFAULT_DISPLAY, VirtualDisplayTargetResolver.resolveDisplayId(null, -1))
    }

    @Test
    fun rejectsInvalidDisplayIdAndFallsBackToMain() {
        assertFalse(VirtualDisplayTargetResolver.isValidGestureTarget(-1))
        assertEquals(Display.DEFAULT_DISPLAY, VirtualDisplayTargetResolver.fallbackToMain(-1))
        assertTrue(VirtualDisplayTargetResolver.isValidGestureTarget(Display.DEFAULT_DISPLAY))
        assertTrue(VirtualDisplayTargetResolver.isValidGestureTarget(12))
    }

    @Test
    fun nodeTreeIsResolvableOnlyOnMainDisplay() {
        assertTrue(VirtualDisplayTargetResolver.canResolveNodeTree(Display.DEFAULT_DISPLAY))
        assertFalse(VirtualDisplayTargetResolver.canResolveNodeTree(12))
        assertFalse(VirtualDisplayTargetResolver.canResolveNodeTree(Display.INVALID_DISPLAY))
    }
}
