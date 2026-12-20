package com.aicode.feature.loghunter.inject

import android.app.Activity
import android.app.Application
import com.aicode.feature.loghunter.common.LogRecord
import com.aicode.feature.loghunter.hook.Bridge
import com.aicode.feature.loghunter.hook.CrashTrap
import com.aicode.feature.loghunter.hook.FloatController
import com.aicode.feature.loghunter.hook.HookEnv
import com.aicode.feature.loghunter.hook.LogEngine
import com.aicode.feature.loghunter.hook.ValueText

/**
 * 注入版 APK 的运行时入口。
 *
 * 被注入到目标 APK 的方法里之后，它**不依赖 Xposed / LSPosed / Root / 任何权限**：
 * · 反射 ActivityThread 拿 Application；
 * · 日志写到应用专属目录（免存储权限）；
 * · 悬浮球通过 ActivityLifecycleCallbacks 挂到当前页面（免悬浮窗权限）；
 * · 三连音量键通过包装 Window.Callback 实现（免权限）。
 */
object LogInject {

    private const val MAX_LEN = 512

    @Volatile
    private var ready = false

    @Volatile
    var bootError: String = ""

    // ===== 注入点：方法进入 =====

    @JvmStatic
    fun enter(cls: String, mth: String) {
        if (!ready) ensure()
        LogEngine.submit(LogRecord(className = cls, methodName = mth, kind = "METHOD"))
    }

    // ===== 注入点：参数值 =====

    @JvmStatic
    fun enterPI(cls: String, tag: String, v: Int) = param(cls, tag, v)

    @JvmStatic
    fun enterPJ(cls: String, tag: String, v: Long) = param(cls, tag, v)

    @JvmStatic
    fun enterPZ(cls: String, tag: String, v: Boolean) = param(cls, tag, v)

    @JvmStatic
    fun enterPC(cls: String, tag: String, v: Char) = param(cls, tag, v)

    @JvmStatic
    fun enterPF(cls: String, tag: String, v: Float) = param(cls, tag, v)

    @JvmStatic
    fun enterPD(cls: String, tag: String, v: Double) = param(cls, tag, v)

    @JvmStatic
    fun enterPL(cls: String, tag: String, v: Any?) = param(cls, tag, v)

    private fun param(cls: String, tag: String, v: Any?) {
        if (!ready) ensure()
        val text = ValueText.of(v, MAX_LEN, true)
        val mth = tag.substringBefore('#')
        LogEngine.submit(
            LogRecord(
                className = cls,
                methodName = if (mth.isNotEmpty()) mth else tag,
                params = text,
                kind = "PARAM"
            )
        )
    }

    // ===== 注入点：MT 式插桩打印（调用点级，仅 APK 静态注入路径产生）=====
    // 与 enterPI 等入口记录分开：这些点由「插桩打印规则」在**调用现场**插入，
    // 语义是「打印这个表达式的值」，用于字符串解密、密钥打印等场景。

    @JvmStatic
    fun printL(cls: String, tag: String, v: Any?) = printSite(cls, tag, v)

    @JvmStatic
    fun printI(cls: String, tag: String, v: Int) = printSite(cls, tag, v)

    @JvmStatic
    fun printJ(cls: String, tag: String, v: Long) = printSite(cls, tag, v)

    @JvmStatic
    fun printZ(cls: String, tag: String, v: Boolean) = printSite(cls, tag, v)

    @JvmStatic
    fun printF(cls: String, tag: String, v: Float) = printSite(cls, tag, v)

    @JvmStatic
    fun printD(cls: String, tag: String, v: Double) = printSite(cls, tag, v)

    private fun printSite(cls: String, tag: String, v: Any?) {
        if (!ready) ensure()
        val text = ValueText.of(v, MAX_LEN, true)
        LogEngine.submit(
            LogRecord(
                className = cls,
                methodName = tag,
                result = text,
                kind = "PRINT"
            )
        )
    }

    // ===== 启动 =====

    @Volatile
    private var lastEnsureAttempt = 0L

    private fun ensure() {
        if (ready) return
        // P2-9 修复：旧实现一进来就置 ready=true，取不到 Application 时整个会话期
        // 不再尝试启动（bootFromActivity 的调用点也因 ready=true 直接返回）。
        // 现改为：启动成功才置 ready；失败保留重试机会，并做 500ms 限流避免
        // 启动早期每个注入点都反射一遍。
        val now = System.currentTimeMillis()
        if (now - lastEnsureAttempt < 500) return
        synchronized(this) {
            if (ready) return
            lastEnsureAttempt = now
            val app = currentApplication()
            if (app == null) {
                bootError = "取不到 Application（将在后续注入点重试）"
                return
            }
            ready = true
            boot(app)
        }
    }

    /** Activity 出现后补一次启动（某些壳子里 ActivityThread 反射会失败） */
    @JvmStatic
    fun bootFromActivity(act: Activity) {
        if (ready) return
        synchronized(this) {
            if (ready) return
            ready = true
            val app = act.applicationContext as? Application ?: act.application
            boot(app)
        }
    }

    private fun boot(app: Application) {
        try {
            HookEnv.context = app
            HookEnv.packageName = app.packageName
            HookEnv.processName = app.packageName
            HookEnv.isMainProcess = true
            HookEnv.started = true
            val (cfg, source) = HookEnv.loadConfig(app, app.packageName)
            HookEnv.config = cfg
            HookEnv.configSource = "注入版内置 / $source"
            val p = cfg.profileFor(app.packageName)
            HookEnv.profile = p
            LogEngine.start(app, cfg, p)
            CrashTrap.install()
            Bridge.start(app, app.packageName, cfg)
            if (cfg.float.enabled || cfg.float.volumeEnabled) {
                FloatController.attachLifecycle(app)
            }
            LogEngine.submit(
                LogRecord.info(app.packageName, app.packageName, "注入版启动 | 配置来源: $source | 方案: ${p.mode}"),
                force = true
            )
        } catch (t: Throwable) {
            bootError = t.toString()
        }
    }

    /** 反射拿当前 Application（标准做法，不需要任何权限） */
    private fun currentApplication(): Application? {
        return try {
            val at = Class.forName("android.app.ActivityThread")
            val m = at.getDeclaredMethod("currentActivityThread")
            m.isAccessible = true
            val thread = m.invoke(null) ?: return null
            val f = at.getDeclaredField("mInitialApplication")
            f.isAccessible = true
            f.get(thread) as? Application
        } catch (t: Throwable) {
            try {
                val g = Class.forName("android.app.AppGlobals")
                val m = g.getDeclaredMethod("getInitialApplication")
                m.isAccessible = true
                m.invoke(null) as? Application
            } catch (t2: Throwable) {
                null
            }
        }
    }
}
