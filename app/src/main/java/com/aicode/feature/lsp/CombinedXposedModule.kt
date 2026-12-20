package com.aicode.feature.lsp

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_LoadPackage
import de.robv.android.xposed.XposedBridge
import com.aicode.feature.loghunter.hook.HookEntry

/**
 * 合并后的 LSPosed 模块入口（assets/xposed_init 指向本类）。
 *
 * 同时委托两套 Hook 逻辑：
 *  - [LspUnpackModule]：目标进程内存 dex 落盘脱壳；
 *  - [HookEntry]：日志猎手的方法调用 / 生命周期 / 悬浮窗等 Hook。
 *
 * 两套实现各自捕获异常，互不影响；任一失败不会拖垮另一个。
 */
class CombinedXposedModule : IXposedHookZygoteInit, IXposedHookLoadPackage {

    private val unpack = LspUnpackModule()
    private val logHunter = HookEntry()

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        runCatching { logHunter.initZygote(startupParam) }
            .onFailure { XposedBridge.log("AiCode combined zygote init failed: $it") }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        runCatching { unpack.handleLoadPackage(lpparam) }
            .onFailure { XposedBridge.log("AiCode unpack hook failed: $it") }
        runCatching { logHunter.handleLoadPackage(lpparam) }
            .onFailure { XposedBridge.log("AiCode loghunter hook failed: $it") }
    }
}
