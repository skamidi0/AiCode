package com.aicode.feature.loghunter.common

import org.json.JSONArray
import org.json.JSONObject

/**
 * 单条 Hook 规则定义（F1：规则包可导入的数据模型）。
 *
 * 与内置规则包同构——内置包就是编译期写死的 [PackDef]，
 * 用户导入的 JSON 解析后得到同样的结构，两条路在挂载层完全汇合。
 *
 * 字段语义（与 RulePack 内置规则一致）：
 * - cls   类全名，支持 "*" 通配（如 "okhttp3.*"）
 * - method 方法名（重载会全部命中）
 * - args  要记录的参数下标列表
 * - ret   true = 额外记录返回值
 * - kind  日志分类标签（SQL / SP / HTTP / H5 / CRYPTO… 或自定义）
 */
data class RuleDef(
    var cls: String = "",
    var method: String = "",
    var args: List<Int> = emptyList(),
    var ret: Boolean = false,
    var kind: String = "METHOD"
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("cls", cls)
        put("method", method)
        put("args", JSONArray().apply { args.forEach { put(it) } })
        put("ret", ret)
        put("kind", kind)
    }

    /** 内容指纹：热更新时检测「同一个 id 的包里规则内容是否变了」 */
    fun fingerprint(): String = "$cls|$method|${args.joinToString(",")}|$ret|$kind"

    /** 深拷贝（避免与导入源共享 args 列表） */
    fun copy(): RuleDef = RuleDef(cls, method, ArrayList(args), ret, kind)

    companion object {
        /** 类名长度上限：防手滑粘贴整段堆栈把配置撑爆 */
        const val MAX_CLS_LEN = 256
        const val MAX_METHOD_LEN = 128
        const val MAX_KIND_LEN = 24

        fun fromJson(o: JSONObject): RuleDef = RuleDef(
            cls = o.str("cls", "").trim(),
            method = o.str("method", "").trim(),
            args = run {
                val arr = o.optJSONArray("args")
                val out = ArrayList<Int>()
                if (arr != null) {
                    var i = 0
                    while (i < arr.length()) {
                        // 容错：既收数字也收 "0" 这样的数字串
                        val el = arr.opt(i)
                        val v = when (el) {
                            is Number -> el.toInt()
                            is String -> el.trim().toIntOrNull()
                            else -> null
                        }
                        if (v != null && v >= 0) out.add(v)
                        i++
                    }
                }
                out
            },
            ret = o.bool("ret", false),
            kind = o.str("kind", "METHOD").trim().ifBlank { "METHOD" }.take(MAX_KIND_LEN)
        )
    }
}

/**
 * 规则包（F1）：一组同主题的 [RuleDef]，带 id 与显示名。
 * Profile.rulePacks 里存的是 id；内置包 id 见 [com.aicode.feature.loghunter.hook.RulePack]。
 */
data class PackDef(
    var id: String = "",
    var title: String = "",
    var rules: List<RuleDef> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("rules", JSONArray().apply { rules.forEach { put(it.toJson()) } })
    }

    /** 整包内容指纹（id + title + 全部规则）：导入更新版同 id 包时靠它触发重装 */
    fun fingerprint(): String =
        id + "|" + title + "|" + rules.joinToString(";") { it.fingerprint() }

    /** 深拷贝 */
    fun copy(): PackDef = PackDef(id, title, rules.map { it.copy() })

    companion object {
        /** 单个配置里最多容纳的自定义包数（防止导入把配置通道塞爆） */
        const val MAX_PACKS = 30
        /** 单个包最多规则条数 */
        const val MAX_RULES = 300
        const val MAX_ID_LEN = 64

        fun fromJson(o: JSONObject): PackDef = PackDef(
            id = o.str("id", "").trim(),
            title = o.str("title", "").trim(),
            rules = run {
                val arr = o.optJSONArray("rules")
                val out = ArrayList<RuleDef>()
                if (arr != null) {
                    var i = 0
                    while (i < arr.length()) {
                        arr.optJSONObject(i)?.let { out.add(RuleDef.fromJson(it)) }
                        i++
                    }
                }
                out
            }
        )
    }
}

/**
 * 规则包导入解析（F1）。
 *
 * 接受两种形态：
 *   1. 单个包：   {"id":"my","title":"我的规则","rules":[{...},{...}]}
 *   2. 包数组：   [{...},{...}]
 *
 * 校验原则：**拒绝模糊导入**——每条错误都指明第几个包、第几条规则、缺什么字段，
 * 因为用户多半是在编辑器里手写 JSON，一句「格式不正确」等于没说。
 */
object PackParser {

    /** 解析用户导入的规则包文本；失败时 [Result.exceptionOrNull] 带人话原因 */
    fun parse(text: String): Result<List<PackDef>> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return fail("内容是空的，请粘贴规则包 JSON 或选择 .json 文件")

        val root: Any = try {
            when (trimmed.first()) {
                '{' -> JSONObject(trimmed)
                '[' -> JSONArray(trimmed)
                else -> return fail("不是合法的 JSON：内容应以 { （单个包）或 [ （包数组）开头")
            }
        } catch (t: Throwable) {
            return fail("JSON 解析失败：${t.message}")
        }

        val objs: List<JSONObject> = when (root) {
            is JSONObject -> listOf(root)
            is JSONArray -> {
                val out = ArrayList<JSONObject>()
                var i = 0
                while (i < root.length()) {
                    root.optJSONObject(i)?.let { out.add(it) }
                    i++
                }
                out
            }
            else -> emptyList()
        }
        if (objs.isEmpty()) return fail("没有找到任何规则包对象（数组元素必须是 JSON 对象）")
        if (objs.size > PackDef.MAX_PACKS) {
            return fail("一次最多导入 ${PackDef.MAX_PACKS} 个规则包，当前有 ${objs.size} 个")
        }

        val out = ArrayList<PackDef>()
        val seen = HashSet<String>()
        objs.forEachIndexed { idx, o ->
            val pack = PackDef.fromJson(o)
            val where = "第 ${idx + 1} 个包"
            if (pack.id.isBlank()) fail("$where 缺少 id（规则包标识，建议用小写英文，如 myrules）")
            if (pack.id.length > PackDef.MAX_ID_LEN) {
                fail("$where 的 id「${pack.id}」太长（最多 ${PackDef.MAX_ID_LEN} 字符）")
            }
            if (pack.rules.isEmpty()) fail("包「${pack.id}」没有任何规则（rules 不能为空）")
            if (pack.rules.size > PackDef.MAX_RULES) {
                fail("包「${pack.id}」规则太多（最多 ${PackDef.MAX_RULES} 条，当前 ${pack.rules.size} 条）")
            }
            pack.rules.forEachIndexed { ri, r ->
                val rWhere = "包「${pack.id}」第 ${ri + 1} 条规则"
                if (r.cls.isBlank()) fail("$rWhere 缺少 cls（要 Hook 的类名，如 android.database.sqlite.SQLiteDatabase）")
                if (r.cls.length > RuleDef.MAX_CLS_LEN) fail("$rWhere 的 cls 太长（最多 ${RuleDef.MAX_CLS_LEN} 字符）")
                if (r.method.isBlank()) fail("$rWhere 缺少 method（要 Hook 的方法名，如 rawQuery）")
                if (r.method.length > RuleDef.MAX_METHOD_LEN) fail("$rWhere 的 method 太长")
            }
            if (!seen.add(pack.id)) fail("有重复的规则包 id：${pack.id}（同一份文件里 id 必须唯一）")
            if (pack.title.isBlank()) pack.title = pack.id
            out.add(pack)
        }
        return Result.success(out)
    }

    private fun fail(msg: String): Result<List<PackDef>> =
        Result.failure(IllegalArgumentException(msg))

    /** 规则包格式说明（导入页展示） */
    fun formatHelp(): String = """
自定义规则包格式说明（3.0 新增）

一个规则包 = 一组「类 + 方法」的 Hook 规则。写好 JSON 后，
在「设置 → 实验功能 → 业务 Hook 规则包」里导入，勾选即生效。

一、单个包
{
  "id": "myrules",
  "title": "我的规则包",
  "rules": [
    { "cls": "android.database.sqlite.SQLiteDatabase", "method": "rawQuery", "args": [0, 1], "ret": false, "kind": "SQL" },
    { "cls": "okhttp3.RealCall", "method": "execute", "args": [], "ret": true, "kind": "HTTP" }
  ]
}

二、包数组（一次导入多个，id 不能重复）
[ {...}, {...} ]

字段说明：
  id      包标识，小写英文，导入后显示在开关列表里；不能与内置规则包重名
  title   显示名，不填则用 id
  rules   规则列表，每条：
    cls     类全名，支持 "*" 通配，如 "okhttp3.*"；不支持正则
    method  方法名；同名重载会全部挂载
    args    要记录的参数下标，从 0 开始；[] 表示只记「调过」
    ret     true = 同时记录返回值
    kind    日志分类标签，自定义内容会原样显示在日志的「类型」列

三、生效方式与热更新
  - 导入只是「登记」，还要在列表里打开对应开关才会挂载
  - 已在目标应用里生效时：改开关、删包、导入更新版（同 id 覆盖），
    最多 10 分钟内自动差量生效（卸载旧 Hook / 挂载新 Hook），不用重启应用
  - 卸载是真实移除 Hook，不是停止记录——目标应用之后完全感知不到

四、注意事项
  - 类名写错不会报错，只是挂不上（日志里能看到「规则包装载」诊断条数）
  - 参数下标越界会自动跳过该参数，不影响其他参数
  - 系统核心类慎写：挂错方法可能拖慢目标应用，建议先小范围试
""".trimIndent()
}
