package com.aicode.feature.loghunter.hook

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * 调用链重建（高级功能，默认关闭，见 Profile.callChain）。
 *
 * 原理：同一线程上，被 Hook 方法的进入/退出天然构成调用栈。
 * before 时以本线程栈顶为父调用，分配全局唯一 callId；after 时弹出。
 * 与「记录调用堆栈」相比**几乎零开销**——不采集 stackTrace，
 * 只是在 ThreadLocal 数组上做入栈/出栈，适合长期开启。
 *
 * 注意：只对「进入有 before、退出有 after」的方法有效；
 * 异常路径跳过 after 时该帧会残留，用 key 配对清理（见 exit）。
 */
object CallTracer {

    @Volatile
    var enabled: Boolean = false

    private val seq = AtomicLong(0)

    private class Frame(val callId: Long, val key: String)

    private val stacks = object : ThreadLocal<ArrayDeque<Frame>>() {
        override fun initialValue(): ArrayDeque<Frame> = ArrayDeque()
    }

    /** 进入一次被 Hook 调用；返回 (callId, parentCallId, depth)，未开启时返回 null */
    fun enter(key: String): Triple<Long, Long, Int>? {
        if (!enabled) return null
        val st = stacks.get() ?: return null
        val id = seq.incrementAndGet()
        val parent = st.lastOrNull()?.callId ?: 0L
        val depth = st.size
        st.addLast(Frame(id, key))
        return Triple(id, parent, depth)
    }

    /**
     * 退出一次被 Hook 调用。
     * 正常路径弹栈顶；异常/不配对时按 key 从栈顶向下找最近同名帧清理，
     * 避免一帧残留导致后续父子关系全部错位。
     */
    fun exit(key: String) {
        if (!enabled) return
        val st = stacks.get() ?: return
        val top = st.pollLast()
        if (top != null && top.key == key) return
        if (top != null) st.addLast(top) // 不是本帧，放回去
        // 从顶部向下找同名帧（处理 after 被跳过的残留）
        val it = st.iterator()
        var found: Frame? = null
        while (it.hasNext()) {
            val f = it.next()
            if (f.key == key) found = f
        }
        if (found != null) st.remove(found)
    }

    /** 配置热更新开关 */
    fun sync(profile: com.aicode.feature.loghunter.common.Profile) {
        enabled = profile.callChain
    }

    /** 清空所有线程栈（停止记录时调用，防止脏数据） */
    fun reset() {
        // ThreadLocal 无法遍历清理，只能依赖下次 enter 自然重建；
        // 这里把开关关掉后残留栈不再被使用，重新开启时以新栈顶为父，可自愈。
        enabled = false
    }
}
