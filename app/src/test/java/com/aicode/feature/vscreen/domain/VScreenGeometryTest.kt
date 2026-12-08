package com.aicode.feature.vscreen.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VScreenGeometryTest {

    @Test
    fun `logical size swaps dimensions for ninety degree rotation`() {
        assertEquals(1080 to 1920, VScreenGeometry.logicalSize(1080, 1920, 0))
        assertEquals(1920 to 1080, VScreenGeometry.logicalSize(1080, 1920, 90))
        assertEquals(1080 to 1920, VScreenGeometry.logicalSize(1080, 1920, 180))
        assertEquals(1920 to 1080, VScreenGeometry.logicalSize(1080, 1920, 270))
    }

    @Test
    fun `letterbox centers content when aspect ratios match`() {
        val rect = VScreenGeometry.letterboxRect(1080, 1920, 360, 640)
        assertEquals(0f, rect.x, 0.01f)
        assertEquals(0f, rect.y, 0.01f)
        assertEquals(360f, rect.width, 0.01f)
        assertEquals(640f, rect.height, 0.01f)
    }

    @Test
    fun `letterbox adds horizontal bars when landscape content fits portrait view`() {
        val rect = VScreenGeometry.letterboxRect(1920, 1080, 360, 640)
        assertEquals(0f, rect.x, 0.01f)
        assertTrue(rect.y > 0f)
        assertEquals(360f, rect.width, 0.01f)
    }

    @Test
    fun `frame to input and back round trip at rotation zero`() {
        val frameW = 1080
        val frameH = 1920
        val viewW = 360
        val viewH = 640
        val framePoint = VScreenPoint(540f, 960f)

        val input = VScreenGeometry.frameToInput(
            framePoint.x, framePoint.y, frameW, frameH, viewW, viewH, 0
        )
        val back = VScreenGeometry.inputToFrame(
            input.x, input.y, frameW, frameH, viewW, viewH, 0
        )

        assertEquals(540f, back.x, 0.5f)
        assertEquals(960f, back.y, 0.5f)
    }

    @Test
    fun `frame to input and back round trip at rotation ninety`() {
        val frameW = 1080
        val frameH = 1920
        val viewW = 360
        val viewH = 640
        val framePoint = VScreenPoint(300f, 1500f)

        val input = VScreenGeometry.frameToInput(
            framePoint.x, framePoint.y, frameW, frameH, viewW, viewH, 90
        )
        val back = VScreenGeometry.inputToFrame(
            input.x, input.y, frameW, frameH, viewW, viewH, 90
        )

        assertEquals(framePoint.x, back.x, 0.5f)
        assertEquals(framePoint.y, back.y, 0.5f)
    }

    @Test
    fun `unsupported rotation falls back to zero`() {
        val a = VScreenGeometry.frameToInput(540f, 960f, 1080, 1920, 360, 640, 45)
        val b = VScreenGeometry.frameToInput(540f, 960f, 1080, 1920, 360, 640, 0)
        assertEquals(b.x, a.x, 0.01f)
        assertEquals(b.y, a.y, 0.01f)
    }
}
