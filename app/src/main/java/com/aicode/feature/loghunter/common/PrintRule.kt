package com.aicode.feature.loghunter.common

import org.json.JSONObject

/**
 * MT 管理器式「插桩打印」规则（同步自 MT 管理器「打印字符串」功能）。
 *
 * 作用对象是 **dexlib2 静态注入**（APK 离线注入 / 免框架通道）：在符合条件的
 * 代码位置插入打印指令，APP 运行到该位置时把上下文信息写进日志管道，
 * 典型用途是**字符串解密、密钥打印**。
 *
 * 三种功能：
 * · [FUNC_RETURN] 打印方法返回值——在调用现场捕获被调方法的返回值；
 * · [FUNC_PARAM] 打印方法参数——在调用现场打印传给被调方法的实参（可勾选第几个）；
 * · [FUNC_FIELD] 打印字段读写——在 iget/sget/iput/sput 现场打印字段值。
 *
 * 匹配选项（对应 MT 的「方法匹配选项」）：方法所在类 / 方法名 / 方法参数 / 方法返回值，
 * 每项既可「匹配任意值」（留空），也可按正则表达式，或按通配符（* 不跨包名分隔符、
 * ** 跨任意层级、! 前缀排除，与「注入范围」的类名过滤同语义）。
 */
data class PrintRule(
    var id: String = "",
    var enabled: Boolean = true,
    /** 功能：见 [PrintRules.FUNCS] */
    var func: String = PrintRules.FUNC_RETURN,
    // ===== 四个匹配项（留空 = 匹配任意值）=====
    var clsPattern: String = "",
    var namePattern: String = "",
    var argsPattern: String = "",
    var retPattern: String = "",
    // ===== 对应四项是否按正则解释（false = 通配符语义）=====
    var clsRegex: Boolean = false,
    var nameRegex: Boolean = false,
    var argsRegex: Boolean = false,
    var retRegex: Boolean = false,
    // ===== 指令类型匹配（RETURN / PARAM 有意义）：匹配哪些 invoke 指令 =====
    var matchVirtual: Boolean = true,
    var matchStatic: Boolean = true,
    var matchDirect: Boolean = true,
    // ===== PARAM：打印第几个参数（1 起；空 = 全部）=====
    var paramIndexes: List<Int> = emptyList(),
    // ===== FIELD：读 / 写 =====
    var fieldRead: Boolean = true,
    var fieldWrite: Boolean = true
) {
    init {
        if (id.isBlank()) id = java.util.UUID.randomUUID().toString().take(8)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("enabled", enabled)
        put("func", func)
        put("clsPattern", clsPattern)
        put("namePattern", namePattern)
        put("argsPattern", argsPattern)
        put("retPattern", retPattern)
        put("clsRegex", clsRegex)
        put("nameRegex", nameRegex)
        put("argsRegex", argsRegex)
        put("retRegex", retRegex)
        put("matchVirtual", matchVirtual)
        put("matchStatic", matchStatic)
        put("matchDirect", matchDirect)
        put("paramIndexes", org.json.JSONArray().apply { paramIndexes.forEach { put(it) } })
        put("fieldRead", fieldRead)
        put("fieldWrite", fieldWrite)
    }

    companion object {
        fun fromJson(o: JSONObject): PrintRule = PrintRule(
            id = o.optString("id", ""),
            enabled = o.optBoolean("enabled", true),
            func = o.optString("func", PrintRules.FUNC_RETURN),
            clsPattern = o.optString("clsPattern", ""),
            namePattern = o.optString("namePattern", ""),
            argsPattern = o.optString("argsPattern", ""),
            retPattern = o.optString("retPattern", ""),
            clsRegex = o.optBoolean("clsRegex", false),
            nameRegex = o.optBoolean("nameRegex", false),
            argsRegex = o.optBoolean("argsRegex", false),
            retRegex = o.optBoolean("retRegex", false),
            matchVirtual = o.optBoolean("matchVirtual", true),
            matchStatic = o.optBoolean("matchStatic", true),
            matchDirect = o.optBoolean("matchDirect", true),
            paramIndexes = toStrList(o.optJSONArray("paramIndexes")).mapNotNull { it.toIntOrNull() },
            fieldRead = o.optBoolean("fieldRead", true),
            fieldWrite = o.optBoolean("fieldWrite", true)
        )
    }
}

object PrintRules {
    const val FUNC_RETURN = "打印方法返回值"
    const val FUNC_PARAM = "打印方法参数"
    const val FUNC_FIELD = "打印字段读写"

    val FUNCS = listOf(FUNC_RETURN, FUNC_PARAM, FUNC_FIELD)

    /** 人类可读的功能说明（UI 用） */
    fun desc(func: String): String = when (func) {
        FUNC_RETURN -> "在调用现场打印被调方法的返回值（字符串解密、密钥还原首选）"
        FUNC_PARAM -> "在调用现场打印传给被调方法的实参，可勾选打印第几个"
        FUNC_FIELD -> "在字段读写现场打印字段值（iget/sget/iput/sput）"
        else -> ""
    }

    /**
     * 单值匹配：留空 = 任意值；regex 模式用「包含匹配」（与 MT 的正则语义一致，
     * 用户写 "decrypt" 即匹配所有含 decrypt 的名字）；否则按通配符
     * （* 不跨 . ，** 跨任意层级，! 前缀排除——与注入范围类名过滤同语义）。
     */
    fun matchOne(pattern: String, regex: Boolean, value: String): Boolean {
        val p = pattern.trim()
        if (p.isEmpty()) return true
        if (regex) {
            return try {
                Regex(p).containsMatchIn(value)
            } catch (_: Throwable) {
                false // 正则写错时不匹配，并在 UI 编辑时给出提示
            }
        }
        return wildcardMatch(p, value)
    }

    /** 通配匹配：支持 ! 排除（规则列表中 ! 优先于普通规则） */
    fun wildcardMatch(pattern: String, value: String): Boolean {
        var p = pattern
        var neg = false
        if (p.startsWith("!")) {
            neg = true
            p = p.substring(1).trim()
        }
        if (p.isEmpty()) return true
        val hit = wildcardToRegex(p).matches(value)
        return if (neg) !hit else hit
    }

    private fun wildcardToRegex(pattern: String): Regex {
        var s = pattern
        s = s.replace(".", "\\.")
        s = s.replace("**", "@@STAR2@@")
        s = s.replace("*", "[^.]*")
        s = s.replace("@@STAR2@@", ".*")
        return Regex("^$s\$")
    }

    /** 正则语法是否合法（UI 编辑时实时校验用） */
    fun regexOk(pattern: String): Boolean =
        pattern.isBlank() || runCatching { Regex(pattern) }.isSuccess
}
