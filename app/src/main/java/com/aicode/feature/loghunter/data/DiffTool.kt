package com.aicode.feature.loghunter.data

import com.aicode.feature.loghunter.common.LogRecord

/**
 * 双 run 对比（高级功能）。
 *
 * 场景：同一操作跑两遍（改前/改后、开功能/关功能），想知道行为差异。
 * 做法：把两遍的日志各导出一次，在这里按「方法签名」维度对比——
 * 输出「仅第一次有」「仅第二次有」「两次都有」三类，以及参数不同的条目数。
 * 基于 key 集合对比而不是逐字符 diff，是因为日志体量大、时间戳必然不同，
 * 用户真正关心的是「哪些调用出现了/消失了」。
 */
object DiffTool {

    data class Result(
        val onlyA: List<String>,
        val onlyB: List<String>,
        val both: List<String>,
        val paramDiff: List<String>,
        val countA: Int,
        val countB: Int
    ) {
        fun summary(): String = buildString {
            append("第一次：$countA 条 / 第二次：$countB 条\n")
            append("仅第一次有（${onlyA.size}）：\n")
            onlyA.take(50).forEach { append("  - $it\n") }
            if (onlyA.size > 50) append("  …其余 ${onlyA.size - 50} 个省略\n")
            append("仅第二次有（${onlyB.size}）：\n")
            onlyB.take(50).forEach { append("  + $it\n") }
            if (onlyB.size > 50) append("  …其余 ${onlyB.size - 50} 个省略\n")
            append("参数不同的共有调用（${paramDiff.size}）：\n")
            paramDiff.take(30).forEach { append("  ~ $it\n") }
            if (paramDiff.size > 30) append("  …其余 ${paramDiff.size - 30} 个省略\n")
        }
    }

    /** 对比两个日志集 */
    fun compare(a: List<LogRecord>, b: List<LogRecord>): Result {
        val ka = a.groupBy { it.key() }
        val kb = b.groupBy { it.key() }
        val onlyA = ka.keys - kb.keys
        val onlyB = kb.keys - ka.keys
        val both = ka.keys intersect kb.keys
        // 共有调用里参数文本不同的（提示行为变化）
        val paramDiff = both.filter { k ->
            val pa = ka[k]?.map { it.params }?.toSet() ?: emptySet()
            val pb = kb[k]?.map { it.params }?.toSet() ?: emptySet()
            pa != pb
        }
        return Result(
            onlyA.sorted(), onlyB.sorted(), both.sorted(),
            paramDiff.sorted(), a.size, b.size
        )
    }

    /**
     * 从导出文本还原记录集（只取 key 与 params，够对比用）。
     * 文本格式为 format() 输出，没有结构化字段时退化为按「类.方法」行解析。
     */
    fun fromPlainText(text: String): List<LogRecord> {
        val out = ArrayList<LogRecord>()
        text.split('\n').forEach { line ->
            // 默认格式第二行是「类名 -> 方法名」
            val m = Regex("^([\\w.$]+)\\s*->\\s*([\\w.$<>]+)").find(line.trim()) ?: return@forEach
            out.add(
                LogRecord(
                    className = m.groupValues[1],
                    methodName = m.groupValues[2],
                    params = line.trim()
                )
            )
        }
        return out
    }
}
