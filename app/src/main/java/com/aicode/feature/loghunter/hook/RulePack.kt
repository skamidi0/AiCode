package com.aicode.feature.loghunter.hook

import com.aicode.feature.loghunter.common.LogRecord
import com.aicode.feature.loghunter.common.PackDef
import com.aicode.feature.loghunter.common.Profile
import com.aicode.feature.loghunter.common.RuleDef
import java.lang.reflect.Member

/**
 * 业务 Hook 规则包（高级功能，全部默认关闭，用户在「实验」层勾选）。
 *
 * 设计动机：通用 Hook 产出大量系统噪声，而逆向/调试时真正想看的往往是固定的几类
 * 业务事件——数据库、SP、页面跳转、网络请求、H5 交互、加解密。
 * 把这些做成「即勾即用」的规则包，用户不需要自己找方法名。
 *
 * 规则格式（JSON，可被 explicitMethods 通道一起下发，也可以内置）：
 *   {"cls":"类名或类名模式", "method":"方法名", "args":[0,1], "ret":true, "kind":"SQL"}
 * - cls 支持通配符 "*"，如 "okhttp3.*"
 * - args 是要记录的参数下标；ret=true 记录返回值
 * - kind 是日志分类标签
 *
 * 与精确方法模式的关系：规则包是「预置的 explicitMethods」，
 * 两者可以同时开启，互不覆盖。
 *
 * F1（3.0）：规则包从「只能内置」扩展为「可导入 + 可热更新」——
 *  - 用户可在设置页导入自定义包（[com.aicode.feature.loghunter.common.PackParser]），
 *    与内置包共用 Profile.rulePacks 勾选列表；
 *  - [applyPackChanges] 按「id + 内容指纹」差量挂载/卸载：
 *    取消勾选、删除包 → 真实卸载 Hook；导入同 id 更新版 → 卸旧装新；
 *  - 挂载记录记账在 [mounted]，卸载时原样取回框架侧回调，不残留。
 */
object RulePack {

    const val PACK_SQL = "sql"
    const val PACK_SP = "sp"
    const val PACK_INTENT = "intent"
    const val PACK_OKHTTP = "okhttp"
    const val PACK_WEBVIEW = "webview"
    const val PACK_CRYPTO = "crypto"

    /**
     * F5：HTTP 完整档案包。不是普通规则——由 [HttpArchive] 专用代码挂载
     * （RealInterceptorChain.proceed + ResponseBody.string），
     * 这里只作为「可勾选的内置包」参与勾选与差量热更新。
     */
    const val PACK_HTTP_ARCHIVE = "httpa"

    /** 包元信息：ID → 显示名 */
    val CATALOG = linkedMapOf(
        PACK_SQL to "SQLite 数据库（execSQL/rawQuery/insert/update/delete）",
        PACK_SP to "SharedPreferences（commit/apply 写入）",
        PACK_INTENT to "Intent 跳转（startActivity/startService）",
        PACK_OKHTTP to "OkHttp 网络请求（execute/enqueue 及 body）",
        PACK_WEBVIEW to "WebView（loadUrl/shouldOverrideUrlLoading）",
        PACK_CRYPTO to "加解密（Cipher.doFinal/MessageDigest）",
        PACK_HTTP_ARCHIVE to "HTTP 完整档案（F5：URL/请求头/响应头/状态码/耗时/文本正文）"
    )

    /**
     * 包元信息：ID → 新手向详细说明（做什么 / 什么时候开 / 代价）。
     * 设置在「实验功能」里逐个展示，避免只给一个干巴巴的名称。
     */
    val DESCS = linkedMapOf(
        PACK_SQL to
                "记录应用所有数据库操作：建表改表的 SQL 原文、增删改查的表名/条件/影响行数、查询结果。" +
                "想看数据存在哪、缓存了什么、有没有偷偷写敏感表时开它。代价：低。",
        PACK_SP to
                "记录 SharedPreferences 写入：键名、键值、commit 还是 apply。" +
                "找登录态 token、设备 ID、开关状态存在哪个键里时最快。代价：低。",
        PACK_INTENT to
                "记录页面跳转与服务启动：目标组件、携带的 Extra 键值。" +
                "想还原页面流转、抓隐式 Intent、复现深链跳转时开它。代价：低。",
        PACK_OKHTTP to
                "记录 OkHttp 请求：URL、方法、请求/响应体（默认截断超长内容）。" +
                "应用用 OkHttp/Retrofit 时，等于自带一个抓包旁路；官方用自研网络栈时它抓不到。代价：中（ body 可能很大）。",
        PACK_WEBVIEW to
                "记录 WebView 行为：loadUrl 的地址、shouldOverrideUrlLoading 拦截、" +
                "JS 桥调用。排查 H5 混合页、广告落地页时开它。代价：低。",
        PACK_CRYPTO to
                "记录加解密调用：Cipher 的算法/模式/密钥参数、MessageDigest 摘要输入输出。" +
                "分析签名算法、加密参数时开它。注意：密钥材料会明文入日志，自查自用即可，别外传。代价：低。",
        PACK_HTTP_ARCHIVE to
                "HTTP 完整档案（F5）：挂在 OkHttp 的 RealInterceptorChain.proceed 上，" +
                "记录每个请求的方法/URL/请求头，每个响应的状态码/响应头/耗时；" +
                "应用把响应体读成字符串时旁路记录正文（限长、只记文本类型）。" +
                "相当于应用内置的抓包旁路，OkHttp/Retrofit 覆盖率高。代价：中。"
    )

    /** 已挂载的包状态（F1）：id → 内容指纹 + 挂载记录（用于差量卸载） */
    private data class Mounted(
        val fingerprint: String,
        val hooks: List<Pair<Member, HookCallback>>
    )

    private val mounted = LinkedHashMap<String, Mounted>()

    /** 内置规则包全集 */
    fun builtin(): List<PackDef> = listOf(
        PackDef(PACK_SQL, "SQLite 数据库", listOf(
            RuleDef("android.database.sqlite.SQLiteDatabase", "execSQL", listOf(0, 1), false, "SQL"),
            RuleDef("android.database.sqlite.SQLiteDatabase", "rawQuery", listOf(0, 1), false, "SQL"),
            RuleDef("android.database.sqlite.SQLiteDatabase", "insert", listOf(1, 2), true, "SQL"),
            RuleDef("android.database.sqlite.SQLiteDatabase", "update", listOf(0, 1, 2), true, "SQL"),
            RuleDef("android.database.sqlite.SQLiteDatabase", "delete", listOf(0, 1), true, "SQL"),
            RuleDef("android.database.sqlite.SQLiteDatabase", "query", listOf(0), false, "SQL")
        )),
        PackDef(PACK_SP, "SharedPreferences", listOf(
            RuleDef("android.app.SharedPreferencesImpl\$EditorImpl", "putString", listOf(0, 1), false, "SP"),
            RuleDef("android.app.SharedPreferencesImpl\$EditorImpl", "putInt", listOf(0, 1), false, "SP"),
            RuleDef("android.app.SharedPreferencesImpl\$EditorImpl", "putBoolean", listOf(0, 1), false, "SP"),
            RuleDef("android.app.SharedPreferencesImpl\$EditorImpl", "putLong", listOf(0, 1), false, "SP"),
            RuleDef("android.app.SharedPreferencesImpl\$EditorImpl", "putFloat", listOf(0, 1), false, "SP"),
            RuleDef("android.app.SharedPreferencesImpl\$EditorImpl", "commit", emptyList(), true, "SP"),
            RuleDef("android.app.SharedPreferencesImpl\$EditorImpl", "apply", emptyList(), false, "SP")
        )),
        PackDef(PACK_INTENT, "Intent 跳转", listOf(
            RuleDef("android.app.Activity", "startActivityForResult", listOf(0), false, "INTENT"),
            RuleDef("android.content.ContextWrapper", "startActivity", listOf(0), false, "INTENT"),
            RuleDef("android.content.ContextWrapper", "startService", listOf(0), false, "INTENT"),
            RuleDef("android.content.ContextWrapper", "sendBroadcast", listOf(0), false, "INTENT")
        )),
        PackDef(PACK_OKHTTP, "OkHttp 网络请求", listOf(
            RuleDef("okhttp3.RealCall", "execute", emptyList(), true, "HTTP"),
            RuleDef("okhttp3.RealCall", "enqueue", listOf(0), false, "HTTP"),
            RuleDef("okhttp3.Request\$Builder", "url", listOf(0), true, "HTTP"),
            RuleDef("okhttp3.Request\$Builder", "build", emptyList(), true, "HTTP")
        )),
        PackDef(PACK_WEBVIEW, "WebView", listOf(
            RuleDef("android.webkit.WebView", "loadUrl", listOf(0), false, "H5"),
            RuleDef("android.webkit.WebViewClient", "shouldOverrideUrlLoading", listOf(1), false, "H5"),
            RuleDef("android.webkit.WebChromeClient", "onJsPrompt", listOf(1, 2, 3), false, "H5")
        )),
        PackDef(PACK_CRYPTO, "加解密", listOf(
            RuleDef("javax.crypto.Cipher", "doFinal", listOf(0), true, "CRYPTO"),
            RuleDef("javax.crypto.Cipher", "init", listOf(0, 1), false, "CRYPTO"),
            RuleDef("java.security.MessageDigest", "digest", listOf(0), true, "CRYPTO"),
            RuleDef("java.security.MessageDigest", "update", listOf(0), false, "CRYPTO")
        )),
        // F5：HTTP 完整档案。rules 仅作展示用途，实际挂载走 HttpArchive 专用代码。
        PackDef(PACK_HTTP_ARCHIVE, "HTTP 完整档案", listOf(
            RuleDef("okhttp3.internal.connection.RealInterceptorChain", "proceed", listOf(0), true, "HTTP"),
            RuleDef("okhttp3.ResponseBody", "string", emptyList(), true, "HTTP")
        ))
    )

    /**
     * 本次期望挂载的包集合：内置勾选在前，自定义勾选在后（同 id 时自定义覆盖内置，
     * 见 [desired] 的覆盖语义；导入校验层已禁止与内置 id 重名，这里是双保险）。
     */
    private fun desired(p: Profile, custom: List<PackDef>): LinkedHashMap<String, PackDef> {
        val out = LinkedHashMap<String, PackDef>()
        builtin().filter { it.id in p.rulePacks }.forEach { out[it.id] = it }
        custom.filter { it.id in p.rulePacks }.forEach { out[it.id] = it }
        return out
    }

    /**
     * 首次安装（[HookLauncher.start] 调用）：装下所有勾选的包并记账。
     * 之后的热更新一律走 [applyPackChanges]，本方法只在启动期执行一次。
     */
    fun install(env: TargetEnv, p: Profile, custom: List<PackDef> = emptyList()) {
        if (p.rulePacks.isEmpty()) return
        val packs = desired(p, custom)
        if (packs.isEmpty()) return
        var total = 0
        packs.forEach { (id, pack) ->
            val hooks = mountPack(env, pack)
            mounted[id] = Mounted(pack.fingerprint(), hooks)
            total += hooks.size
        }
        if (total > 0) {
            HookEnv.diag("业务规则包：${packs.values.joinToString("、") { it.title }}，共挂载 $total 个方法")
        }
    }

    /**
     * F1 差量热更新（[HookLauncher.applyConfig] 每次配置刷新时调用）：
     *  - 取消勾选 / 包已删除      → 卸载该包全部 Hook（真实移除，非停止记录）
     *  - 包内容变化（导入更新版）  → 卸旧装新
     *  - 新勾选                   → 安装
     * 幂等：无变化时零操作，15 秒轮询空转无成本。
     */
    fun applyPackChanges(env: TargetEnv, p: Profile, custom: List<PackDef>) {
        val want = desired(p, custom)
        var removed = 0
        var added = 0

        // 1. 卸载：不在期望集合里的，以及指纹变化的（内容被更新）
        val iter = mounted.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            val target = want[e.key]
            if (target == null || target.fingerprint() != e.value.fingerprint) {
                removed += unhookAll(e.value.hooks)
                iter.remove()
            }
        }
        // 2. 安装：期望里有但当前没记账的（含刚被卸下的旧版）
        want.forEach { (id, pack) ->
            if (!mounted.containsKey(id)) {
                val hooks = mountPack(env, pack)
                mounted[id] = Mounted(pack.fingerprint(), hooks)
                added += hooks.size
            }
        }
        if (removed > 0 || added > 0) {
            HookEnv.diag("规则包热更新：卸载 $removed 个方法，新装 $added 个方法")
        }
    }

    /** 挂载整个包，返回 (Member, 回调) 记录供后续卸载 */
    private fun mountPack(env: TargetEnv, pack: PackDef): List<Pair<Member, HookCallback>> {
        // F5：HTTP 档案包由专用代码挂载（需要 before/after 双侧深度读取，普通规则表达不了）
        if (pack.id == PACK_HTTP_ARCHIVE) return HttpArchive.install(env)
        val hooks = ArrayList<Pair<Member, HookCallback>>()
        pack.rules.forEach { r ->
            runCatching { hooks += hookRule(env, r) }.onFailure {
                HookEnv.diag("规则包 ${pack.id} 规则 ${r.cls}#${r.method} 挂载失败：$it")
            }
        }
        return hooks
    }

    /** 卸载一组记录；返回成功条数 */
    private fun unhookAll(hooks: List<Pair<Member, HookCallback>>): Int {
        var n = 0
        hooks.forEach { (m, cb) ->
            runCatching { if (Hookers.current.unhook(m, cb)) n++ }
                .onFailure { HookEnv.diag("规则包卸载失败（${m.name}）：$it") }
        }
        return n
    }

    /**
     * 挂载单条规则：反射拿类的**全部同名声明方法**（处理重载，
     * 如 Cipher.init(int,Key) 与 Cipher.init(int,Key,AlgorithmParameterSpec)），
     * 每个重载共用同一个回调——卸载时按这个回调原样取回。
     */
    private fun hookRule(env: TargetEnv, r: RuleDef): List<Pair<Member, HookCallback>> {
        val cls = Class.forName(r.cls, true, env.classLoader)
        val methods = cls.declaredMethods.filter { it.name == r.method }
        if (methods.isEmpty()) return emptyList()
        val cb = object : HookCallback() {
            override fun before(param: HookParam) {
                if (LogGuard.inside()) return
                LogGuard.enter()
                try {
                    val params = r.args.mapNotNull { i ->
                        param.args?.getOrNull(i)?.let { ValueText.of(it, 256, true) }
                    }.joinToString(" | ")
                    LogEngine.submit(
                        LogRecord(
                            level = "I",
                            className = r.cls,
                            methodName = r.method,
                            params = params,
                            kind = r.kind
                        ),
                        force = true
                    )
                } finally {
                    LogGuard.exit()
                }
            }

            override fun after(param: HookParam) {
                if (!r.ret || LogGuard.inside()) return
                LogGuard.enter()
                try {
                    LogEngine.submit(
                        LogRecord(
                            level = "I",
                            className = r.cls,
                            methodName = r.method + " →",
                            result = ValueText.of(param.result, 256, true),
                            kind = r.kind
                        ),
                        force = true
                    )
                } finally {
                    LogGuard.exit()
                }
            }
        }
        val out = ArrayList<Pair<Member, HookCallback>>()
        methods.forEach {
            it.isAccessible = true
            if (Hookers.current.hook(it, cb)) out.add(it to cb)
        }
        return out
    }
}
