package com.aicode.feature.vscreen.domain

import kotlin.math.roundToInt

/** 二维浮点坐标点；坐标系约定与 Android 屏幕一致，原点在左上。 */
data class VScreenPoint(val x: Float, val y: Float) {
    fun toIntPair(): Pair<Int, Int> = x.roundToInt() to y.roundToInt()
}

/** 矩形（左上角 + 宽高），用于 Letterbox 留白计算。 */
data class VScreenRect(val x: Float, val y: Float, val width: Float, val height: Float)

/**
 * 虚拟屏帧坐标 ↔ 输入坐标的纯函数映射（旋转 + Letterbox 等比缩放）。
 *
 * 本对象不持有任何 Android 状态，便于 JVM 单测覆盖正反算：
 * 1. [frameToInput]：Bitmap 物理像素 → 预览视图/输入逻辑坐标；
 * 2. [inputToFrame]：输入逻辑坐标 → Bitmap 物理像素；两者互为逆运算。
 *
 * 旋转角只接受 0 / 90 / 180 / 270（度，顺时针），其他值按 0 处理并由调用方在参数层报错。
 */
object VScreenGeometry {

    private val SUPPORTED_ROTATIONS = setOf(0, 90, 180, 270)

    /** 旋转后的逻辑尺寸；横竖屏互换仅发生在 90 / 270。 */
    fun logicalSize(frameWidth: Int, frameHeight: Int, rotation: Int): Pair<Int, Int> {
        val rot = normalizeRotation(rotation)
        return if (rot == 90 || rot == 270) frameHeight to frameWidth else frameWidth to frameHeight
    }

    /** 内容等比放入预览视图后的矩形（居中 Letterbox）。 */
    fun letterboxRect(
        contentWidth: Int,
        contentHeight: Int,
        viewWidth: Int,
        viewHeight: Int
    ): VScreenRect {
        if (contentWidth <= 0 || contentHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) {
            return VScreenRect(0f, 0f, 0f, 0f)
        }
        val scale = minOf(viewWidth.toFloat() / contentWidth, viewHeight.toFloat() / contentHeight)
        val w = contentWidth * scale
        val h = contentHeight * scale
        return VScreenRect(
            x = (viewWidth - w) / 2f,
            y = (viewHeight - h) / 2f,
            width = w,
            height = h
        )
    }

    /** 物理帧坐标 → 预览视图（输入逻辑）坐标。 */
    fun frameToInput(
        frameX: Float,
        frameY: Float,
        frameWidth: Int,
        frameHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
        rotation: Int
    ): VScreenPoint {
        val rot = normalizeRotation(rotation)
        val (logicalW, logicalH) = logicalSize(frameWidth, frameHeight, rot)
        val rotated = rotatePhysicalToLogical(frameX, frameY, frameWidth, frameHeight, rot)
        val box = letterboxRect(logicalW, logicalH, viewWidth, viewHeight)
        val scale = if (box.width > 0 && logicalW > 0) box.width / logicalW else 1f
        return VScreenPoint(
            x = box.x + rotated.x * scale,
            y = box.y + rotated.y * scale
        )
    }

    /** 预览视图（输入逻辑）坐标 → 物理帧坐标；与 [frameToInput] 互为逆运算。 */
    fun inputToFrame(
        viewX: Float,
        viewY: Float,
        frameWidth: Int,
        frameHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
        rotation: Int
    ): VScreenPoint {
        val rot = normalizeRotation(rotation)
        val (logicalW, logicalH) = logicalSize(frameWidth, frameHeight, rot)
        val box = letterboxRect(logicalW, logicalH, viewWidth, viewHeight)
        val scale = if (box.width > 0 && logicalW > 0) box.width / logicalW else 1f
        val logicalX = if (scale > 0f) (viewX - box.x) / scale else 0f
        val logicalY = if (scale > 0f) (viewY - box.y) / scale else 0f
        val rotated = rotateLogicalToPhysical(logicalX, logicalY, frameWidth, frameHeight, rot)
        return VScreenPoint(
            x = rotated.x.coerceIn(0f, frameWidth.toFloat()),
            y = rotated.y.coerceIn(0f, frameHeight.toFloat())
        )
    }

    internal fun rotatePhysicalToLogical(
        x: Float,
        y: Float,
        frameWidth: Int,
        frameHeight: Int,
        rotation: Int
    ): VScreenPoint = when (normalizeRotation(rotation)) {
        90 -> VScreenPoint(y, frameWidth - x)
        180 -> VScreenPoint(frameWidth - x, frameHeight - y)
        270 -> VScreenPoint(frameHeight - y, x)
        else -> VScreenPoint(x, y)
    }

    internal fun rotateLogicalToPhysical(
        x: Float,
        y: Float,
        frameWidth: Int,
        frameHeight: Int,
        rotation: Int
    ): VScreenPoint = when (normalizeRotation(rotation)) {
        90 -> VScreenPoint(frameWidth - y, x)
        180 -> VScreenPoint(frameWidth - x, frameHeight - y)
        270 -> VScreenPoint(y, frameHeight - x)
        else -> VScreenPoint(x, y)
    }

    private fun normalizeRotation(rotation: Int): Int =
        if (rotation in SUPPORTED_ROTATIONS) rotation else 0
}
