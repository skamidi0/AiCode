@file:Suppress("unused")

package android.app

/**
 * 编译期桩：`android.app.AndroidAppHelper` 由 Xposed / LSPosed 运行时注入目标进程，
 * AOSP 与 SDK 中不存在该类；运行时父类加载器优先加载真实实现，桩不会被实例化。
 */
object AndroidAppHelper {
    @JvmStatic
    fun currentApplication(): Application? = null
}
