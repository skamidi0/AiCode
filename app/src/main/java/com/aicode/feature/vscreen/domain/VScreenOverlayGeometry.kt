package com.aicode.feature.vscreen.domain

import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 悬浮窗手势与布局相关的纯函数集合。
 *
 * 本对象刻意不引用任何 Android Framework 类型（View、MotionEvent、DisplayMetrics 等），
 * 所有输入输出都使用原始 Int / Float / Double，便于在 JVM 单测中覆盖：
 * 缩放比例夹取、窗口宽高边界钳制、位置钳制、dp↔px 换算、拖动起点阈值判定。
 *
 * 服务层（`VScreenFloatingService`）只负责把 MotionEvent、density、屏幕像素边界喂进来，
 * 手势结果与边界合法性都在这里计算，避免状态机与夹取规则散落在触摸回调里。
 */
object VScreenOverlayGeometry {

    // ---------------------------------------------------------------------
    // 尺寸夹取：宽度 dp、高度 dp、透明度
    // ---------------------------------------------------------------------

    /** 把候选宽度 dp 夹取到 [VScreenOverlayAppearance.MIN_PREVIEW_WIDTH_DP, MAX_PREVIEW_WIDTH_DP]。 */
    fun clampWidthDp(candidate: Int): Int =
        candidate.coerceIn(
            VScreenOverlayAppearance.MIN_PREVIEW_WIDTH_DP,
            VScreenOverlayAppearance.MAX_PREVIEW_WIDTH_DP
        )

    /** 把候选高度 dp 夹取到 [VScreenOverlayAppearance.MIN_PREVIEW_HEIGHT_DP, MAX_PREVIEW_HEIGHT_DP]。 */
    fun clampHeightDp(candidate: Int): Int =
        candidate.coerceIn(
            VScreenOverlayAppearance.MIN_PREVIEW_HEIGHT_DP,
            VScreenOverlayAppearance.MAX_PREVIEW_HEIGHT_DP
        )

    /** 把候选透明度夹取到 [VScreenOverlayAppearance.MIN_OPACITY, MAX_OPACITY]。 */
    fun clampOpacity(candidate: Float): Float =
        candidate.coerceIn(
            VScreenOverlayAppearance.MIN_OPACITY,
            VScreenOverlayAppearance.MAX_OPACITY
        )

    /**
     * 捏合缩放后计算目标宽高 dp。
     *
     * @param startWidthDp 手势开始时记录的窗口宽度 dp
     * @param startHeightDp 手势开始时记录的窗口高度 dp
     * @param scaleFactor 当前双指间距 / 手势开始时双指间距；<= 0 视为非法并返回 1f
     * @param lockAspectRatio 是否锁定宽高比例（首期不强制锁，保留参数以便后续切换）
     * @return 已分别夹取到上下限内的宽高 dp；越界时不允许突破 MIN/MAX
     */
    fun scaleSizeDp(
        startWidthDp: Int,
        startHeightDp: Int,
        scaleFactor: Float,
        lockAspectRatio: Boolean = false
    ): SizeDp {
        val safeScale = if (scaleFactor.isFinite() && scaleFactor > 0f) scaleFactor else 1f
        var rawWidth = startWidthDp * safeScale
        var rawHeight = startHeightDp * safeScale
        if (lockAspectRatio) {
            // 若锁定比例，以宽度缩放为准，高度跟随；夹取时仍分别独立封顶/封底。
            rawHeight = startHeightDp * safeScale
        }
        val width = clampWidthDp(rawWidth.roundToInt())
        val height = clampHeightDp(rawHeight.roundToInt())
        return SizeDp(width, height)
    }

    // ---------------------------------------------------------------------
    // 位置钳制：左上角 x/y（px，WindowManager.LayoutParams.x/y 坐标系）
    // ---------------------------------------------------------------------

    /**
     * 钳制悬浮窗左上角位置。
     *
     * 规则（与 `AgentOverlayService.clampOverlayPosition` 对齐）：
     * - x ∈ [0, screenWidthPx - viewWidthPx]；窗口比屏幕宽时退化为 0。
     * - y ∈ [minTopPx, screenHeightPx - viewHeightPx]；窗口比可视区高时退化为 minTopPx。
     * - `minTopPx` 即状态栏/刘海安全 inset 之下的顶部留白，悬浮窗不允许压到状态栏。
     *
     * @return 钳制后的坐标；非法历史坐标（如 -1 的未记忆值）由调用方在恢复阶段另行处理。
     */
    fun clampPosition(
        x: Int,
        y: Int,
        viewWidthPx: Int,
        viewHeightPx: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        minTopPx: Int
    ): PositionPx {
        val maxX = (screenWidthPx - viewWidthPx).coerceAtLeast(0)
        val maxY = (screenHeightPx - viewHeightPx).coerceAtLeast(minTopPx)
        val clampedX = x.coerceIn(0, maxX)
        val clampedY = y.coerceIn(minTopPx, maxY)
        return PositionPx(clampedX, clampedY)
    }

    /**
     * 恢复历史记忆坐标时的夹取：历史值为 [VScreenOverlayAppearance] 约定的 `-1`（未记忆）时
     * 返回 `null`，由服务层落到默认起始位置；其余值按当前屏幕边界再次夹取，避免历史屏幕尺寸
     * 或非法脏数据把窗口推出屏外。
     */
    fun restorePosition(
        storedX: Int,
        storedY: Int,
        viewWidthPx: Int,
        viewHeightPx: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        minTopPx: Int
    ): PositionPx? {
        if (storedX < 0 || storedY < 0) return null
        return clampPosition(
            x = storedX,
            y = storedY,
            viewWidthPx = viewWidthPx,
            viewHeightPx = viewHeightPx,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            minTopPx = minTopPx
        )
    }

    // ---------------------------------------------------------------------
    // dp ↔ px 换算
    // ---------------------------------------------------------------------

    /** dp → px（四舍五入）；density <= 0 时按 1f 兜底。 */
    fun dpToPx(dp: Int, density: Float): Int {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        return (dp * safeDensity).roundToInt()
    }

    /** px → dp（四舍五入）；density <= 0 时按 1f 兜底。 */
    fun pxToDp(px: Int, density: Float): Int {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        return (px / safeDensity).roundToInt()
    }

    // ---------------------------------------------------------------------
    // 手势起点状态判定
    // ---------------------------------------------------------------------

    /**
     * 单指拖动是否越过点击/拖动阈值。
     *
     * @param startRawX 按下时记录的 rawX
     * @param startRawY 按下时记录的 rawY
     * @param currentRawX 当前 MOVE 事件 rawX
     * @param currentRawY 当前 MOVE 事件 rawY
     * @param thresholdPx 拖动阈值（px）；位移曼哈顿距离超过该值才进入拖动态
     */
    fun hasDragged(
        startRawX: Float,
        startRawY: Float,
        currentRawX: Float,
        currentRawY: Float,
        thresholdPx: Int
    ): Boolean {
        val dx = currentRawX - startRawX
        val dy = currentRawY - startRawY
        return (kotlin.math.abs(dx) + kotlin.math.abs(dy)) > thresholdPx
    }

    /** 双指间距（欧氏距离，px）；pointer 数量不足时返回 0。 */
    fun pointerDistance(
        x1: Float, y1: Float,
        x2: Float, y2: Float
    ): Float = hypot(x2 - x1, y2 - y1)

    /**
     * 捏合比例 = 当前间距 / 起始间距；起始间距过小（小于 [minStartDistancePx]，多指刚贴合）时
     * 返回 1f，避免分母接近 0 导致缩放爆炸。
     */
    fun pinchScale(
        currentDistancePx: Float,
        startDistancePx: Float,
        minStartDistancePx: Float
    ): Float {
        if (!currentDistancePx.isFinite() || !startDistancePx.isFinite()) return 1f
        if (startDistancePx < minStartDistancePx) return 1f
        return currentDistancePx / startDistancePx
    }

    /** 尺寸结果（dp）。 */
    data class SizeDp(val widthDp: Int, val heightDp: Int)

    /** 位置结果（px，窗口左上角）。 */
    data class PositionPx(val x: Int, val y: Int)
}
