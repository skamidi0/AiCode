package com.aicode.feature.loghunter.hook

import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.LogRecord

/**
 * so 层日志（3.0：与 dex 彻底分离采集，默认关闭、需手动开启）。
 *
 * 挂三个点（按优先级，挂上几个算几个）：
 * 1. `Runtime.loadLibrary0(Class, String)` —— 隐藏 API，框架 Hook 不受 hidden API 限制；
 *    这是 `System.loadLibrary` 的真正落点，能拿到**调用方类名**；
 * 2. `System.load(String)` —— 绝对路径加载（SoLoader / ReLinker 等框架常用）；
 * 3. `System.loadLibrary(String)` —— 兜底，个别 ROM 的 loadLibrary0 签名不同。
 *
 * 记录内容：库名 / 调用方 / 绝对路径 / 结果（成功或异常）/ 耗时。
 * 3.0 起记录带 channel=so，写入独立的「SO日志」目录与 -SO 文件名，
 * 限流、采样、脱敏、导出逻辑与 dex 通道通用。
 *
 * 注意：native 代码直接 dlopen 的 so 这里抓不到，由 [ModuleMap] 的 maps 快照对比补上。
 */
object SoWatcher {

    @Volatile
    var installed: Boolean = false
        private set

    fun install(env: TargetEnv) {
        if (installed) return
        installed = true
        val cl = env.classLoader
        var ok = 0
        if (hookByName(cl, "loadLibrary0", "loadLibrary0", Class::class.java, String::class.java)) ok++
        if (hookByName(cl, "load", "load", String::class.java)) ok++
        if (hookByName(cl, "loadLibrary", "loadLibrary", String::class.java)) ok++
        HookEnv.diag("so 层日志：已挂载 $ok/3 个加载钩子")
    }

    private fun hookByName(
        cl: ClassLoader,
        methodName: String,
        label: String,
        vararg paramTypes: Class<*>
    ): Boolean = Hookers.hookByName("java.lang.Runtime", cl, callback(label), methodName, *paramTypes)
        || Hookers.hookByName("java.lang.System", cl, callback(label), methodName, *paramTypes)

    private fun callback(label: String) = object : HookCallback() {
        override fun before(param: HookParam) {
            val p = HookEnv.profile
            if (!p.soLog) return
            val args = param.args ?: return
            // loadLibrary0(Class caller, String libname) / load(String path) / loadLibrary(String libname)
            val first = args.firstOrNull()
            val lib = when (first) {
                is String -> first
                else -> args.getOrNull(1) as? String ?: return
            }
            if (lib.isBlank()) return
            val caller = (args.firstOrNull() as? Class<*>)?.name ?: "?"
            if (!SoExcl.allow(lib)) return
            param.tag = Tag(System.currentTimeMillis(), lib, caller)
        }

        override fun after(param: HookParam) {
            val tag = param.tag as? Tag ?: return
            val cost = System.currentTimeMillis() - tag.startMs
            val libName = libBaseName(tag.lib)
            val result = when {
                param.hasThrowable -> "异常: " + (param.throwable?.toString() ?: "?")
                else -> "ok"
            }
            LogEngine.submit(
                LogRecord(
                    kind = "SO",
                    channel = Const.CHANNEL_SO,
                    className = "so://$libName",
                    methodName = label,
                    signature = "(${tag.caller})",
                    params = tag.lib,
                    result = result,
                    costMs = cost,
                    level = "D"
                )
            )
        }
    }

    private data class Tag(val startMs: Long, val lib: String, val caller: String)

    /** libfoo.so / libfoo / foo → 统一成 libfoo.so 展示 */
    internal fun libBaseName(lib: String): String {
        val name = lib.substringAfterLast('/')
        return when {
            name.endsWith(".so") -> name
            name.startsWith("lib") -> "$name.so"
            else -> "lib$name.so"
        }
    }
}
