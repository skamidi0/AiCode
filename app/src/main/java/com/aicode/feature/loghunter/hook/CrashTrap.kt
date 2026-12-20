package com.aicode.feature.loghunter.hook

import android.util.Log
import com.aicode.feature.loghunter.common.LogRecord

/** 崩溃捕获：把目标应用的未捕获异常完整记录下来（不影响原有崩溃流程）。 */
object CrashTrap {

    fun install() {
        try {
            val old = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, e ->
                runCatching {
                    LogEngine.submit(
                        LogRecord(
                            level = "E",
                            className = thread.name,
                            methodName = "未捕获异常",
                            signature = e.javaClass.name,
                            throwable = ValueText.throwText(e, 4096),
                            stack = Log.getStackTraceString(e),
                            kind = "CRASH"
                        ),
                        force = true
                    )
                    LogEngine.flushNow()
                }
                // F6：崩溃现场快照（默认开）。把环形缓冲 + 配置 + 设备信息打成 zip
                // 落到「下载/日志猎手/」。全部异常内部吞掉，绝不影响原有崩溃流程。
                runCatching {
                    if (HookEnv.profile.crashSnapshot) {
                        val name = CrashSnapshot.dump(thread, e)
                        if (name != null) {
                            LogEngine.submit(
                                LogRecord(
                                    level = "I",
                                    className = "日志猎手",
                                    methodName = "崩溃现场快照",
                                    params = "下载/日志猎手/$name",
                                    kind = "CRASH"
                                ),
                                force = true
                            )
                            LogEngine.flushNow()
                        }
                    }
                }.onFailure { HookEnv.diag("崩溃快照失败：$it") }
                // 崩溃后写入安全标记：**仅当崩溃与本模块相关时**（栈帧含 com.loghunter）
                // 下次启动自动进入最小模式，避免反复崩溃。
                // 历史缺陷（2.2.0 P1-1）：旧实现对目标应用自身崩溃也置 safeboot，
                // 导致目标应用自己的 bug 把 Hook 功能阉割进最小模式。
                runCatching {
                    val selfFrame = e?.stackTrace?.any { it.className.startsWith("com.aicode.feature.loghunter") ||
                            it.className.startsWith("de.robv") } == true
                    if (selfFrame) {
                        HookEnv.setSafeBoot(HookEnv.context, true, "上次崩溃：${e?.javaClass?.name ?: "未知"}")
                        HookEnv.diag("已记录崩溃（含模块栈帧），下次启动将进入最小模式")
                    } else {
                        HookEnv.diag("已记录目标应用自身崩溃（不含模块栈帧，不触发最小模式）")
                    }
                }
                old?.uncaughtException(thread, e)
            }
        } catch (_: Throwable) {
        }
    }
}
