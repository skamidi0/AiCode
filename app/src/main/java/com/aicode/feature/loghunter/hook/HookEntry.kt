package com.aicode.feature.loghunter.hook

import android.content.pm.ApplicationInfo
import android.os.Build
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_LoadPackage

/**
 * Xposed / LSPosed 入口。
 * 只负责把框架信息转成 [TargetEnv]，其余全部交给 [HookLauncher]，
 * 因此与「root 进程内注入」共用同一套注入逻辑。
 */
class HookEntry : IXposedHookZygoteInit, IXposedHookLoadPackage {

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        HookEnv.xposedVersion = try {
            de.robv.android.xposed.XposedBridge.getXposedVersion()
        } catch (_: Throwable) {
            -1
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            val pkg = lpparam.packageName ?: return
            if (pkg == "android" || pkg == "com.android.systemui") return
            Hookers.use("xposed")
            val proc = lpparam.processName ?: pkg
            val cl = lpparam.classLoader ?: return
            val appInfo = lpparam.appInfo as? ApplicationInfo
            val dirs = ArrayList<String>()
            appInfo?.sourceDir?.let { dirs.add(it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appInfo?.splitSourceDirs?.let { dirs.addAll(it) }
            }
            HookLauncher.install(TargetEnv(pkg, proc, cl, dirs))
        } catch (t: Throwable) {
            HookLauncher.say("装载失败：$t")
        }
    }
}
