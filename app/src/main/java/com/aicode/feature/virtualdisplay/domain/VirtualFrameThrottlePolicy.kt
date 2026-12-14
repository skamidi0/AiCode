package com.aicode.feature.virtualdisplay.domain

/**
 * 预览帧节流规则：收起态默认降低帧率，展开或用户接管时提高刷新频率。
 *
 * 本策略只做时间窗口计算，不持有 HandlerThread、ImageReader 或 Bitmap；帧生产线程由资源层接入。
 */
data class VirtualFrameThrottlePolicy(
    val collapsedIntervalMs: Long,
    val expandedIntervalMs: Long,
    val nowMs: Long,
    val lastFrameAtMs: Long,
    val controlling: Boolean,
    val expanded: Boolean,
) {
    val effectiveIntervalMs: Long
        get() = if (expanded || controlling) expandedIntervalMs else collapsedIntervalMs

    fun shouldPublish(): Boolean = nowMs - lastFrameAtMs >= effectiveIntervalMs

    fun nextDueAtMs(nowMs: Long): Long =
        (lastFrameAtMs + effectiveIntervalMs).coerceAtLeast(nowMs)

    companion object {
        const val COLLAPSED_INTERVAL_MS = 160L
        const val EXPANDED_INTERVAL_MS = 34L
    }
}
