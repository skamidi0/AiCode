package com.aicode.feature.loghunter.hook

import com.aicode.feature.loghunter.common.CondRule
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.LogRecord
import com.aicode.feature.loghunter.common.Profile

/**
 * 条件记录求值器（F4「条件断点」）。
 *
 * 在 LogEngine.submit 的最前端（脱敏 / 采样 / 限流 / 去重之前）求值：
 * 全部启用的规则都命中才放行，任一不命中即丢弃并计数。
 * 语义与调试器条件断点一致——条件为真才记录，把全量抓取的噪声压到个位数。
 *
 * 设计约束：
 * · 规则在 sync() 时预编译（正则只编译一次），求值路径零分配、零反射；
 * · 非法正则的规则整体跳过并记诊断，绝不让异常冒到 submit 把整批日志弄丢
 *   （P2-2 脱敏规则同款事故的预防）；
 * · force 事件（崩溃 / 业务事件）不走条件——关键记录必须必达。
 */
object Condition {

    /** 预编译后的规则 */
    private class Compiled(val rule: CondRule, val regex: Regex?)

    @Volatile
    private var rules: List<Compiled> = emptyList()

    @Volatile
    var enabled: Boolean = false
        private set

    /** 被条件丢弃的记录数（面板 / 诊断可展示） */
    private val droppedCounter = java.util.concurrent.atomic.AtomicLong(0)

    val dropped: Long get() = droppedCounter.get()

    /** 配置热更新 */
    fun sync(p: Profile) {
        val compiled = ArrayList<Compiled>(p.conditionRules.size)
        p.conditionRules.forEach { r ->
            if (!r.enabled) return@forEach
            // notEmpty / empty 不需要比较值；其余运算符 value 为空视为规则未配置完成，跳过
            if (r.op != CondRule.OP_NOT_EMPTY && r.op != CondRule.OP_EMPTY && r.value.isEmpty()) return@forEach
            if (r.op == CondRule.OP_REGEX) {
                val re = runCatching { Regex(r.value) }.getOrNull()
                if (re == null) {
                    HookEnv.diag("条件记录：正则语法错误，已跳过该规则（${r.value}）")
                    return@forEach
                }
                compiled.add(Compiled(r, re))
            } else {
                compiled.add(Compiled(r, null))
            }
        }
        rules = compiled
        enabled = compiled.isNotEmpty()
    }

    /** 全部命中才返回 true；无启用规则时恒 true（不拦任何记录） */
    fun hit(rec: LogRecord): Boolean {
        if (!enabled) return true
        for (c in rules) {
            if (!match(c, rec)) return false
        }
        return true
    }

    fun noteDropped() = droppedCounter.incrementAndGet()

    private fun match(c: Compiled, rec: LogRecord): Boolean {
        val r = c.rule
        val subject = subjectOf(r, rec)
        return when (r.op) {
            CondRule.OP_NOT_EMPTY -> subject.isNotEmpty()
            CondRule.OP_EMPTY -> subject.isEmpty()
            CondRule.OP_CONTAINS -> subject.contains(r.value)
            CondRule.OP_NOT_CONTAINS -> !subject.contains(r.value)
            CondRule.OP_EQUALS -> subject == r.value
            CondRule.OP_NOT_EQUALS -> subject != r.value
            CondRule.OP_STARTS -> subject.startsWith(r.value)
            CondRule.OP_ENDS -> subject.endsWith(r.value)
            CondRule.OP_REGEX -> c.regex?.containsMatchIn(subject) == true
            CondRule.OP_NUM_GT -> numOf(subject)?.let { it > numValue(r) } == true
            CondRule.OP_NUM_LT -> numOf(subject)?.let { it < numValue(r) } == true
            CondRule.OP_NUM_EQ -> numOf(subject)?.let { it == numValue(r) } == true
            else -> true
        }
    }

    /** 按 key 取比较对象；paramIndex > 0 时按「, 」分隔取第 N 个参数 */
    private fun subjectOf(r: CondRule, rec: LogRecord): String {
        return when (r.key) {
            CondRule.KEY_PARAMS -> {
                if (r.paramIndex > 0) {
                    val parts = rec.params.split(", ")
                    parts.getOrNull(r.paramIndex - 1) ?: ""
                } else rec.params
            }
            CondRule.KEY_RESULT -> rec.result
            CondRule.KEY_THROWABLE -> rec.throwable
            CondRule.KEY_CLASS -> rec.className
            CondRule.KEY_METHOD -> rec.methodName
            CondRule.KEY_LEVEL -> rec.level
            CondRule.KEY_KIND -> rec.kind
            CondRule.KEY_COST -> if (rec.costMs >= 0) rec.costMs.toString() else ""
            CondRule.KEY_THREAD -> rec.thread
            CondRule.KEY_PKG -> rec.pkg.ifEmpty { Const.APP_NAME }
            else -> ""
        }
    }

    /** 从比较对象里解析数值（支持 "123"、"123ms"、"耗时 123" 等，取第一段数字） */
    private fun numOf(subject: String): Double? {
        val t = subject.trim()
        if (t.isEmpty()) return null
        t.toDoubleOrNull()?.let { return it }
        val m = Regex("-?\\d+(\\.\\d+)?").find(t) ?: return null
        return m.value.toDoubleOrNull()
    }

    private fun numValue(r: CondRule): Double {
        return r.value.trim().toDoubleOrNull() ?: 0.0
    }
}
