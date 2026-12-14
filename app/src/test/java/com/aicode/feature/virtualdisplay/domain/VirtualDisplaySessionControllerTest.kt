package com.aicode.feature.virtualdisplay.domain

import com.aicode.core.util.FileLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VirtualDisplaySessionControllerTest {
    @Before
    fun resetLogger() {
        runCatching { FileLogger.i("test", "virtual display controller test setup") }
    }

    @Test
    fun startPublishesActiveSnapshotAndReleaseClearsIt() {
        val controller = VirtualDisplaySessionController()
        assertTrue(controller.start(displayId = 12, width = 1080, height = 2400, packageName = "demo.app"))
        assertEquals(true, controller.snapshot.value.active)
        assertEquals("demo.app", controller.snapshot.value.packageName)

        controller.release()
        assertFalse(controller.snapshot.value.active)
        assertNull(controller.snapshot.value.packageName.ifBlank { null })
    }

    @Test
    fun touchEffectsAreNormalizedAndRejectedWhenInactive() {
        val controller = VirtualDisplaySessionController()
        controller.emitTapEffect(2f, -1f)
        assertNull(controller.snapshot.value.touchEffect)

        controller.start(displayId = 13, width = 720, height = 1600)
        controller.emitSwipeEffect(-0.2f, 0.4f, 1.7f, 0.9f, durationMs = 80)
        val effect = controller.snapshot.value.touchEffect as? VirtualTouchEffect.Swipe
        requireNotNull(effect)
        assertEquals(0f, effect.startX, 0.0001f)
        assertEquals(1f, effect.endX, 0.0001f)
        assertEquals(140, effect.durationMs)
    }

    @Test
    fun unavailableReasonOnlyAppliesToInactiveSnapshot() {
        val controller = VirtualDisplaySessionController()
        controller.reportUnavailable("ROOT_REQUIRED")
        assertEquals("ROOT_REQUIRED", controller.snapshot.value.unavailableReason)

        controller.start(displayId = 14, width = 720, height = 1600)
        controller.reportUnavailable("should not overwrite active session")
        assertNull(controller.snapshot.value.unavailableReason)
    }
}
