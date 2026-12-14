package com.aicode.feature.virtualdisplay.domain

import android.view.Display
import com.aicode.feature.virtualdisplay.domain.VirtualDisplayResourcesHandle.ResourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplayResourcesHandleTest {
    @Test
    fun reportsExistenceAndReleasesInFixedOrder() {
        val handle = VirtualDisplayResourcesHandle(
            displayId = 10,
            hasReader = true,
            hasFrameWorker = true,
            hasVirtualDisplay = true,
            hasBridge = true
        )
        assertTrue(handle.exists)
        assertEquals(
            listOf(
                ResourceKind.READER_LISTENER,
                ResourceKind.IMAGE_READER,
                ResourceKind.FRAME_WORKER,
                ResourceKind.VIRTUAL_DISPLAY,
                ResourceKind.BRIDGE
            ),
            handle.releaseOrder()
        )
        assertFalse(handle.released)
        assertTrue(handle.released().released)
    }

    @Test
    fun emptyHandleHasNoResourceAndInvalidDisplay() {
        assertFalse(VirtualDisplayResourcesHandle.Empty.exists)
        assertEquals(Display.INVALID_DISPLAY, VirtualDisplayResourcesHandle.Empty.displayId)
        assertTrue(VirtualDisplayResourcesHandle.Empty.releaseOrder().isEmpty())
    }
}
