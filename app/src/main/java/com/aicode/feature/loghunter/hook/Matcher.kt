package com.aicode.feature.loghunter.hook

import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.Profile
import com.aicode.feature.loghunter.common.splitLines
import java.util.concurrent.ConcurrentHashMap

/** 类名 / 方法名 / 进程名匹配：支持 * 与 ** 通配，支持 ! 前缀排除。 */
object Matcher {

    private data class Rule(val negated: Boolean, val regex: Regex)

    /** 并发缓存：Hook 回调运行在多条业务线程上，普通 HashMap 会丢数据/死循环 */
    private val cache = ConcurrentHashMap<String, List<Rule>>()

    private fun rules(key: String, text: String): List<Rule> {
        cache[key]?.let { return it }
        val list = text.splitLines().mapNotNull { raw ->
            var line = raw.trim()
            if (line.isEmpty()) return@mapNotNull null
            var neg = false
            if (line.startsWith("!")) {
                neg = true
                line = line.substring(1).trim()
            }
            if (line.isEmpty()) null else Rule(neg, wildcardToRegex(line))
        }
        cache[key] = list
        return list
    }

    fun clearCache() = cache.clear()

    /** 通配转正则：* 不跨包名分隔符，** 跨任意层级 */
    private fun wildcardToRegex(pattern: String): Regex {
        var s = pattern.trim()
        if (s.isEmpty()) return Regex(".*")
        s = s.replace(".", "\\.")
        s = s.replace("**", "@@STAR2@@")
        s = s.replace("*", "[^.]*")
        s = s.replace("@@STAR2@@", ".*")
        return Regex("^$s\$")
    }

    /**
     * @param default 规则为空时的返回值
     */
    private fun evaluate(list: List<Rule>, value: String, default: Boolean): Boolean {
        if (list.isEmpty()) return default
        for (r in list) {
            if (r.negated) {
                if (r.regex.matches(value)) return false
            }
        }
        val positives = list.filter { !it.negated }
        if (positives.isEmpty()) return true
        return positives.any { it.regex.matches(value) }
    }

    private val SYSTEM_PREFIXES = arrayOf(
        "android.", "androidx.", "android.", "java.", "javax.", "kotlin.", "kotlinx.",
        "scala.", "dalvik.", "com.android.", "de.robv.", "libcore.", "sun.", "org.json.",
        "com.aicode.feature.loghunter."
    )

    fun isSystemClass(name: String): Boolean =
        SYSTEM_PREFIXES.any { name.startsWith(it) } || !name.contains('.')

    fun allowClass(p: Profile, className: String): Boolean {
        if (className.startsWith("com.aicode.feature.loghunter.hook")) return false
        if (className.startsWith("de.robv.android.xposed")) return false
        if (!p.hookSystem && isSystemClass(className)) return false
        if (!evaluate(rules("cls_in:${p.classInclude}:${p.hookSystem}", p.classInclude), className, true)) return false
        if (evaluate(rules("cls_out:${p.classExclude}", p.classExclude), className, false)) return false
        return true
    }

    fun allowMethod(p: Profile, methodName: String): Boolean {
        // P1-13 修复：默认 methodExclude 是 "^<clinit>$"，若不在这里让
        // hookClinit 开关优先于排除规则，「注入静态初始化」打开也依然会被
        // 默认排除规则挡掉，开关仍是假的。（用户若在「排除的方法」里显式
        // 写了别的排除项，<clinit> 仍受 methodInclude 约束。）
        if (methodName == "<clinit>" && p.hookClinit) {
            return evaluate(rules("m_in:${p.methodInclude}", p.methodInclude), methodName, true)
        }
        if (!evaluate(rules("m_in:${p.methodInclude}", p.methodInclude), methodName, true)) return false
        if (evaluate(rules("m_out:${p.methodExclude}", p.methodExclude), methodName, false)) return false
        return true
    }

    fun allowProcess(p: Profile, processName: String): Boolean {
        if (!evaluate(rules("pr_in:${p.processInclude}", p.processInclude), processName, true)) return false
        if (evaluate(rules("pr_out:${p.processExclude}", p.processExclude), processName, false)) return false
        return true
    }

    /** 运行期动态规则：屏蔽 / 聚焦 */
    fun blocked(p: Profile, key: String): Boolean {
        if (p.blockMethods.isEmpty()) return false
        return p.blockMethods.any {
            val r = wildcardToRegex(it)
            r.matches(key) || r.matches(key.substringBefore('#')) || it == key
        }
    }

    fun focused(p: Profile, key: String): Boolean {
        if (p.focusMethods.isEmpty()) return true
        return p.focusMethods.any {
            val r = wildcardToRegex(it)
            r.matches(key) || r.matches(key.substringBefore('#')) || it == key
        }
    }

    /** 当前包名是否为系统包（用于作用域过滤） */
    fun isFrameworkPackage(pkg: String): Boolean =
        pkg == "android" || pkg == "system" || pkg.startsWith("com.android.") || pkg.startsWith("android.")

    fun modeLabel(mode: String): String = if (mode in Const.MODES) mode else Const.MODE_TRACE
}
