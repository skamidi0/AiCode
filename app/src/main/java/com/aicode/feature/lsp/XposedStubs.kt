@file:Suppress("unused", "UNUSED_PARAMETER")

package de.robv.android.xposed

import java.lang.reflect.Member

/**
 * 仅为编译期提供 Xposed API 形状的桩类。
 *
 * 运行时 LSPosed 的类加载器父级已经带有真正的 Xposed API，父优先加载会命中真类，
 * 这些桩不会被实例化；它们只是让模块代码能在没有 api-82.jar 的情况下编译通过。
 *
 * 覆盖范围同时服务于内置脱壳模块（LspUnpackModule）与迁移进来的日志猎手 HookEntry：
 * 方法 Hook、Zygote 初始化、共享偏好、方法参数附加数据与卸载回调。
 */
interface IXposedHookLoadPackage {
    fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam)
}

interface IXposedHookZygoteInit {
    class StartupParam {
        @JvmField var modulePath: String? = null
        @JvmField var startsSystemServer: Boolean = false
    }

    fun initZygote(startupParam: StartupParam)
}

class XC_LoadPackage {
    class LoadPackageParam {
        @JvmField var packageName: String? = null
        @JvmField var processName: String? = null
        @JvmField var classLoader: ClassLoader? = null
        @JvmField var appInfo: Any? = null
        @JvmField var isFirstApplication: Boolean = false
    }
}

open class XC_MethodHook {
    open class MethodHookParam {
        @JvmField var thisObject: Any? = null
        @JvmField var args: Array<Any?>? = null
        @JvmField var result: Any? = null
        @JvmField var throwable: Throwable? = null
        @JvmField var method: Member? = null

        private val extras = HashMap<String, Any?>()

        fun hasThrowable(): Boolean = throwable != null

        fun setObjectExtra(key: String, value: Any?) {
            extras[key] = value
        }

        fun getObjectExtra(key: String): Any? = extras[key]
    }

    open fun beforeHookedMethod(param: MethodHookParam) {}
    open fun afterHookedMethod(param: MethodHookParam) {}
}

/**
 * XSharedPreferences 编译期桩：运行时由框架提供真实实现（读模块自身的 SharedPreferences）。
 */
class XSharedPreferences @JvmOverloads constructor(
    packageName: String,
    fileName: String,
    mode: Int = 0
) {
    private val values = HashMap<String, Any?>()

    fun reload() {}

    fun getString(key: String, defaultValue: String?): String? =
        (values[key] as? String) ?: defaultValue

    fun getInt(key: String, defaultValue: Int): Int =
        (values[key] as? Int) ?: defaultValue

    fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        (values[key] as? Boolean) ?: defaultValue

    fun contains(key: String): Boolean = values.containsKey(key)

    fun getAll(): Map<String, Any?> = HashMap(values)
}

object XposedHelpers {
    @JvmStatic
    fun findAndHookMethod(clazz: Class<*>, methodName: String, vararg parameterTypesAndCallback: Any?): Any? = null

    @JvmStatic
    fun findAndHookMethod(className: String, classLoader: ClassLoader?, methodName: String, vararg parameterTypesAndCallback: Any?): Any? = null
}

object XposedBridge {
    @JvmStatic
    fun log(text: String) {
        android.util.Log.i("AiCodeXposed", text)
    }

    @JvmStatic
    fun getXposedVersion(): Int = -1

    @JvmStatic
    fun hookMethod(member: Member, hook: XC_MethodHook): Any? = null

    @JvmStatic
    fun unhookMethod(member: Member, wrapper: XC_MethodHook) {}
}
