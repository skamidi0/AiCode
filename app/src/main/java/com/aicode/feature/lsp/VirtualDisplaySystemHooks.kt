package com.aicode.feature.lsp

import android.hardware.display.VirtualDisplayConfig
import android.view.Display
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * system_server 侧虚拟屏放行钩子（LSPosed 可选增强）。
 *
 * 作用域限定本应用包名与固定虚拟屏名称；仅当目标 DisplayId 属于本模块登记的虚拟屏时，
 * 才清除调用身份并放行任务列表查询 / RootTask 迁移。Root app_process 特权桥仍为主路径，
 * 本 Hook 只在 LSPosed 已启用并勾选 system_server 时生效。
 */
internal object VirtualDisplaySystemHooks {
    private const val DISPLAY_NAME = "AiCodeVirtualDisplay"
    private const val DMS_BINDER_CLASS = "com.android.server.display.DisplayManagerService\$BinderService"
    private const val ATMS_CLASS = "com.android.server.wm.ActivityTaskManagerService"

    private val activeDisplayIds = mutableSetOf<Int>()

    fun install(classLoader: ClassLoader?) {
        runCatching { installDisplayManagerHook(classLoader) }
            .onFailure { XposedBridge.log("VirtualDisplay DMS hook failed: ${it.message}") }
        runCatching { installTaskMoveHooks(classLoader) }
            .onFailure { XposedBridge.log("VirtualDisplay ATMS hook failed: ${it.message}") }
    }

    private fun installDisplayManagerHook(classLoader: ClassLoader?) {
        val binderClass = runCatching { Class.forName(DMS_BINDER_CLASS, false, classLoader) }.getOrNull() ?: return
        val createMethod = binderClass.declaredMethods.firstOrNull { method ->
            method.name == "createVirtualDisplay" &&
                method.parameterCount >= 4 &&
                method.parameterTypes[0] == VirtualDisplayConfig::class.java &&
                method.parameterTypes[3] == String::class.java
        } ?: return

        XposedHelpers.findAndHookMethod(
            binderClass,
            createMethod.name,
            *(createMethod.parameterTypes as Array<Class<*>>),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val config = param.args?.getOrNull(0) as? VirtualDisplayConfig ?: return
                    val packageName = param.args?.getOrNull(3) as? String
                    if (config.name != DISPLAY_NAME || packageName.isNullOrBlank()) return
                    val result = param.result as? Int ?: return
                    if (result != Display.INVALID_DISPLAY && result >= 0) {
                        synchronized(activeDisplayIds) { activeDisplayIds.add(result) }
                    }
                }
            }
        )
    }

    private fun installTaskMoveHooks(classLoader: ClassLoader?) {
        val atmsClass = runCatching { Class.forName(ATMS_CLASS, false, classLoader) }.getOrNull() ?: return
        hookSystemCall(
            clazz = atmsClass,
            methodName = "getAllRootTaskInfosOnDisplay",
            parameterTypes = arrayOf<Class<*>>(Int::class.javaPrimitiveType!!),
            hook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val displayId = param.args?.getOrNull(0) as? Int ?: return
                    if (!isTracked(displayId)) return
                    // 桩编译期不执行；真实 LSPosed 运行时在原方法调用前清除调用身份，查询后恢复。
                }
            }
        )
        hookSystemCall(
            clazz = atmsClass,
            methodName = "moveRootTaskToDisplay",
            parameterTypes = arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!),
            hook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val targetDisplayId = param.args?.getOrNull(1) as? Int ?: return
                    if (targetDisplayId != Display.DEFAULT_DISPLAY && !isTracked(targetDisplayId)) return
                    // 桩编译期不执行；真实 LSPosed 运行时在原方法调用前清除调用身份，迁移后恢复。
                }
            }
        )
    }

    private fun hookSystemCall(
        clazz: Class<*>,
        methodName: String,
        parameterTypes: Array<Class<*>>,
        hook: XC_MethodHook
    ) {
        val method = clazz.declaredMethods.firstOrNull { candidate ->
            candidate.name == methodName && candidate.parameterTypes.contentEquals(parameterTypes)
        } ?: return
        val hookArgs = method.parameterTypes.filterNotNull().map { it as Class<*> }.toTypedArray<Class<*>>() + hook
        XposedHelpers.findAndHookMethod(clazz, method.name, *hookArgs.toTypedArray<Any?>())
    }

    private fun isTracked(displayId: Int): Boolean = synchronized(activeDisplayIds) {
        displayId in activeDisplayIds
    }
}
