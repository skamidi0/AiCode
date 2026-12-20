package com.aicode.feature.loghunter.hook

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.GlobalConfig
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Hook 进程与主程序之间的双向通道。
 * 上报：每 2 秒把「已注入多少类/方法、写了多少条、日志文件在哪、是否在记录」推回主程序；
 * 下令：每 1.5 秒取一次主程序的命令（开始/停止/显示面板/刷新配置…），实现远程控制与进度可见。
 *
 * A-3 修复：ContentProvider.call 是同步 Binder IPC，旧版直接跑在主线程 Handler 上，
 * 主程序稍卡就会拖住目标应用的 UI。现全部改到单线程后台执行器，UI 操作再 post 回主线程。
 */
object Bridge {

    @Volatile
    var lastError: String? = null

    @Volatile
    var lastReportAt: Long = 0L

    @Volatile
    var recording: Boolean = false

    @Volatile
    var cfg: GlobalConfig = GlobalConfig.default()

    private var deadline: Long = 0L
    private var limitRecords: Long = 0L
    private var startTotal: Long = 0L
    private val handler = Handler(Looper.getMainLooper())

    /** A-3：IPC 专用后台线程（单线程保证顺序） */
    private val ipc = Executors.newSingleThreadExecutor { r ->
        Thread(r, "日志猎手-桥接").apply { isDaemon = true }
    }

    private var started = false

    fun start(ctx: Context, pkg: String, cfg: GlobalConfig) {
        if (started) return
        started = true

        // P2-7 修复：旧实现在这里按 captureMode 设一次 paused，「刷新配置」/watchConfig
        // 都不重估 → 主动捕获改回实时捕获后 paused 仍是 true，日志停记录但 UI 显示「记录中」。
        // 现统一走 reevaluatePaused()（三态模型见 LogEngine），与热更新路径同源。
        LogEngine.reevaluatePaused()

        val reportTask = object : Runnable {
            override fun run() {
                ipc.execute {
                    try {
                        tick()
                        report(ctx, pkg)
                    } catch (t: Throwable) {
                        lastError = t.toString()
                    }
                }
                handler.postDelayed(this, 2000)
            }
        }
        handler.postDelayed(reportTask, 800)

        val cmdTask = object : Runnable {
            override fun run() {
                ipc.execute {
                    try {
                        poll(ctx, pkg)
                    } catch (t: Throwable) {
                        lastError = t.toString()
                    }
                }
                handler.postDelayed(this, 1500)
            }
        }
        handler.postDelayed(cmdTask, 600)
    }

    // ===== 主动捕获的时长/条数控制 =====

    private fun tick() {
        if (!recording) return
        val now = System.currentTimeMillis()
        if (deadline > 0 && now > deadline) {
            stop()
            handler.post { FloatController.toast("录制时长已到，已自动停止") }
            return
        }
        if (limitRecords > 0 && (LogEngine.total - startTotal) >= limitRecords) {
            stop()
            handler.post { FloatController.toast("已达到设定的记录条数，已自动停止") }
        }
    }

    fun begin() {
        startTotal = LogEngine.total
        // P2-7：用户明确「开始记录」——清手动暂停并压制本轮自动暂停（主动捕获默认暂停）
        LogEngine.resumeRecording()
        recording = true
        val p = HookEnv.profile
        deadline = if (p.activeDurationSec > 0) System.currentTimeMillis() + p.activeDurationSec * 1000L else 0L
        limitRecords = if (p.activeMaxRecords > 0) p.activeMaxRecords.toLong() else 0L
    }

    fun stop() {
        LogEngine.pauseRecording()
        recording = false
        deadline = 0L
    }

    // ===== 上报 =====

    private fun report(ctx: Context, pkg: String) {
        val o = JSONObject().apply {
            put("pkg", HookEnv.effPkg())
            put("process", HookEnv.processName)
            put("pid", Process.myPid())
            put("t", System.currentTimeMillis())
            put("classes", Instrumentor.hookedClassCount)
            put("methods", Instrumentor.hookedMethodCount)
            put("total", LogEngine.total)
            put("dropped", LogEngine.dropped + LogEngine.rateDropped + LogEngine.deduped + LogEngine.condDropped)
            put("file", LogEngine.filePath())
            put("soFile", LogEngine.soFilePath())
            put("bytes", LogEngine.fileBytes())
            put("paused", LogEngine.paused)
            put("recording", recording)
            put("mode", HookEnv.profile.mode)
            put("capture", HookEnv.profile.captureMode)
            put("source", HookEnv.configSource)
            put("panel", FloatController.panelVisible)
            put("floatMode", FloatController.currentMode())
            put("error", LogEngine.fileSink?.error ?: Instrumentor.lastError ?: "")
        }
        val arr = JSONArray()
        LogEngine.fileList().forEach { arr.put(it) }
        LogEngine.soFileList().forEach { arr.put(it) }
        o.put("files", arr)

        val extras = Bundle().apply {
            putString(Const.BRIDGE_KEY_TOKEN, HookEnv.config.token)
            putString(Const.BRIDGE_KEY_JSON, o.toString())
        }
        ctx.contentResolver.call(
            Uri.parse("content://${Const.BRIDGE_AUTHORITY}"),
            Const.BRIDGE_METHOD_STATUS, pkg, extras
        )
        lastReportAt = System.currentTimeMillis()
    }

    // ===== 命令 =====

    private fun poll(ctx: Context, pkg: String) {
        if (HookEnv.config.token.isEmpty()) return
        val extras = Bundle().apply {
            putString(Const.BRIDGE_KEY_TOKEN, HookEnv.config.token)
        }
        val bundle = ctx.contentResolver.call(
            Uri.parse("content://${Const.BRIDGE_AUTHORITY}"),
            Const.BRIDGE_METHOD_COMMAND, pkg, extras
        ) ?: return
        val json = bundle.getString(Const.BRIDGE_KEY_JSON) ?: return
        if (json.isBlank() || json == "[]") return
        val arr = JSONArray(json)
        var i = 0
        while (i < arr.length()) {
            val obj = arr.optJSONObject(i)
            if (obj != null) apply(obj.optString("c"), obj.optString("a"))
            i++
        }
    }

    private fun apply(cmd: String, arg: String) {
        when (cmd) {
            "开始" -> {
                begin()
                handler.post { FloatController.toast("已开始记录") }
            }
            "停止" -> {
                stop()
                handler.post { FloatController.toast("已停止记录") }
            }
            "清空" -> {
                LogEngine.clear()
                handler.post { FloatController.toast("日志已清空") }
            }
            "写盘" -> {
                LogEngine.flushNow()
                handler.post {
                    FloatController.toast("已强制写入文件：" + (LogEngine.filePath().ifBlank { "未开启文件输出" }))
                }
            }
            "显示面板" -> handler.post { FloatController.showPanel() }
            "隐藏面板" -> handler.post { FloatController.hidePanel() }
            "显示悬浮球" -> handler.post { FloatController.forceBall() }
            "刷新配置" -> {
                val ctx = HookEnv.context ?: return
                val (cfg, src) = HookEnv.loadConfig(ctx, HookEnv.effPkg())
                HookEnv.configSource = src
                // P1-3 修复：旧实现 `HookEnv.profile = cfg.profileFor(...)` 替换引用，
                // 已挂载 Hook 的 MethodLogCallback 持旧 Profile 对象，记录类开关刷新后
                // 不生效。现统一走 HookLauncher.applyConfig（内部用 Profile.copyInto 原地写）。
                HookLauncher.applyConfig(ctx, cfg, announce = false)
                handler.post { FloatController.toast("已刷新配置：" + src) }
            }
            "恢复完整模式" -> {
                // 清掉崩溃自恢复标记，下次启动回到完整模式
                HookEnv.setSafeBoot(HookEnv.context, false, "")
                handler.post { FloatController.toast("已清除最小模式，重启目标应用后恢复悬浮窗与完整注入") }
            }
            "最小模式" -> {
                HookEnv.setSafeBoot(HookEnv.context, true, "主程序手动开启")
                handler.post { FloatController.toast("已开启最小模式，重启目标应用后生效（只记录日志，不装悬浮窗）") }
            }
            "提示" -> handler.post { FloatController.toast(arg) }
        }
    }
}
