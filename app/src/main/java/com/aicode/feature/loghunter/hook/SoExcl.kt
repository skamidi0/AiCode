package com.aicode.feature.loghunter.hook

import com.aicode.feature.loghunter.common.Profile
import com.aicode.feature.loghunter.common.splitLines

/**
 * so 排除规则匹配（2.3 新增）。
 *
 * 规则来自 `Profile.soExclude`，一行一个模式，匹配 **so 基名**（如 libfoo.so），支持 `*` 通配。
 * 为照顾不同书写习惯，下列写法等价：
 *   libfoo.so / libfoo / foo / *foo* / libavc_*.so
 */
internal object SoExcl {

    private data class Rule(val regex: Regex)

    @Volatile
    private var rules: List<Rule> = emptyList()
    @Volatile
    private var key: String = ""

    fun sync(p: Profile) {
        val k = p.soExclude + "|" + p.soLog
        if (k == key) return
        key = k
        rules = p.soExclude.splitLines().mapNotNull { raw ->
            val line = raw.trim()
            if (line.isEmpty()) null else Rule(Regex(variants(line)))
        }
    }

    /** 生成一个「多种写法都命中」的正则：foo / libfoo / libfoo.so / foo.so */
    private fun variants(pattern: String): String {
        val p = pattern.trim().lowercase()
        val esc = Regex.escape(p).replace("\\*", ".*")
        val core = p.removePrefix("lib").removeSuffix(".so")
        val escCore = Regex.escape(core).replace("\\*", ".*")
        return "^(lib)?($escCore)(\\.so)?\$|^$esc\$"
    }

    /** 未配置任何规则时默认放行（soLog 由调用方判断） */
    fun allow(lib: String): Boolean {
        if (rules.isEmpty()) return true
        val base = lib.substringAfterLast('/').lowercase()
        return rules.none { it.regex.matches(base) }
    }
}
