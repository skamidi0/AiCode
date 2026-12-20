package com.aicode.feature.loghunter.data

import com.aicode.feature.loghunter.common.LogRecord

/**
 * 调用链重建（主程序侧，配合 Hook 进程 CallTracer）。
 *
 * 输入是带 callId/parentCallId/depth 的 LogRecord 列表（同一线程内），
 * 输出按父子关系组织的调用树。没有链信息（callId=0）时退化为平铺分组，
 * 保证旧日志文件同样可用。
 */
object CallGraph {

    class Node(val rec: LogRecord) {
        val children = ArrayList<Node>()
        var selfMs: Long = rec.costMs.coerceAtLeast(0L)
    }

    /** 组装成一棵或多棵树（tid 不同的链互不相干） */
    fun build(records: List<LogRecord>): List<Node> {
        if (records.none { it.callId != 0L }) return emptyList()
        val byId = HashMap<Long, Node>()
        records.filter { it.callId != 0L }.forEach { byId[it.callId] = Node(it) }
        val roots = ArrayList<Node>()
        byId.values.forEach { n ->
            val parent = byId[n.rec.parentCallId]
            if (parent != null && parent !== n) parent.children.add(n) else roots.add(n)
        }
        // 按时间排序，保证展示顺序稳定
        roots.sortBy { it.rec.timeMs }
        roots.forEach { sortDeep(it) }
        return roots
    }

    private fun sortDeep(n: Node) {
        n.children.sortBy { it.rec.timeMs }
        n.children.forEach { sortDeep(it) }
    }

    /** 渲染为缩进文本（调用树视图用） */
    fun render(roots: List<Node>, format: (LogRecord) -> String): String {
        val sb = StringBuilder()
        roots.forEach { walk(it, 0, sb, format) }
        return sb.toString()
    }

    private fun walk(n: Node, depth: Int, sb: StringBuilder, format: (LogRecord) -> String) {
        val indent = "  ".repeat(depth.coerceAtMost(24))
        val arrow = if (depth == 0) "" else "└ "
        sb.append(indent).append(arrow).append(format(n.rec)).append('\n')
        n.children.forEach { walk(it, depth + 1, sb, format) }
    }

    /** 统计：每个方法的调用次数与总耗时（热点分析用；F3 起委托 [CostAggregator]） */
    fun hotspots(records: List<LogRecord>, top: Int = 20): List<Triple<String, Int, Long>> =
        CostAggregator.from(records).snapshot(top).map { Triple(it.key, it.count.toInt(), it.totalMs) }

    /**
     * F3：增强热点统计——在次数/总耗时之外给出均值、最大值与 P50/P90/P99 分位数，
     * 区分「偶发卡顿」与「每次都慢」。
     */
    fun hotspotReport(records: List<LogRecord>, top: Int = 20): List<CostAggregator.MethodCost> =
        CostAggregator.from(records).snapshot(top)
}
