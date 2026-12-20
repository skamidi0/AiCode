package com.aicode.feature.loghunter.hook

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.View
import com.aicode.feature.loghunter.common.LogRecord
import com.aicode.feature.loghunter.common.Profile
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 方法级注入器：类加载监听 + dex 扫描 + 常规 / 构造 / 字段 Hook。
 *
 * 不直接依赖 Xposed：所有 Hook 都走 [Hookers.current]，
 * 因此同一套逻辑既能跑在 Xposed/LSPosed 上，也能跑在 root 进程内注入（Pine）上。
 */
object Instrumentor {

    private val hookedClasses = ConcurrentHashMap.newKeySet<String>()
    private val hookedMembers = ConcurrentHashMap.newKeySet<String>()
    /**
     * S-1 修复：已做过过滤判定的类名（含被拒绝的）。
     * 与 hookedClasses 分开：挂载成功的类永不重复挂载；被拒绝的类在配置变更
     * （代 generation 递增）后应重新获得评估机会——旧版把拒绝的类也塞进
     * hookedClasses，导致用户关闭安全模式 / 放宽规则后已加载的类再也不被评估。
     */
    private val decided = ConcurrentHashMap.newKeySet<String>()
    private val hookCount = AtomicInteger(0)
    private val classCount = AtomicInteger(0)
    private val guard = ThreadLocal.withInitial { false }

    /** 配置代际：每次配置热更新 +1，decided / loadedOnce / failCount 全部作废重判 */
    @Volatile
    private var generation = 0

    /** 配置热更新时调用：让此前被过滤规则拒绝的类重新进入评估 */
    fun onConfigChanged() {
        generation++
        decided.clear()
        loadedOnce.clear()
        failCount.clear()
        relaxed = false
        HookEnv.diag("注入器配置已热更新（第 $generation 代），此前的过滤判定全部重判")
    }

    @Volatile
    var lastError: String? = null

    @Volatile
    var hookedClassCount: Int = 0
        private set

    @Volatile
    var hookedMethodCount: Int = 0
        private set

    /** 诊断用：各类拒绝原因的计数，便于一眼看出「为什么是 0 个类」 */
    @Volatile var seenClasses: Int = 0
    @Volatile var rejectedBySafeMode: Int = 0
    @Volatile var rejectedByExclude: Int = 0
    @Volatile var rejectedByLoader: Int = 0
    @Volatile var scannedDexClasses: Int = 0

    /** 包名自动放宽：零命中时不再死守目标包名 */
    @Volatile private var relaxed = false

    fun statsLine(): String =
        "挂载 $hookedClassCount 类 / $hookedMethodCount 方法" +
                "（见到 $seenClasses 类：安全模式拒 $rejectedBySafeMode、" +
                "过滤规则拒 $rejectedByExclude、类加载器拒 $rejectedByLoader、" +
                "dex 扫描到 $scannedDexClasses；已放宽=$relaxed）"

    fun reset() {
        hookedClasses.clear()
        hookedMembers.clear()
        decided.clear()
        hookCount.set(0)
        classCount.set(0)
        hookedClassCount = 0
        hookedMethodCount = 0
    }

    fun start(env: TargetEnv, p: Profile) {
        // 1. 类加载监听：任何新加载的类（含插件 / 热修复 / 壳解开后的真实 dex）都能被捕获
        val ok = Hookers.hookByName(
            "java.lang.ClassLoader", env.classLoader,
            object : HookCallback() {
                override fun after(param: HookParam) {
                    val c = param.result as? Class<*> ?: return
                    instrument(c, p, env)
                }
            },
            "loadClass", String::class.java, java.lang.Boolean.TYPE
        )
        if (!ok) {
            lastError = "类加载监听失败"
            HookEnv.diag(lastError ?: "")
        }

        // 1.5 精确方法模式：只注入「方法选择器」里挑出来的那些，彻底告别垃圾日志
        if (p.explicitMethods.isNotEmpty()) {
            val t2 = Thread({
                try {
                    if (p.delayStartMs > 0) Thread.sleep(p.delayStartMs.toLong())
                    hookExplicit(p, env)
                    if (hookedMethodCount == 0) {
                        // 挑的类还没被加载，等一会儿再试（最多 30 秒）
                        for (i in 0 until 10) {
                            Thread.sleep(3000)
                            hookExplicit(p, env)
                            if (hookedMethodCount > 0) break
                        }
                    }
                    HookEnv.diag("精确注入结果：" + statsLine())
                } catch (_: Throwable) {
                }
            }, "日志猎手-精确注入")
            t2.isDaemon = true
            t2.start()
        }

        // 2. 扫描 dex：不再依赖「是否填了类名过滤」。
        //    安全模式下只取目标应用自己的类，因此无条件扫描是安全的，
        //    而且能补上 loadClass 监听漏掉的类（模块启动前就已加载的类）。
        val t = Thread({
            try {
                if (p.delayStartMs > 0) Thread.sleep(p.delayStartMs.toLong())
                scanDex(env, p)
                // 若一条都没挂上，自动放宽包名限制再扫一轮（目标代码可能不在同名包下）
                if (hookedClassCount == 0 && p.safeMode && p.classInclude.isBlank()) {
                    relaxed = true
                    HookEnv.diag("首轮零命中，自动放宽包名限制后重扫")
                    scanDex(env, p)
                }
                HookEnv.diag("扫描结束：" + statsLine())
            } catch (_: Throwable) {
            }
        }, "日志猎手-扫描")
        t.isDaemon = true
        t.start()

        // 3. 字段读写监听
        if (p.hookField) hookFields(p)
    }

    /** 生成 dex 方法描述符，与「方法选择器」里的键严格对应 */
    private fun descOf(member: Member): String {
        val params = when (member) {
            is java.lang.reflect.Method -> member.parameterTypes
            is java.lang.reflect.Constructor<*> -> member.parameterTypes
            else -> emptyArray<Class<*>>()
        }.joinToString("") { typeDesc(it) }
        val ret = if (member is java.lang.reflect.Method) typeDesc(member.returnType) else "V"
        return "($params)$ret"
    }

    private fun typeDesc(c: Class<*>): String = when {
        c == Void.TYPE -> "V"
        c == java.lang.Boolean.TYPE -> "Z"
        c == java.lang.Byte.TYPE -> "B"
        c == java.lang.Short.TYPE -> "S"
        c == java.lang.Character.TYPE -> "C"
        c == Integer.TYPE -> "I"
        c == java.lang.Long.TYPE -> "J"
        c == java.lang.Float.TYPE -> "F"
        c == java.lang.Double.TYPE -> "D"
        c.isArray -> c.name.replace('.', '/')
        else -> "L" + c.name.replace('.', '/') + ";"
    }

    private fun keyOf(className: String, member: Member): String =
        "$className#${member.name}${descOf(member)}"

    /** 没有业务价值的方法（编译器生成 / 生命周期 / 简单 getter-setter） */
    private val TRIVIAL_NAMES = setOf(
        "toString", "hashCode", "equals", "clone", "finalize",
        "describeContents", "writeToParcel", "onCreate", "onStart", "onResume", "onPause",
        "onStop", "onDestroy", "onRestart", "onAttachedToWindow", "onDetachedFromWindow",
        "onConfigurationChanged", "onSaveInstanceState", "onRestoreInstanceState",
        "onActivityResult", "onRequestPermissionsResult", "onBackPressed", "onLowMemory",
        "onTrimMemory", "onNewIntent", "onWindowFocusChanged", "onPostResume",
        "onPostCreate", "onUserLeaveHint", "onMeasure", "onLayout", "onDraw", "onSizeChanged"
    )

    private fun isTrivial(p: Profile, className: String, member: Member): Boolean {
        if (!p.skipTrivial) return false
        val n = member.name
        if (n.startsWith("access$") || n.startsWith("lambda$") || n.contains("\$default") ||
            n.startsWith("\$r8$")
            // P1-13 修复：<clinit> 旧实现硬编码恒跳过，「注入静态初始化」开关在
            // Xposed/Pine/Root 动态路径全部失效（只有 APK 静态注入读了这个开关）。
            // 现按开关决定：开启后才放过 <clinit>。
        ) return true
        if (n == "<clinit>" && !p.hookClinit) return true
        if (n in TRIVIAL_NAMES) return true
        val d = descOf(member)
        val params = d.substringAfter('(').substringBeforeLast(')')
        val isGetter = (n.startsWith("get") || n.startsWith("is") || n.startsWith("has")) && params.isEmpty()
        val isSetter = n.startsWith("set") && params.length <= 3
        return isGetter || isSetter
    }

    /** 后台挂载队列：把注入挪出类加载的关键路径，避免应用被拖成白屏 */
    private val pending = java.util.concurrent.LinkedBlockingQueue<Pair<Class<*>, TargetEnv>>()
    private var workerStarted = false

    private fun ensureWorker() {
        if (workerStarted) return
        workerStarted = true
        val t = Thread({
            while (true) {
                try {
                    val item = pending.take()
                    runCatching { instrumentInternal(item.first, HookEnv.profile, item.second) }
                } catch (_: Throwable) {
                }
            }
        }, "日志猎手-挂载")
        t.isDaemon = true
        t.start()
    }

    /**
     * 安全模式：类名过滤为空时，只处理目标应用自己的包名。
     * 这是防白屏最关键的一条——绝不去 Hook 系统类与三方库。
     */
    private fun allowWithSafeMode(p: Profile, name: String, env: TargetEnv): Boolean {
        if (p.classInclude.isNotBlank()) return Matcher.allowClass(p, name)
        if (p.safeMode && !relaxed) {
            val own = HookEnv.effPkg()
            if (!name.startsWith("$own.") && name != own) {
                rejectedBySafeMode++
                return false
            }
        } else if (p.safeMode && relaxed) {
            // 放宽：与目标包名共享前两段即可（com.foo.bar → com.foo.**）
            val prefix = HookEnv.effPkg().split(".").take(2).joinToString(".")
            if (!name.startsWith("$prefix.")) {
                rejectedBySafeMode++
                return false
            }
        }
        if (!Matcher.allowClass(p, name)) {
            rejectedByExclude++
            return false
        }
        return true
    }

    fun instrument(clazz: Class<*>, p: Profile, env: TargetEnv) {
        if (guard.get()) return
        guard.set(true)
        try {
            // 到顶就停，宁可少也不能把应用拖死
            if (hookCount.get() >= p.maxTotalMethods) return
            if (classCount.get() >= p.maxHookClasses) return
            val name = clazz.name ?: return
            // 已挂载过的类不重复；已判定过（拒绝）的类等配置变更再评估
            if (hookedClasses.contains(name)) return
            if (decided.contains(name)) return
            seenClasses++
            if (!allowWithSafeMode(p, name, env)) {
                decided.add(name)
                return
            }
            if (p.asyncInstrument) {
                ensureWorker()
                pending.offer(Pair(clazz, env))
            } else {
                instrumentInternal(clazz, p, env)
            }
        } catch (_: Throwable) {
        } finally {
            guard.set(false)
        }
    }

    private fun instrumentInternal(clazz: Class<*>, p: Profile, env: TargetEnv) {
        if (clazz.isInterface || clazz.isAnnotation || clazz.isPrimitive || clazz.isArray || clazz.isEnum) return
        val name = clazz.name ?: return
        if (hookCount.get() >= p.maxTotalMethods) return
        if (classCount.get() >= p.maxHookClasses) return

        val cl = clazz.classLoader
        // 只需排除由系统 BootClassLoader 加载的类（java.* / android.* 等）
        val isBoot = cl != null && (
                cl.javaClass.name == "java.lang.BootClassLoader" ||
                        cl.javaClass.name.contains("BootClassLoader")
                )
        if ((cl == null || isBoot) && !p.hookSystem) {
            rejectedByLoader++
            decided.add(name)
            return
        }

        // 通过全部检查才登记为「已挂载」——此前 instrument() 只做过滤判定，
        // 这里补上最终登记，保证同一类不会被两条路径（loadClass 监听 / dex 扫描）重复挂载
        hookedClasses.add(name)
        hookedClassCount = classCount.incrementAndGet()

        val methods = try {
            clazz.declaredMethods
        } catch (_: Throwable) {
            emptyArray<java.lang.reflect.Method>()
        }
        var hookedInClass = 0
        for (m in methods) {
            if (hookedInClass >= p.maxMethodsPerClass) break
            if (hookCount.get() >= p.maxTotalMethods) break
            val mods = m.modifiers
            if (Modifier.isAbstract(mods) || Modifier.isNative(mods)) continue
            if (m.isSynthetic || m.isBridge) continue
            if (p.explicitMethods.isNotEmpty() && keyOf(name, m) !in p.explicitMethods) continue
            if (p.explicitMethods.isEmpty() && isTrivial(p, name, m)) continue
            if (!Matcher.allowMethod(p, m.name)) continue
            val key = "$name#${m.name}"
            if (Matcher.blocked(p, key)) continue
            if (!Matcher.focused(p, key)) continue
            if (hookMember(m, p, name, m.name, false)) hookedInClass++
        }

        if (p.hookCtor) {
            val ctors = try {
                clazz.declaredConstructors
            } catch (_: Throwable) {
                emptyArray<java.lang.reflect.Constructor<*>>()
            }
            for (c in ctors) {
                if (hookedInClass >= p.maxMethodsPerClass) break
                if (Modifier.isAbstract(c.modifiers)) continue
                if (c.isSynthetic) continue
                if (p.explicitMethods.isNotEmpty() && keyOf(name, c) !in p.explicitMethods) continue
                if (p.explicitMethods.isEmpty() && isTrivial(p, name, c)) continue
                if (!Matcher.allowMethod(p, "<init>")) continue
                if (hookMember(c, p, name, "<init>", true)) hookedInClass++
            }
        }
    }

    private fun hookMember(member: Member, p: Profile, className: String, methodName: String, isCtor: Boolean): Boolean {
        val sig = member.toString()
        if (!hookedMembers.add(sig)) return false
        if (Hookers.current.hook(member, MethodLogCallback(p, className, methodName, sig, isCtor))) {
            hookedMethodCount = hookCount.incrementAndGet()
            return true
        }
        // S-2 修复：挂载失败时移除登记。旧版失败残留导致该方法永无重试机会
        // （类还没初始化完 / 框架首次 hook 偶发失败时尤为致命）
        hookedMembers.remove(sig)
        return false
    }

    /**
     * 保底注入：一个类都没挂上时（常见原因：安全模式把目标代码全排除了、或目标用了特殊 ClassLoader），
     * 至少记录「页面切换」与「点击」，让用户能立刻看到日志在动，而不是一片空白。
     */
    fun installFallback(env: TargetEnv) {
        if (fallbackInstalled) return
        fallbackInstalled = true
        HookEnv.diag("启用保底记录：页面切换 + 点击事件")

        Hookers.hookByName(
            "android.app.Activity", env.classLoader,
            object : HookCallback() {
                override fun after(param: HookParam) {
                    val act = param.thisObject as? Activity ?: return
                    LogEngine.submit(
                        LogRecord(
                            className = act.javaClass.name,
                            methodName = "onCreate",
                            kind = "LIFECYCLE"
                        ),
                        force = true
                    )
                }
            },
            "onCreate", Bundle::class.java
        )

        // 点击事件：Hook 具体方法 View.performClick()，
        // 绝不 Hook OnClickListener.onClick —— 那是接口方法，会让所有实现类被改写。
        Hookers.hookByName(
            "android.view.View", env.classLoader,
            object : HookCallback() {
                override fun after(param: HookParam) {
                    val v = param.thisObject as? View ?: return
                    val id = try {
                        "id/" + v.resources.getResourceEntryName(v.id)
                    } catch (_: Throwable) {
                        "id=" + v.id
                    }
                    LogEngine.submit(
                        LogRecord(
                            className = v.javaClass.name,
                            methodName = "onClick($id)",
                            params = (v.contentDescription ?: "").toString(),
                            kind = "CLICK"
                        ),
                        force = true
                    )
                }
            },
            "performClick"
        )
    }

    @Volatile
    private var fallbackInstalled = false

    /** 主动加载精确清单里的类并挂载（不等它们被自然加载） */
    private fun hookExplicit(p: Profile, env: TargetEnv) {
        val byClass = LinkedHashMap<String, ArrayList<String>>()
        p.explicitMethods.forEach { key ->
            val cls = key.substringBefore('#')
            if (cls.isBlank()) return@forEach
            byClass.getOrPut(cls) { ArrayList() }.add(key)
        }
        for ((cls, keys) in byClass) {
            try {
                val c = Class.forName(cls, true, env.classLoader)
                instrumentInternal(c, p, env)
            } catch (_: Throwable) {
                // 类暂时还加载不了（壳未解开等），保持重试
            }
        }
        if (hookedMethodCount > 0) {
            HookEnv.diag("精确注入完成：${hookedMethodCount} 个方法")
        }
    }

    /**
     * P1-6 修复：dex 扫描期间对每个过滤后的类 Class.forName，大应用（数千类）下
     * 一次性主动加载会造成明显内存压力。现加三重保护：
     * ① loadedOnce——已成功加载并扫描过的类名不再重复 forName；
     * ② failCount——加载失败超过 3 次的类放弃（壳未解开等场景，等 loadClass 监听自然捕获）；
     * ③ SCAN_LOAD_BUDGET——单轮扫描最多主动加载 300 个类，超出部分记入诊断、
     *    由「零命中放宽重扫」或类加载监听在后续轮次补上，避免一次性加载过多类。
     */
    private val loadedOnce = ConcurrentHashMap.newKeySet<String>()
    private val failCount = ConcurrentHashMap<String, Int>()
    private const val SCAN_LOAD_BUDGET = 300

    private fun scanDex(env: TargetEnv, p: Profile) {
        if (env.sourceDirs.isEmpty()) return
        var budget = SCAN_LOAD_BUDGET
        outer@ for (path in env.sourceDirs) {
            try {
                val dex = dalvik.system.DexFile(path)
                val names = dex.entries()
                while (names.hasMoreElements()) {
                    val n = names.nextElement() ?: continue
                    scannedDexClasses++
                    if (!allowWithSafeMode(p, n, env)) continue
                    if (n in loadedOnce) continue
                    if ((failCount[n] ?: 0) >= 3) continue
                    if (budget <= 0) {
                        HookEnv.diag("dex 扫描达到单轮加载预算（$SCAN_LOAD_BUDGET 类），剩余类交由后续轮次/类加载监听补上")
                        break@outer
                    }
                    budget--
                    try {
                        instrument(Class.forName(n, false, env.classLoader), p, env)
                        loadedOnce.add(n)
                    } catch (_: Throwable) {
                        failCount[n] = (failCount[n] ?: 0) + 1
                    }
                }
                dex.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun hookFields(p: Profile) {
        try {
            val getMethod = Field::class.java.getMethod("get", Any::class.java)
            val setMethod = Field::class.java.getMethod("set", Any::class.java, Any::class.java)
            Hookers.current.hook(getMethod, FieldLogCallback(p, false))
            Hookers.current.hook(setMethod, FieldLogCallback(p, true))
        } catch (t: Throwable) {
            lastError = "字段监听失败: $t"
            HookEnv.diag(lastError ?: "")
        }
    }

    private class MethodLogCallback(
        private val p: Profile,
        private val className: String,
        private val methodName: String,
        private val signature: String,
        private val isCtor: Boolean
    ) : HookCallback() {

        /** before/after 之间传递的上下文（含调用链信息） */
        private class Ctx(
            val start: Long,
            val params: String,
            val chain: Triple<Long, Long, Int>?,
            val chainKey: String
        )

        override fun before(param: HookParam) {
            if (LogGuard.inside()) return
            try {
                val start = System.nanoTime()
                val params = if (p.recordParams) {
                    ValueText.params(param.args, p.maxParams, p.maxStringLen, p.deepString)
                } else ""
                val chainKey = "$className#$methodName$signature"
                val chain = if (p.callChain) CallTracer.enter(chainKey) else null
                param.tag = Ctx(start, params, chain, chainKey)
            } catch (_: Throwable) {
            }
        }

        override fun after(param: HookParam) {
            if (LogGuard.inside()) return
            LogGuard.enter()
            try {
                val ctx = param.tag as? Ctx
                val start = ctx?.start
                val costMs = if (start != null) (System.nanoTime() - start) / 1_000_000L else -1L
                if (p.slowThresholdMs > 0 && costMs >= 0 && costMs < p.slowThresholdMs) {
                    // 慢方法阈值过滤：该帧不出栈（finally 统一出栈）。
                    // P2-3 修复：旧实现在这里提前 CallTracer.exit(ctx.chainKey) 后 return，
                    // finally 又执行一次 exit——同一帧出栈两次，会把调用者（或递归场景中
                    // 更深层的同名帧）误弹掉，后续父子关系全部错位。只保留 finally 一处。
                    return
                }

                var params = ctx?.params ?: ""
                if (params.isEmpty() && p.recordParams) {
                    params = ValueText.params(param.args, p.maxParams, p.maxStringLen, p.deepString)
                }
                val hasError = param.hasThrowable
                val result = if (p.recordResult && !hasError) ValueText.of(param.result, p.maxStringLen, p.deepString) else ""
                val throwable = if (hasError && p.recordThrowable) ValueText.throwText(param.throwable, p.maxStringLen) else ""
                val stack = if (p.recordStack) ValueText.stack(p.stackDepth) else ""

                val level = when {
                    hasError -> "E"
                    p.slowThresholdMs > 0 -> "W"
                    else -> p.logLevel
                }

                val chain = ctx?.chain
                LogEngine.submit(
                    LogRecord(
                        level = level,
                        className = className,
                        methodName = methodName,
                        signature = signature,
                        params = params,
                        result = result,
                        throwable = throwable,
                        stack = stack,
                        costMs = if (p.recordCost) costMs else -1L,
                        kind = if (isCtor) "CTOR" else "METHOD",
                        callId = chain?.first ?: 0L,
                        parentCallId = chain?.second ?: 0L,
                        depth = chain?.third ?: 0
                    )
                )
            } catch (_: Throwable) {
            } finally {
                // 出栈放在 finally：即使中途 return/抛异常，调用链也不会残留
                (param.tag as? Ctx)?.let { c ->
                    if (c.chain != null) runCatching { CallTracer.exit(c.chainKey) }
                }
                LogGuard.exit()
            }
        }
    }

    private class FieldLogCallback(private val p: Profile, private val isSet: Boolean) : HookCallback() {

        override fun after(param: HookParam) {
            if (LogGuard.inside()) return
            LogGuard.enter()
            try {
                val field = param.thisObject as? Field ?: return
                val owner = field.declaringClass?.name ?: return
                if (!Matcher.allowClass(p, owner)) return
                if (!Matcher.allowMethod(p, field.name)) return
                if (Matcher.blocked(p, "$owner#${field.name}")) return
                val value = if (isSet) {
                    val a = param.args
                    if (a != null && a.size > 1) a[1] else null
                } else {
                    param.result
                }
                LogEngine.submit(
                    LogRecord(
                        level = p.logLevel,
                        className = owner,
                        methodName = (if (isSet) "##SET##: " else "##GET##: ") + field.name,
                        signature = field.toString(),
                        result = ValueText.of(value, p.maxStringLen, p.deepString),
                        costMs = -1L,
                        kind = "FIELD"
                    )
                )
            } catch (_: Throwable) {
            } finally {
                LogGuard.exit()
            }
        }
    }
}

/** 防止 Hook 代码自身触发的调用被再次记录（递归保护） */
object LogGuard {
    private val depth = ThreadLocal.withInitial { 0 }

    fun inside(): Boolean = depth.get() > 0

    fun enter() = depth.set(depth.get() + 1)

    fun exit() = depth.set((depth.get() - 1).coerceAtLeast(0))
}
