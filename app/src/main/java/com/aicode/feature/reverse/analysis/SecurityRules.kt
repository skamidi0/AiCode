package com.aicode.feature.reverse.analysis

import com.aicode.feature.reverse.triage.ManifestSummary

data class RiskRule(
    val id: String,
    val severity: String,
    val title: String,
    val evidence: String,
    val advice: String
)

/**
 * 轻量静态风险规则：先覆盖 Manifest 导出组件/危险权限和常见危险 API 字符串线索。
 * 不做污点传播；命中只代表需要人工复核，不等于漏洞已经可利用。
 */
object SecurityRules {

    private val dangerousPermissions = setOf(
        "android.permission.READ_SMS",
        "android.permission.SEND_SMS",
        "android.permission.READ_CONTACTS",
        "android.permission.WRITE_CONTACTS",
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.CAMERA",
        "android.permission.RECORD_AUDIO",
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.WRITE_EXTERNAL_STORAGE",
        "android.permission.READ_PHONE_STATE",
        "android.permission.CALL_PHONE",
        "android.permission.READ_CALL_LOG",
        "android.permission.BIND_ACCESSIBILITY_SERVICE",
        "android.permission.SYSTEM_ALERT_WINDOW",
        "android.permission.REQUEST_INSTALL_PACKAGES",
        "android.permission.ACCESS_BACKGROUND_LOCATION",
        "android.permission.BLUETOOTH_CONNECT"
    )

    fun scanManifest(manifest: ManifestSummary): List<RiskRule> {
        val rules = mutableListOf<RiskRule>()

        manifest.activities.filter { it.exported == true }.forEach { component ->
            rules.add(
                RiskRule(
                    id = "EXPORTED_ACTIVITY",
                    severity = "Medium",
                    title = "导出的 Activity",
                    evidence = component.name,
                    advice = "检查 Intent 校验、权限保护和敏感操作入口；确认是否需要 exported=true。"
                )
            )
        }
        manifest.services.filter { it.exported == true }.forEach { component ->
            rules.add(
                RiskRule(
                    id = "EXPORTED_SERVICE",
                    severity = "Medium",
                    title = "导出的 Service",
                    evidence = component.name,
                    advice = "检查外部调用方校验、Service 权限和敏感业务动作。"
                )
            )
        }
        manifest.receivers.filter { it.exported == true }.forEach { component ->
            rules.add(
                RiskRule(
                    id = "EXPORTED_RECEIVER",
                    severity = "Medium",
                    title = "导出的 BroadcastReceiver",
                    evidence = component.name,
                    advice = "检查广播来源校验，避免隐式 Intent 触发敏感逻辑。"
                )
            )
        }
        manifest.providers.filter { it.exported == true }.forEach { component ->
            rules.add(
                RiskRule(
                    id = "EXPORTED_PROVIDER",
                    severity = "Medium",
                    title = "导出的 ContentProvider",
                    evidence = "${component.name} ${component.authority.orEmpty()}".trim(),
                    advice = "检查读写权限、URI 权限和数据暴露范围。"
                )
            )
        }
        manifest.permissions.filter { it in dangerousPermissions }.forEach { permission ->
            rules.add(
                RiskRule(
                    id = "DANGEROUS_PERMISSION",
                    severity = "Medium",
                    title = "敏感权限",
                    evidence = permission,
                    advice = "确认权限用途与业务必要性；最小化申请范围。"
                )
            )
        }
        manifest.debuggable?.let { debuggable ->
            if (debuggable) rules.add(
                RiskRule(
                    id = "DEBUGGABLE",
                    severity = "High",
                    title = "应用可调试",
                    evidence = "applicationInfo.flags 包含 FLAG_DEBUGGABLE",
                    advice = "发布包必须关闭 debuggable；检查是否遗留调试入口。"
                )
            )
        }
        manifest.cleartextTraffic?.let { cleartext ->
            if (cleartext) rules.add(
                RiskRule(
                    id = "CLEARTEXT_TRAFFIC",
                    severity = "Medium",
                    title = "允许明文流量",
                    evidence = "usesCleartextTraffic=true",
                    advice = "配置 networkSecurityConfig，仅对必要域名允许明文；其余强制 HTTPS。"
                )
            )
        }
        manifest.allowBackup?.let { backup ->
            if (backup) rules.add(
                RiskRule(
                    id = "ALLOW_BACKUP",
                    severity = "Info",
                    title = "允许应用数据备份",
                    evidence = "allowBackup=true",
                    advice = "确认备份能力是否必要；敏感数据应限制备份、加密或关闭允许备份。"
                )
            )
        }
        return rules
    }

    fun scanStrings(strings: List<String>): List<RiskRule> {
        val rules = mutableListOf<RiskRule>()
        val tokenSet = strings.map { it.lowercase() }.toSet()

    val markerRules = listOf(
        RuleMarker(
            "WEBVIEW_JAVASCRIPT", "Medium", "WebView 脚本/桥接线索",
            listOf("setjavascriptenabled", "addjavascriptinterface"),
            "检查 WebView 来源校验、文件访问权限和 JavaScript 桥暴露的接口。"
        ),
        RuleMarker(
            "TRUST_MANAGER", "Medium", "证书校验相关线索",
            listOf("trustmanager", "hostnameverifier", "sslcontext"),
            "确认是否存在忽略证书链、主机名校验或宽松 SSLSocket 配置。"
        ),
        RuleMarker(
            "WEAK_CRYPTO", "Medium", "弱加密 API 线索",
            listOf("des", "rc4", "ecb", "cipher.getinstance"),
            "确认算法选型；避免 DES/RC4/ECB，优先 AES-GCM 与安全随机数。"
        ),
        RuleMarker(
            "SERIALIZABLE", "Info", "Java Serializable 线索",
            listOf("java/io/serializable", "serializable"),
            "检查反序列化入口是否限制可反序列化类型，避免不可信对象构造。"
        ),
        RuleMarker(
            "WEBVIEW_FILE_ACCESS", "Medium", "WebView 文件访问线索",
            listOf("setallowfileaccess", "allowuniversalaccessfromfileurls"),
            "确认 WebView 是否关闭本地文件访问，避免 file:// 跨域读取敏感文件。"
        ),
        RuleMarker(
            "SSL_ERROR_HANDLER", "Medium", "SSL 错误处理线索",
            listOf("onreceivedsslerror", "onreceivedsslerror"),
            "检查 SSL 错误回调是否直接放行证书错误；生产环境不应忽略证书链或主机名问题。"
        ),
        RuleMarker(
            "INSECURE_RANDOM", "Info", "弱随机数 API 线索",
            listOf("java/util/random", "math.random"),
            "安全敏感场景应使用 SecureRandom；普通业务随机数不按漏洞处理。"
        ),
        RuleMarker(
            "DYNAMIC_LOAD", "Medium", "动态加载类/DEX 线索",
            listOf(
                "dalvik/system/dexclassloader",
                "dalvik/system/inmemorydexclassloader",
                "dalvik/system/pathclassloader",
                "java/lang/classloader"
            ),
            "检查动态加载来源是否可信；确认加载的 DEX/JAR 未被外部输入控制，并核对完整性校验。"
        ),
        RuleMarker(
            "SQL_QUERY", "Info", "SQL 查询拼接线索",
            listOf("rawquery", "execsql", "sqlitedatabase"),
            "检查 SQL 语句是否使用参数绑定，避免外部输入拼接进 WHERE 或 LIKE 条件。"
        ),
        RuleMarker(
            "EXTERNAL_STORAGE", "Info", "外部存储访问线索",
            listOf("getexternalstorage", "environment.getexternalstoragedirectory"),
            "确认外部存储中的文件是否做了权限隔离、校验和敏感信息保护。"
        ),
        RuleMarker(
            "HOOK_PROTECTION", "Info", "Hook/Root 检测线索",
            listOf("frida", "xposed", "supersu", "rootbeer", "substrate"),
            "属于保护机制线索；静态结果不能判断反调试是否生效，需运行时复核。"
        )
    )

        markerRules.forEach { marker ->
            val hit = tokenSet.firstOrNull { token -> marker.patterns.any { token.contains(it) } }
            if (hit != null) {
                rules.add(
                    RiskRule(
                        id = marker.id,
                        severity = marker.severity,
                        title = marker.title,
                        evidence = hit.take(160),
                        advice = marker.advice
                    )
                )
            }
        }
        return rules
    }

    private data class RuleMarker(
        val id: String,
        val severity: String,
        val title: String,
        val patterns: List<String>,
        val advice: String
    )
}
