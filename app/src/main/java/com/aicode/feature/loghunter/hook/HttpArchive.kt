package com.aicode.feature.loghunter.hook

import com.aicode.feature.loghunter.common.LogRecord
import java.lang.reflect.Member

/**
 * F5：HTTP 完整档案（OkHttp 深度抓包）。
 *
 * 与内置 okhttp 规则包的分工：那个包只记 execute/enqueue/build 等**调用点**，
 * 看不到真正的请求/响应内容；本模块挂 `RealInterceptorChain.proceed`——
 * 所有 OkHttp/Retrofit 请求的必经之处，在这里能拿到完整档案：
 * 方法、URL、请求/响应头、响应状态码、耗时。
 *
 * 挂载两个点：
 *  1. `RealInterceptorChain.proceed`（全部重载）：before 记请求，after 记响应；
 *  2. `ResponseBody.string()`：应用把响应体读成字符串时旁路记录正文
 *     （只观察返回值，不碰数据流，不影响应用行为）。
 *
 * 安全边界（重要）：
 *  - 请求体**只记元数据**（content-type / content-length），绝不调用
 *    RequestBody.writeTo——那会消耗一次性请求体，直接把目标应用的请求搞坏；
 *  - 响应体正文只从 string() 的返回值旁路获取，同样不碰 source 流；
 *  - 二进制内容（图片/音视频/octet-stream）跳过，避免把二进制垃圾写进日志。
 *
 * 全部走反射：目标应用里的 OkHttp 3.x / 4.x 都可覆盖，本模块不依赖 OkHttp。
 */
object HttpArchive {

    private const val MAX_HEADERS = 40
    private const val MAX_HEADER_VALUE = 256
    private const val MAX_BODY = 2048

    /** 内容类型白名单前缀：只记录文本类响应体正文 */
    private val TEXT_TYPES = listOf("text/", "json", "xml", "x-www-form-urlencoded", "javascript", "html")

    /** 挂载全部钩子，返回 (Member, 回调) 记录供规则包差量卸载 */
    fun install(env: TargetEnv): List<Pair<Member, HookCallback>> {
        val out = ArrayList<Pair<Member, HookCallback>>()
        // 1) RealInterceptorChain.proceed：3.x 是 proceed(Request)，4.x 参数更多，
        //    按方法名全量挂载、回调里只取 args[0] 作 Request，两个大版本通吃。
        runCatching {
            val cls = Class.forName("okhttp3.internal.connection.RealInterceptorChain", true, env.classLoader)
            cls.declaredMethods.filter { it.name == "proceed" }.forEach { m ->
                m.isAccessible = true
                if (Hookers.current.hook(m, chainCb)) out.add(m to chainCb)
            }
        }.onFailure {
            HookEnv.diag("HTTP 档案：RealInterceptorChain 不可用（${it.javaClass.simpleName}），应用可能未用 OkHttp")
        }
        // 2) ResponseBody.string()：旁路记录正文
        runCatching {
            val cls = Class.forName("okhttp3.ResponseBody", true, env.classLoader)
            val m = cls.declaredMethods.firstOrNull { it.name == "string" && it.parameterTypes.isEmpty() }
            if (m != null) {
                m.isAccessible = true
                if (Hookers.current.hook(m, bodyCb)) out.add(m to bodyCb)
            }
        }.onFailure {
            HookEnv.diag("HTTP 档案：ResponseBody.string 挂载失败（$it）")
        }
        if (out.isNotEmpty()) {
            HookEnv.diag("HTTP 档案：已挂载 ${out.size} 个方法（RealInterceptorChain.proceed + ResponseBody.string）")
        }
        return out
    }

    // ===== 反射辅助 =====

    private fun call0(obj: Any?, name: String): Any? = runCatching {
        obj?.javaClass?.getMethod(name)?.apply { isAccessible = true }?.invoke(obj)
    }.getOrNull()

    private fun callI(obj: Any?, name: String, i: Int): Any? = runCatching {
        obj?.javaClass?.getMethod(name, Int::class.javaPrimitiveType)?.apply { isAccessible = true }?.invoke(obj, i)
    }.getOrNull()

    private fun dumpHeaders(headers: Any?): String {
        if (headers == null) return "(无)"
        val size = (call0(headers, "size") as? Number)?.toInt() ?: return "(无)"
        if (size <= 0) return "(无)"
        val n = minOf(size, MAX_HEADERS)
        val sb = StringBuilder()
        for (i in 0 until n) {
            val name = callI(headers, "name", i) as? String ?: continue
            val value = callI(headers, "value", i) as? String ?: continue
            if (sb.isNotEmpty()) sb.append("; ")
            sb.append(name).append(": ").append(value.take(MAX_HEADER_VALUE))
        }
        if (size > n) sb.append(" …(共 ").append(size).append(" 项)")
        return sb.toString()
    }

    /** 请求体只记元数据——writeTo 会消耗一次性请求体，绝不调用 */
    private fun bodyMeta(body: Any?): String {
        if (body == null) return "(无 body)"
        val ct = call0(body, "contentType")?.toString()
        val len = call0(body, "contentLength") as? Number
        return "type=${ct ?: "?"} len=${len ?: "?"}（正文不记录，避免破坏请求）"
    }

    private fun isTextType(contentType: String?): Boolean {
        val ct = contentType?.lowercase() ?: return false
        return TEXT_TYPES.any { ct.contains(it) }
    }

    // ===== 钩子回调 =====

    private val chainCb = object : HookCallback() {
        override fun before(param: HookParam) {
            if (LogGuard.inside()) return
            val req = param.args?.getOrNull(0) ?: return
            LogGuard.enter()
            try {
                val method = call0(req, "method") as? String ?: "?"
                val url = call0(req, "url")?.toString() ?: "?"
                val text = buildString {
                    append("→ ").append(method).append(' ').append(url)
                    append("\n  headers: ").append(dumpHeaders(call0(req, "headers")))
                    append("\n  body: ").append(bodyMeta(call0(req, "body")))
                }
                param.tag = System.currentTimeMillis()
                LogEngine.submit(
                    LogRecord(
                        level = "I",
                        className = "okhttp3.RealInterceptorChain",
                        methodName = "proceed",
                        params = text,
                        kind = "HTTP"
                    ),
                    force = true
                )
            } finally {
                LogGuard.exit()
            }
        }

        override fun after(param: HookParam) {
            if (LogGuard.inside()) return
            LogGuard.enter()
            try {
                val resp = param.result
                val code = call0(resp, "code") as? Number
                val message = call0(resp, "message") as? String
                val status = if (code != null) "$code ${message ?: ""}".trim() else "(无响应)"
                // 耗时优先用 OkHttp 自己的时间戳，拿不到再退回 Hook 侧计时
                val sent = call0(resp, "sentRequestAtMillis") as? Number
                val recv = call0(resp, "receivedResponseAtMillis") as? Number
                val start = param.tag as? Long
                val cost = when {
                    sent != null && recv != null -> recv.toLong() - sent.toLong()
                    start != null -> System.currentTimeMillis() - start
                    else -> -1L
                }.coerceAtLeast(-1L)
                val body = call0(resp, "body")
                val text = buildString {
                    append("← ").append(status)
                    append("\n  headers: ").append(dumpHeaders(call0(resp, "headers")))
                    append("\n  body: ").append(bodyMeta(body))
                }
                LogEngine.submit(
                    LogRecord(
                        level = "I",
                        className = "okhttp3.RealInterceptorChain",
                        methodName = "proceed →",
                        params = text,
                        result = if (cost >= 0) "${cost}ms" else "",
                        costMs = cost,
                        kind = "HTTP"
                    ),
                    force = true
                )
            } finally {
                LogGuard.exit()
            }
        }
    }

    private val bodyCb = object : HookCallback() {
        override fun after(param: HookParam) {
            if (LogGuard.inside() || param.hasThrowable) return
            val body = param.thisObject ?: return
            val ct = call0(body, "contentType")?.toString()
            if (!isTextType(ct)) return
            val text = param.result as? String ?: return
            if (text.isEmpty()) return
            LogGuard.enter()
            try {
                LogEngine.submit(
                    LogRecord(
                        level = "I",
                        className = "okhttp3.ResponseBody",
                        methodName = "string →",
                        result = text.take(MAX_BODY) + if (text.length > MAX_BODY) "…(共 ${text.length} 字符)" else "",
                        kind = "HTTP"
                    ),
                    force = true
                )
            } finally {
                LogGuard.exit()
            }
        }
    }
}
