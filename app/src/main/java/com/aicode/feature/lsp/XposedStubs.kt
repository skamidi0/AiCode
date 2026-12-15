@file:Suppress("unused", "UNUSED_PARAMETER")

package de.robv.android.xposed

/**
 * 仅为编译期提供 Xposed API 形状的桩类。
 *
 * 运行时 LSPosed 的类加载器父级已经带有真正的 Xposed API，父优先加载会命中真类，
 * 这些桩不会被实例化；它们只是让模块代码能在没有 api-82.jar 的情况下编译通过。
 */
interface IXposedHookLoadPackage {
    fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam)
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
    }

    open fun beforeHookedMethod(param: MethodHookParam) {}
    open fun afterHookedMethod(param: MethodHookParam) {}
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
}

/** 系统服务反射钩子桩：运行时由 LSPosed 提供真实绑定，编译期只保留方法形状。 */
interface VirtualDisplaySystemHookContract {
    fun install(classLoader: ClassLoader?)
}
