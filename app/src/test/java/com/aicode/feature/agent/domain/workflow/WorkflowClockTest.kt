package com.aicode.feature.agent.domain.workflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审计 §4-5：可注入时钟契约。测试用 fake 推进时间驱动时长护栏；
 * 生产默认 [WorkflowClock.SystemDefault] 委托系统时钟，不在纯 JVM 单测中直接调用。
 */
class WorkflowClockTest {

    private class FakeClock(var wall: Long, var elapsed: Long) : WorkflowClock {
        override fun nowMs(): Long = wall
        override fun elapsedRealtimeMs(): Long = elapsed
        fun advance(delta: Long) {
            wall += delta
            elapsed += delta
        }
    }

    @Test
    fun fakeClockReturnsConfiguredValuesAndAdvances() {
        val clock = FakeClock(1_000L, 2_000L)
        assertEquals(1_000L, clock.nowMs())
        assertEquals(2_000L, clock.elapsedRealtimeMs())
        clock.advance(500L)
        assertEquals(1_500L, clock.nowMs())
        assertEquals(2_500L, clock.elapsedRealtimeMs())
    }

    @Test
    fun systemDefaultIsDeclaredAsDefaultImplementation() {
        // 仅校验默认实现存在且类型可赋值；系统读数不在纯 JVM 单测中断言。
        val clock: WorkflowClock = WorkflowClock.SystemDefault
        assertTrue(clock === WorkflowClock.SystemDefault)
    }
}
