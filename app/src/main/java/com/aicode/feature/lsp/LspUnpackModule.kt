package com.aicode.feature.lsp

import android.app.Application
import android.content.Context
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_LoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * 内置 LSPosed 模块入口（assets/xposed_init 指向本类）。
 *
 * 工作方式：在目标进程内、Application.attach 之后延迟扫描自己的 /proc/self/maps + mem，
 * 把内存里的 dex 落盘到目标应用自己的外部目录（/sdcard/Android/data/<pkg>/files/aicode_lsp）。
 * 不需要 root 读别人内存（模块本身就跑在目标进程里），但取回结果需要 root/Shizuku 复制。
 *
 * 限制：只 dump 内存里的 dex，不修复被壳抽掉的 code_item；指令抽取壳仍要 eBPF 引擎。
 */
class LspUnpackModule : IXposedHookLoadPackage {
    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName ?: return

        // system_server：仅安装虚拟屏任务迁移放行钩子，不参与 dex dump。
        if (pkg == "android") {
            VirtualDisplaySystemHooks.install(lpparam.classLoader)
            return
        }

        if (pkg == "com.android.systemui" || pkg == "com.skimd.debug" || pkg == "com.skimd" || pkg == "com.aicode.debug") return
        runCatching {
            XposedHelpers.findAndHookMethod(
                Application::class.java,
                "attach",
                Context::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val ctx = param.args?.getOrNull(0) as? Context ?: return
                        SelfDexDumper.schedule(ctx, pkg)
                    }
                }
            )
        }.onFailure { XposedBridge.log("AiCode LSP hook failed: $it") }
    }
}
