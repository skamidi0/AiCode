package com.aicode.feature.loghunter.hook

import java.lang.reflect.Member

/** 目标进程信息：与 Xposed 的 LoadPackageParam 解耦，这样同一套逻辑在「进程内注入」模式下也能用。 */
class TargetEnv(
    val packageName: String,
    val processName: String,
    val classLoader: ClassLoader,
    val sourceDirs: List<String> = emptyList()
) {
    val isMainProcess: Boolean get() = packageName == processName
}

/** 一次方法调用的上下文（两种 Hook 后端共用） */
class HookParam {
    @JvmField var method: Member? = null
    @JvmField var thisObject: Any? = null
    @JvmField var args: Array<Any?>? = null
    @JvmField var result: Any? = null
    @JvmField var throwable: Throwable? = null
    @JvmField var hasThrowable: Boolean = false
    /** before 回调是否显式设置过返回值（P3-12：Hook 后端据此决定是否写回框架 param） */
    @JvmField var resultSet: Boolean = false
    /** 跨 before / after 传递的自定义数据（例如开始时间） */
    @JvmField var tag: Any? = null

    fun setResult(v: Any?) {
        result = v
        resultSet = true
        hasThrowable = false
        throwable = null
    }
}

abstract class HookCallback {
    open fun before(param: HookParam) {}
    open fun after(param: HookParam) {}
}

interface Hooker {
    fun name(): String
    fun hook(member: Member, cb: HookCallback): Boolean

    /**
     * F1：卸载此前通过 [hook] 挂载的钩子（规则包差量热更新：取消勾选 / 包被删除或更新）。
     * 要求 (member, cb) 必须是当初挂载时的同一对实例；找不到记录返回 false。
     */
    fun unhook(member: Member, cb: HookCallback): Boolean
}

object Hookers {
    @Volatile
    var current: Hooker = XposedHooker
        private set

    fun use(mode: String) {
        current = if (mode == "pine") PineHooker else XposedHooker
    }

    /** 入口方法 Hook（Instrumentation.callApplicationOnCreate、Activity.onCreate …） */
    fun hookByName(
        className: String,
        classLoader: ClassLoader,
        cb: HookCallback,
        methodName: String,
        vararg paramTypes: Class<*>
    ): Boolean {
        return try {
            val cls = Class.forName(className, true, classLoader)
            val m = cls.getDeclaredMethod(methodName, *paramTypes)
            m.isAccessible = true
            current.hook(m, cb)
        } catch (_: Throwable) {
            false
        }
    }
}

/** Xposed / LSPosed 后端 */
object XposedHooker : Hooker {
    private const val KEY = "lh_param"

    /**
     * F1：HookCallback → (Member → 框架侧回调) 的挂载记录。
     * 用 IdentityHashMap：HookCallback 是匿名对象，靠引用相等匹配；
     * unhookMethod 要求原样传回当初的 XC_MethodHook 实例，故必须在此留存。
     */
    private val xpHooks = java.util.IdentityHashMap<HookCallback, MutableMap<Member, de.robv.android.xposed.XC_MethodHook>>()

    override fun name(): String = "Xposed / LSPosed"

    override fun hook(member: Member, cb: HookCallback): Boolean {
        return try {
            val wrapper = object : de.robv.android.xposed.XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val p = HookParam().apply {
                        method = param.method
                        thisObject = param.thisObject
                        args = param.args
                    }
                    param.setObjectExtra(KEY, p)
                    runCatching { cb.before(p) }
                    // P3-12：把 before 回调里 setResult 的值写回框架 param。
                    // 旧实现只写进自己的 HookParam 就结束，「拦截按键事件」
                    // （dispatchKeyEvent 返回 true）在 Xposed 路径完全不生效。
                    if (p.resultSet) {
                        runCatching { param.result = p.result }
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val p = param.getObjectExtra(KEY) as? HookParam ?: return
                    p.result = param.result
                    p.throwable = param.throwable
                    p.hasThrowable = param.hasThrowable()
                    runCatching { cb.after(p) }
                }
            }
            de.robv.android.xposed.XposedBridge.hookMethod(member, wrapper)
            xpHooks.getOrPut(cb) { java.util.IdentityHashMap() }[member] = wrapper
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun unhook(member: Member, cb: HookCallback): Boolean {
        return try {
            val perCb = xpHooks[cb] ?: return false
            val wrapper = perCb.remove(member) ?: return false
            de.robv.android.xposed.XposedBridge.unhookMethod(member, wrapper)
            if (perCb.isEmpty()) xpHooks.remove(cb)
            true
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * 进程内 ART Hook 后端（Pine）。
 * 用于 root 注入模式：代码已经在目标进程里，不需要任何框架。
 */
object PineHooker : Hooker {

    /** F1：HookCallback → (Member → Pine.Unhook)，卸载时原样调 unhook() */
    private val pineHooks = java.util.IdentityHashMap<HookCallback, MutableMap<Member, top.canyie.pine.callback.MethodHook.Unhook>>()

    override fun name(): String = "Pine（进程内）"

    override fun hook(member: Member, cb: HookCallback): Boolean {
        return try {
            val wrapper = object : top.canyie.pine.callback.MethodHook() {

                private val stack = object : ThreadLocal<ArrayList<HookParam>>() {
                    override fun initialValue() = ArrayList<HookParam>(2)
                }

                override fun beforeCall(frame: top.canyie.pine.Pine.CallFrame) {
                    val p = HookParam().apply {
                        method = frame.method
                        thisObject = frame.thisObject
                        args = frame.args
                    }
                    stack.get().add(p)
                    runCatching { cb.before(p) }
                    // P3-12：与 Xposed 后端对齐，把 before 里 setResult 的值写回 Pine 帧
                    if (p.resultSet) {
                        runCatching { frame.setResult(p.result) }
                    }
                }

                override fun afterCall(frame: top.canyie.pine.Pine.CallFrame) {
                    val list = stack.get()
                    val p = if (list.isEmpty()) HookParam() else list.removeAt(list.size - 1)
                    p.hasThrowable = frame.hasThrowable()
                    if (p.hasThrowable) {
                        p.throwable = frame.getThrowable()
                    } else {
                        p.result = frame.getResult()
                    }
                    runCatching { cb.after(p) }
                }
            }
            val unhook = top.canyie.pine.Pine.hook(member, wrapper)
            pineHooks.getOrPut(cb) { java.util.IdentityHashMap() }[member] = unhook
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun unhook(member: Member, cb: HookCallback): Boolean {
        return try {
            val perCb = pineHooks[cb] ?: return false
            val u = perCb.remove(member) ?: return false
            u.unhook()
            if (perCb.isEmpty()) pineHooks.remove(cb)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
