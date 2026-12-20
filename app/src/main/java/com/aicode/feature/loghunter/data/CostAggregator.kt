package com.aicode.feature.loghunter.data

import com.aicode.feature.loghunter.common.LogRecord
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder

/**
 * F3：方法耗时聚合器（线程安全）。
 *
 * 定位：[CallGraph.hotspots] 此前只有「次数 + 总耗时」，看不出分布——
 * 总耗时高可能是一次偶发卡顿，也可能真的每次都慢。本聚合器补上
 * 均值 / 最大值 / P50 / P90 / P99，让「慢」有量化定义。
 *
 * 设计：
 * - 计数器用 LongAdder / AtomicLong（多线程喂入不丢计数）；
 * - 每个方法保留**最近 N 个样本**（有界，防止长跑会话把内存吃穿），
 *   分位数基于样本计算——样本之外的极值由 maxMs 兜底表达；
 * - 零 Hook 侧改动：数据来源就是 LogRecord.costMs，主程序侧批量构建
 *   （[from]），也可实时喂入（[add]）。
 */
class CostAggregator(private val maxSamplesPerKey: Int = 256) {

    /** 单个方法的聚合结果 */
    data class MethodCost(
        val key: String,
        val count: Long,
        val totalMs: Long,
        val avgMs: Long,
        val maxMs: Long,
        val p50Ms: Long,
        val p90Ms: Long,
        val p99Ms: Long
    )

    private class Slot(private val cap: Int) {
        val count = LongAdder()
        val total = LongAdder()
        val max = AtomicLong(0)
        val samples: MutableList<Long> = Collections.synchronizedList(ArrayList<Long>())

        fun add(ms: Long) {
            count.increment()
            total.add(ms)
            max.accumulateAndGet(ms) { a, b -> if (b > a) b else a }
            synchronized(samples) {
                if (samples.size < cap) samples.add(ms)
                else {
                    // 有界环形语义：丢掉最旧的，保留最近 cap 个
                    samples.removeAt(0)
                    samples.add(ms)
                }
            }
        }

        fun snapshotSorted(): List<Long> = synchronized(samples) { samples.sorted() }
    }

    private var cap = maxSamplesPerKey.coerceIn(16, 4096)
    private val slots = ConcurrentHashMap<String, Slot>()

    /** 喂入一次调用耗时（负值=未记录耗时，忽略） */
    fun add(className: String, methodName: String, costMs: Long) {
        if (costMs < 0) return
        val key = "${className.substringAfterLast('.')}.$methodName"
        slots.getOrPut(key) { Slot(cap) }.add(costMs)
    }

    /** 喂入一条记录 */
    fun add(rec: LogRecord) = add(rec.className, rec.methodName, rec.costMs)

    /** 汇总快照：按总耗时降序，取前 [top] 个 */
    fun snapshot(top: Int = 20): List<MethodCost> {
        val out = ArrayList<MethodCost>(slots.size)
        slots.forEach { (key, s) ->
            val n = s.count.sum()
            val total = s.total.sum()
            val sorted = s.snapshotSorted()
            out.add(
                MethodCost(
                    key = key,
                    count = n,
                    totalMs = total,
                    avgMs = if (n > 0) total / n else 0,
                    maxMs = s.max.get(),
                    p50Ms = percentile(sorted, 0.50),
                    p90Ms = percentile(sorted, 0.90),
                    p99Ms = percentile(sorted, 0.99)
                )
            )
        }
        return out.sortedByDescending { it.totalMs }.take(top.coerceAtLeast(1))
    }

    /** 最近秩（nearest-rank）分位数：p=0.99 取第 99% 位置的样本值 */
    private fun percentile(sorted: List<Long>, p: Double): Long {
        if (sorted.isEmpty()) return 0
        val idx = Math.ceil(p * sorted.size).toInt().coerceIn(1, sorted.size) - 1
        return sorted[idx]
    }

    companion object {
        /** 从一批记录构建（主程序侧热点分析用） */
        fun from(records: List<LogRecord>): CostAggregator =
            CostAggregator().apply { records.forEach { add(it) } }
    }
}
