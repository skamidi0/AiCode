package com.aicode.feature.loghunter.root

import android.app.Application
import android.os.Build
import com.aicode.feature.loghunter.hook.HookEnv
import com.aicode.feature.loghunter.hook.HookLauncher
import com.aicode.feature.loghunter.hook.Hookers
import com.aicode.feature.loghunter.hook.TargetEnv

/**
 * Root 进程内注入的入口。
 *
 * 由 `liblh_inject.so` 在目标进程里通过 JNI 调用：
 * 加载 libpine.so → 初始化 Pine（进程内 ART Hook 引擎） → 复用与 Xposed 模式完全相同的注入逻辑。
 *
 * 特点：**不修改 APK**，所以能通过签名校验；Hook 的是运行时加载的类，
 * 加固壳解开后的真实代码同样能被捕获（壳解开时会调用 DexClassLoader 加载，类加载监听会拦到）。
 */
object RootBoot {

    @Volatile
    var bootError: String = ""

    @JvmStatic
    fun boot(dir: String) {
        try {
            System.load("$dir/libpine.so")
            top.canyie.pine.Pine.ensureInitialized()
            Hookers.use("pine")
            HookEnv.diag("RootBoot：Pine 已初始化（$dir）")

            val app = currentApplication()
            val loader = app?.classLoader ?: java.lang.ClassLoader.getSystemClassLoader()
            val pkg = app?.packageName ?: "unknown"
            val dirs = ArrayList<String>()
            app?.applicationInfo?.sourceDir?.let { dirs.add(it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app?.applicationInfo?.splitSourceDirs?.let { dirs.addAll(it) }
            }
            val env = TargetEnv(pkg, pkg, loader, dirs)
            HookLauncher.install(env)
            if (app != null) {
                HookLauncher.onReady(env, app.applicationContext ?: app)
            }
        } catch (t: Throwable) {
            bootError = t.toString()
            HookEnv.diag("RootBoot 失败：$t")
        }
    }

    /** 反射拿当前 Application（不需要任何权限） */
    private fun currentApplication(): Application? {
        return try {
            val at = Class.forName("android.app.ActivityThread")
            val m = at.getDeclaredMethod("currentActivityThread")
            m.isAccessible = true
            val thread = m.invoke(null) ?: return null
            val f = at.getDeclaredField("mInitialApplication")
            f.isAccessible = true
            f.get(thread) as? Application
        } catch (_: Throwable) {
            try {
                val g = Class.forName("android.app.AppGlobals")
                val m = g.getDeclaredMethod("getInitialApplication")
                m.isAccessible = true
                m.invoke(null) as? Application
            } catch (_: Throwable) {
                null
            }
        }
    }
}
