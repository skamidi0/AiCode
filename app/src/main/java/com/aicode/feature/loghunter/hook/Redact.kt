package com.aicode.feature.loghunter.hook

import com.aicode.feature.loghunter.common.LogRecord
import com.aicode.feature.loghunter.common.Profile

/**
 * 自动脱敏（高级功能，默认关闭，Profile.redact）。
 *
 * 抓到的日志天然含敏感数据（手机号、身份证、token、密钥），
 * 落盘/分享前统一脱敏是合规底线。在 LogEngine.submit 入口统一处理，
 * 文件 / 下载目录 / 桥接 / 面板所有出口同时受益。
 *
 * 规则两级：
 * ① 内容正则：手机号、身份证、邮箱、Bearer token、16 位以上连续密钥特征串；
 * ② 字段名黑名单：params/result 的键名命中即整体替换（如 "password"、"token"）。
 */
object Redact {

    @Volatile
    var enabled: Boolean = false

    @Volatile
    var fieldBlacklist: List<String> = emptyList()

    private val PHONE = Regex("(?<![0-9])1[3-9]\\d{9}(?![0-9])")
    private val ID_CARD = Regex("(?<![0-9Xx])\\d{17}[0-9Xx](?![0-9Xx])")
    private val EMAIL = Regex("[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}")
    private val BEARER = Regex("(?i)(bearer\\s+)[A-Za-z0-9._\\-]{8,}")
    private val LONG_HEX = Regex("(?<![A-Za-z0-9])[A-Fa-f0-9]{32,64}(?![A-Za-z0-9])")
    private val LONG_B64 = Regex("(?<![A-Za-z0-9+/=])[A-Za-z0-9+/]{40,}={0,2}(?![A-Za-z0-9+/=])")

    /** 字段名黑名单的预编译规则（P2-2：键名转义 + 编译一次复用，非法键名跳过而不是抛异常） */
    private data class FieldRule(val key: String, val regex: Regex)

    @Volatile
    private var fieldRules: List<FieldRule> = emptyList()

    /** 配置热更新 */
    fun sync(p: Profile) {
        enabled = p.redact
        fieldBlacklist = p.redactFields.split(',', '，', ';', '；')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        // P2-2 修复：用户可编辑的黑名单键名此前原样拼进正则，"a(b" 这类键名会让
        // Regex(...) 抛 PatternSyntaxException，异常顺着 apply() 冒到 LogEngine.submit，
        // 把整条记录甚至整批日志弄丢。这里：① Regex.escape 转义；② 编译期失败即跳过该键；
        // ③ 每条记录复用同一份预编译规则，不再逐条编译。
        fieldRules = fieldBlacklist.mapNotNull { key ->
            runCatching {
                FieldRule(
                    key,
                    Regex("(?i)([\"']?\\b${Regex.escape(key)}\\b[\"']?\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|[^,;\\n]+)")
                )
            }.getOrNull()
        }
    }

    /** 对单条记录脱敏（原地修改，返回同一对象） */
    fun apply(rec: LogRecord): LogRecord {
        if (!enabled) return rec
        // 脱敏是尽力而为的兜底：任何异常都不能把一条日志弄丢
        runCatching {
            if (rec.params.isNotEmpty()) rec.params = redactText(rec.params)
            if (rec.result.isNotEmpty()) rec.result = redactText(rec.result)
            if (rec.throwable.isNotEmpty()) rec.throwable = redactText(rec.throwable)
            // S-5 修复：调用堆栈同样要脱敏——异常 message 与堆栈帧里常带
            // URL、token、密钥（OkHttp 的请求栈尤其明显），旧版漏掉这一路
            if (rec.stack.isNotEmpty()) rec.stack = redactText(rec.stack)
        }
        return rec
    }

    private fun redactText(s: String): String {
        var t = s
        // 字段名黑名单：形如 key=value / "key": value 的键值对整体打码（规则已预编译）
        for (rule in fieldRules) {
            t = rule.regex.replace(t) { m -> m.groupValues[1] + "***已脱敏***" }
        }
        t = PHONE.replace(t, "1**********")
        t = ID_CARD.replace(t) { m -> m.value.take(6) + "********" + m.value.takeLast(4) }
        t = EMAIL.replace(t) { m -> m.value.take(2) + "***@" + m.value.substringAfter('@') }
        t = BEARER.replace(t) { m -> m.groupValues[1] + "***" }
        t = LONG_HEX.replace(t, "[HEX 已脱敏]")
        t = LONG_B64.replace(t, "[BASE64 已脱敏]")
        return t
    }
}
