package com.aicode.feature.loghunter.common

import org.json.JSONObject

/**
 * 条件记录规则（F4「条件断点」）。
 *
 * 在 LogEngine.submit 提交前求值：**所有启用的规则都命中（AND）才记录**，
 * 任一不命中即丢弃——与调试器条件断点「条件为真才停下」语义一致。
 * force 事件（崩溃 / 规则包业务事件 / 注入版启动信息）不受条件约束。
 *
 * 典型用法：
 * · 只记参数里带 userId=12345 的调用 → key=params, op=contains, value=userId=12345
 * · 只记返回 null 的                → key=result, op=equals,  value=null
 * · 只记抛异常的                    → key=throwable, op=notEmpty
 * · 只记耗时超过 500ms 的           → key=cost, op=numGt, value=500
 * · 只记第 2 个参数包含 abc 的      → key=params, paramIndex=2, op=contains, value=abc
 */
data class CondRule(
    /** 匹配对象，取值见 KEYS */
    var key: String = KEY_PARAMS,
    /**
     * 仅 key=params 时有效：>0 表示只匹配第 N 个参数（1 起，0 = 整个参数串）。
     * 注意：参数按渲染后的文本以「, 」分隔取第 N 个，参数自身含「, 」时可能对不齐。
     */
    var paramIndex: Int = 0,
    /** 运算符，取值见 OPS */
    var op: String = OP_CONTAINS,
    /** 比较值（notEmpty / empty 运算符下忽略） */
    var value: String = "",
    var enabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key)
        put("paramIndex", paramIndex)
        put("op", op)
        put("value", value)
        put("enabled", enabled)
    }

    /** 一行人类可读摘要（规则列表用） */
    fun summary(): String {
        val k = KEY_LABELS[key] ?: key
        val o = OP_LABELS[op] ?: op
        val target = if (key == KEY_PARAMS && paramIndex > 0) "第 $paramIndex 个参数" else k
        return when (op) {
            OP_NOT_EMPTY, OP_EMPTY -> "$target $o"
            else -> "$target $o \"$value\""
        }
    }

    companion object {
        const val KEY_PARAMS = "params"
        const val KEY_RESULT = "result"
        const val KEY_THROWABLE = "throwable"
        const val KEY_CLASS = "className"
        const val KEY_METHOD = "methodName"
        const val KEY_LEVEL = "level"
        const val KEY_KIND = "kind"
        const val KEY_COST = "cost"
        const val KEY_THREAD = "thread"
        const val KEY_PKG = "pkg"

        const val OP_CONTAINS = "contains"
        const val OP_NOT_CONTAINS = "notContains"
        const val OP_EQUALS = "equals"
        const val OP_NOT_EQUALS = "notEquals"
        const val OP_STARTS = "startsWith"
        const val OP_ENDS = "endsWith"
        const val OP_REGEX = "regex"
        const val OP_NOT_EMPTY = "notEmpty"
        const val OP_EMPTY = "empty"
        const val OP_NUM_GT = "numGt"
        const val OP_NUM_LT = "numLt"
        const val OP_NUM_EQ = "numEq"

        /** UI 用的匹配对象清单（值为内部 key） */
        val KEYS = listOf(KEY_PARAMS, KEY_RESULT, KEY_THROWABLE, KEY_CLASS, KEY_METHOD,
            KEY_LEVEL, KEY_KIND, KEY_COST, KEY_THREAD, KEY_PKG)

        /** UI 用的运算符清单 */
        val OPS = listOf(OP_CONTAINS, OP_NOT_CONTAINS, OP_EQUALS, OP_NOT_EQUALS,
            OP_STARTS, OP_ENDS, OP_REGEX, OP_NOT_EMPTY, OP_EMPTY,
            OP_NUM_GT, OP_NUM_LT, OP_NUM_EQ)

        val KEY_LABELS = mapOf(
            KEY_PARAMS to "参数", KEY_RESULT to "返回值", KEY_THROWABLE to "异常",
            KEY_CLASS to "类名", KEY_METHOD to "方法名", KEY_LEVEL to "级别",
            KEY_KIND to "记录类型", KEY_COST to "耗时(ms)", KEY_THREAD to "线程名",
            KEY_PKG to "包名"
        )

        val OP_LABELS = mapOf(
            OP_CONTAINS to "包含", OP_NOT_CONTAINS to "不包含",
            OP_EQUALS to "等于", OP_NOT_EQUALS to "不等于",
            OP_STARTS to "开头是", OP_ENDS to "结尾是",
            OP_REGEX to "匹配正则", OP_NOT_EMPTY to "非空", OP_EMPTY to "为空",
            OP_NUM_GT to "数值大于", OP_NUM_LT to "数值小于", OP_NUM_EQ to "数值等于"
        )

        fun fromJson(o: JSONObject): CondRule = CondRule(
            key = o.str("key", KEY_PARAMS),
            paramIndex = o.optInt("paramIndex", 0),
            op = o.str("op", OP_CONTAINS),
            value = o.str("value", ""),
            enabled = o.optBoolean("enabled", true)
        )

        /** 字段级回滚：编辑器取消时把备份写回原对象（data class 的 copy 是整体替换，这里是就地恢复） */
        fun copyInto(target: CondRule, o: CondRule) {
            target.key = o.key
            target.paramIndex = o.paramIndex
            target.op = o.op
            target.value = o.value
            target.enabled = o.enabled
        }
    }
}
