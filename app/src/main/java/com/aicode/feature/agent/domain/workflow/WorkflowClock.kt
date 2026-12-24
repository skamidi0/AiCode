package com.aicode.feature.agent.domain.workflow

import android.os.SystemClock

/**
 * 工作流时钟抽象（审计 §4-5）。
 *
 * 生产默认实现包装 `System.currentTimeMillis()` / `SystemClock.elapsedRealtime()`，
 * 保持既有行为；测试可注入可控时钟驱动时长护栏（BUDGET_EXCEEDED）分支。
 * 不引入其他 Android / Room 依赖，便于 JVM 单测。
 */
interface WorkflowClock {
    /** Wall-clock epoch 毫秒（与既有 `System.currentTimeMillis()` 口径一致）。 */
    fun nowMs(): Long

    /** 单调时钟毫秒（与既有 `SystemClock.elapsedRealtime()` 口径一致）。 */
    fun elapsedRealtimeMs(): Long

    /** 生产默认实现：直接委托系统时钟。 */
    object SystemDefault : WorkflowClock {
        override fun nowMs(): Long = System.currentTimeMillis()
        override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
    }
}
