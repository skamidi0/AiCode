package com.aicode.feature.vscreen

import com.aicode.feature.vscreen.domain.VScreenOverlayAppearance
import com.aicode.feature.vscreen.domain.VScreenOverlayGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VScreenOverlayGeometryTest {

    @Test
    fun `width dp is clamped to min and max bounds`() {
        val below = VScreenOverlayGeometry.clampWidthDp(1)
        val above = VScreenOverlayGeometry.clampWidthDp(9999)
        val inside = VScreenOverlayGeometry.clampWidthDp(220)

        assertEquals(VScreenOverlayAppearance.MIN_PREVIEW_WIDTH_DP, below)
        assertEquals(VScreenOverlayAppearance.MAX_PREVIEW_WIDTH_DP, above)
        assertEquals(220, inside)
    }

    @Test
    fun `height dp is clamped to min and max bounds`() {
        val below = VScreenOverlayGeometry.clampHeightDp(1)
        val above = VScreenOverlayGeometry.clampHeightDp(9999)

        assertEquals(VScreenOverlayAppearance.MIN_PREVIEW_HEIGHT_DP, below)
        assertEquals(VScreenOverlayAppearance.MAX_PREVIEW_HEIGHT_DP, above)
    }

    @Test
    fun `opacity clamped to configured range`() {
        assertEquals(
            VScreenOverlayAppearance.MIN_OPACITY,
            VScreenOverlayGeometry.clampOpacity(0.01f), 0.0f
        )
        assertEquals(
            VScreenOverlayAppearance.MAX_OPACITY,
            VScreenOverlayGeometry.clampOpacity(1.5f), 0.0f
        )
        assertEquals(0.85f, VScreenOverlayGeometry.clampOpacity(0.85f), 0.0f)
    }

    @Test
    fun `pinch scale grows size proportionally and stays within bounds`() {
        // 起始 220x360 dp，放大 1.5 倍 -> 330x540；高度越界被钳到 MAX 520
        val enlarged = VScreenOverlayGeometry.scaleSizeDp(220, 360, 1.5f)
        assertEquals(330, enlarged.widthDp)
        assertEquals(VScreenOverlayAppearance.MAX_PREVIEW_HEIGHT_DP, enlarged.heightDp)

        // 缩小 0.5 倍 -> 110x180；宽度/高度均越下界，钳到 MIN
        val shrunk = VScreenOverlayGeometry.scaleSizeDp(220, 360, 0.5f)
        assertEquals(VScreenOverlayAppearance.MIN_PREVIEW_WIDTH_DP, shrunk.widthDp)
        assertEquals(VScreenOverlayAppearance.MIN_PREVIEW_HEIGHT_DP, shrunk.heightDp)
    }

    @Test
    fun `invalid pinch factor falls back to original size`() {
        val zero = VScreenOverlayGeometry.scaleSizeDp(220, 360, 0f)
        val negative = VScreenOverlayGeometry.scaleSizeDp(220, 360, -2f)
        val nan = VScreenOverlayGeometry.scaleSizeDp(220, 360, Float.NaN)

        assertEquals(220, zero.widthDp)
        assertEquals(360, zero.heightDp)
        assertEquals(220, negative.widthDp)
        assertEquals(360, negative.heightDp)
        assertEquals(220, nan.widthDp)
        assertEquals(360, nan.heightDp)
    }

    @Test
    fun `position is clamped inside screen and below status bar`() {
        // 屏幕 1080x2280，窗口 300x400，顶部安全留白 48px
        val pos = VScreenOverlayGeometry.clampPosition(
            x = -100, y = -200,
            viewWidthPx = 300, viewHeightPx = 400,
            screenWidthPx = 1080, screenHeightPx = 2280,
            minTopPx = 48
        )
        assertEquals(0, pos.x)
        assertEquals(48, pos.y)

        val farRight = VScreenOverlayGeometry.clampPosition(
            x = 2000, y = 3000,
            viewWidthPx = 300, viewHeightPx = 400,
            screenWidthPx = 1080, screenHeightPx = 2280,
            minTopPx = 48
        )
        assertEquals(780, farRight.x) // 1080 - 300
        assertEquals(1880, farRight.y) // 2280 - 400
    }

    @Test
    fun `restore stored position returns null when unremembered`() {
        assertNull(
            VScreenOverlayGeometry.restorePosition(
                storedX = -1, storedY = -1,
                viewWidthPx = 300, viewHeightPx = 400,
                screenWidthPx = 1080, screenHeightPx = 2280, minTopPx = 48
            )
        )
    }

    @Test
    fun `restore stored dirty coordinate is reclamped to current screen`() {
        val restored = VScreenOverlayGeometry.restorePosition(
            storedX = 5000, storedY = 5000,
            viewWidthPx = 300, viewHeightPx = 400,
            screenWidthPx = 1080, screenHeightPx = 2280, minTopPx = 48
        )
        assertEquals(780, restored!!.x)
        assertEquals(1880, restored.y)
    }

    @Test
    fun `dp and px conversion round trip under density`() {
        val density = 2.75f
        val px = VScreenOverlayGeometry.dpToPx(160, density)
        val back = VScreenOverlayGeometry.pxToDp(px, density)
        assertEquals(160, back)
        assertTrue(px > 0)
    }

    @Test
    fun `density non positive falls back to one`() {
        assertEquals(20, VScreenOverlayGeometry.dpToPx(20, 0f))
        assertEquals(20, VScreenOverlayGeometry.pxToDp(20, -1f))
    }

    @Test
    fun `drag threshold decides active drag`() {
        assertTrue(
            VScreenOverlayGeometry.hasDragged(
                startRawX = 100f, startRawY = 100f,
                currentRawX = 105f, currentRawY = 105f,
                thresholdPx = 8
            )
        )
        assertEquals(
            false,
            VScreenOverlayGeometry.hasDragged(
                startRawX = 100f, startRawY = 100f,
                currentRawX = 101f, currentRawY = 101f,
                thresholdPx = 8
            )
        )
    }

    @Test
    fun `pinch scale guards near zero start distance`() {
        assertEquals(1f, VScreenOverlayGeometry.pinchScale(50f, 2f, minStartDistancePx = 10f), 0.0f)
        assertEquals(2f, VScreenOverlayGeometry.pinchScale(60f, 30f, minStartDistancePx = 10f), 0.0f)
    }
}
