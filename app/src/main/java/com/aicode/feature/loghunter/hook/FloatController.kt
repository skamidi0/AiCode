package com.aicode.feature.loghunter.hook

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import com.aicode.feature.loghunter.common.FloatConfig
import com.aicode.feature.loghunter.common.GlobalConfig
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import kotlin.math.abs

/**
 * 悬浮窗控制器。
 *
 * 注入方式：**页面内注入**（唯一实现）——把悬浮球/面板挂到当前 Activity 的内容布局上，
 * 因此完全不需要悬浮窗权限，虚拟分身内同样可用。
 * （P3-1：FloatConfig.mode 的 auto/overlay/decor 三态是历史设计遗留，「全局悬浮窗」
 * 分支从未实现；所有配置一律按页面内注入运行。3.0 默认对所有应用生效，若真按
 * overlay 走，每个被 Hook 的应用都会往系统层叠窗，反而破坏产品形态，故不再实现，
 * 字段保留仅为兼容旧配置文件。）
 *
 * 另外监听音量键连击，用于悬浮窗没能自动唤起时手动唤出面板。
 */
object FloatController {

    @Volatile
    var cfg: GlobalConfig = GlobalConfig.default()

    private var ball: BallView? = null
    private var panel: FloatPanel? = null

    @Volatile
    private var hostActivity: Activity? = null

    /** 供按键触发等外部路径登记当前页面 */
    fun noteActivity(act: Activity?) {
        if (act != null) hostActivity = act
    }

    /** 确保悬浮球已挂到当前页面（唤出面板前先调一次） */
    fun ensureBall() {
        val act = hostActivity ?: return
        runCatching {
            if (cfg.float.enabled) {
                attachDecor(act)
                ball?.visibility = View.VISIBLE
            }
        }
    }

    @Volatile
    var panelVisible: Boolean = false

    @Volatile
    var lastMessage: String = ""

    @Volatile
    var lastForceAt: Long = 0L

    fun install(env: TargetEnv, config: GlobalConfig) {
        cfg = config
        if (!config.float.enabled && !config.float.volumeEnabled) return

        /*
         * 之前只挂了 Activity.onResume，而大量 Activity 重写 onResume 却不调用 super，
         * 于是悬浮球永远不出现。现在同时挂四个「框架一定会调用」的点，
         * 任一命中都会记录当前页面并挂球。
         */
        val onActivity: (HookParam, Boolean) -> Unit = { param, isDirect ->
            val act = when {
                isDirect -> param.thisObject as? Activity
                else -> param.args?.getOrNull(0) as? Activity
            }
            if (act != null) {
                hostActivity = act
                wrapCallback(act)
                hookTargetLifecycle(act)
                onResume(act)
            }
        }

        // 点 1：Instrumentation.callActivityOnResume —— 框架恢复 Activity 时必定调用（最可靠）
        if (!Hookers.hookByName(
                "android.app.Instrumentation", env.classLoader,
                object : HookCallback() {
                    override fun after(param: HookParam) {
                        onActivity(param, false)
                    }
                },
                "callActivityOnResume", Activity::class.java
            )
        ) HookEnv.diag("挂载点 Instrumentation.callActivityOnResume 失败")

        // 点 2：Activity.onResume（子类调了 super 时会命中）
        if (!Hookers.hookByName(
                "android.app.Activity", env.classLoader,
                object : HookCallback() {
                    override fun after(param: HookParam) {
                        onActivity(param, true)
                    }
                },
                "onResume"
            )
        ) HookEnv.diag("挂载点 Activity.onResume 失败")

        // 点 3：Activity.onWindowFocusChanged —— 页面真正可交互时命中（兜底）
        if (!Hookers.hookByName(
                "android.app.Activity", env.classLoader,
                object : HookCallback() {
                    override fun after(param: HookParam) {
                        if (param.args?.getOrNull(0) == true) onActivity(param, true)
                    }
                },
                "onWindowFocusChanged", java.lang.Boolean.TYPE
            )
        ) HookEnv.diag("挂载点 Activity.onWindowFocusChanged 失败")

        // 点 4：Activity.onPostResume（部分机型/壳只走这里）
        runCatching {
            Hookers.hookByName(
                "android.app.Activity", env.classLoader,
                object : HookCallback() {
                    override fun after(param: HookParam) {
                        onActivity(param, true)
                    }
                },
                "onPostResume"
            )
        }

        // 音量键：三条路都接同一个触发器，事件去重，任何一条命中都算
        if (!Hookers.hookByName(
                "android.app.Activity", env.classLoader,
                object : HookCallback() {
                    override fun before(param: HookParam) {
                        val ev = param.args?.getOrNull(0) as? KeyEvent ?: return
                        val act = param.thisObject as? Activity
                        if (act != null) hostActivity = act
                        if (VolumeTrigger.onKey(ev, cfg.float, act)) {
                            if (cfg.float.volumeConsume) param.setResult(true)
                        }
                    }
                },
                "dispatchKeyEvent", KeyEvent::class.java
            )
        ) HookEnv.diag("挂载点 Activity.dispatchKeyEvent 失败")

        // ===== P0-5 兜底 =====
        // 虚拟分身（VirtualApp 系）会替换 Instrumentation 调用链，上面四个挂载点可能
        // 全部不触发，悬浮球永远挂不上。这里补两条不依赖调用链的兜底：
        // ① ActivityThread.mActivities 反射轮询——虚拟容器同样基于 ActivityThread，
        //    其 mActivities 表里必有当前 Activity，这条路在分身内反而更稳；
        // ② 启动 5 秒定时强挂——防止轮询也拿不到页面时彻底不显示。
        startActivityPoll()
        startForceAttachTimer()
    }

    /** P0-5 兜底 ①：轮询 ActivityThread.mActivities，发现新页面就补挂 */
    private fun startActivityPoll() {
        HookEnv.mainHandler.postDelayed(object : Runnable {
            override fun run() {
                if (!cfg.float.enabled) return
                // P3-8：生命周期回调已接管就停止轮询；只有容器内回调不生效时才需要它
                if (lifecycleWorks) {
                    HookEnv.diag("P3-8：生命周期回调已生效，停止 ActivityThread 轮询兜底")
                    return
                }
                val act = currentActivityFromThread()
                if (act != null && hostActivity !== act) {
                    hostActivity = act
                    runCatching {
                        wrapCallback(act)
                        onResume(act)
                    }
                    HookEnv.diag("P0-5 兜底：经 ActivityThread.mActivities 轮询补挂悬浮球")
                }
                // 无论这一轮有没有拿到页面都继续排下一轮：旧实现在拿不到页面时直接
                // return，轮询链断裂一次就永久失效，「自愈」名不副实
                HookEnv.mainHandler.postDelayed(this, 3000)
            }
        }, 3000)
    }

    /** P0-5 兜底 ②：启动 5 秒后若球仍未挂上，对当前页面强制挂一次 */
    private fun startForceAttachTimer() {
        HookEnv.mainHandler.postDelayed(object : Runnable {
            override fun run() {
                if (!cfg.float.enabled || panelVisible) return
                val b = ball
                if (b != null && b.parent != null) return
                val act = hostActivity ?: currentActivityFromThread() ?: return
                runCatching {
                    attachDecor(act)
                    ball?.visibility = View.VISIBLE
                    HookEnv.diag("P0-5 兜底：启动 5 秒定时强挂悬浮球")
                }
            }
        }, 5000)
    }

    /** 反射读 ActivityThread.currentActivityThread().mActivities，取最近一个未销毁的 Activity */
    fun currentActivityFromThread(): Activity? = runCatching {
        val atCls = Class.forName("android.app.ActivityThread")
        val at = atCls.getMethod("currentActivityThread").invoke(null) ?: return null
        val f = atCls.getDeclaredField("mActivities").apply { isAccessible = true }
        val map = f.get(at) as? android.util.ArrayMap<*, *> ?: return null
        var best: Activity? = null
        for (v in map.values) {
            val rec = v ?: continue
            val a = runCatching {
                rec.javaClass.getDeclaredField("activity").apply { isAccessible = true }.get(rec) as? Activity
            }.getOrNull() ?: continue
            if (a.isDestroyed) continue
            best = a   // ArrayMap 按插入序，后插入的更接近当前，直接取最后一个有效者
        }
        best
    }.getOrNull()

    private fun onResume(act: Activity) {
        wrapCallback(act)
        if (!cfg.float.enabled) return
        if (!cfg.float.showBallOnStart && ball == null && !panelVisible) return
        HookEnv.runOnMain {
            try {
                attachDecor(act)
                if (panelVisible) showPanelInternal()
                verifyAttached(act)
            } catch (t: Throwable) {
                lastMessage = "悬浮窗注入失败: $t"
            }
        }
    }

    /** 2.5 秒后复查悬浮球是否真的挂上去了，没挂上就明确提示用户怎么唤出 */
    private fun verifyAttached(act: Activity) {
        HookEnv.mainHandler.postDelayed(object : Runnable {
            override fun run() {
                if (!cfg.float.enabled) return
                if (panelVisible) return
                val b = ball
                if (b != null && b.parent != null && b.visibility == View.VISIBLE) return
                // 再试一次（有些页面的 decorView 在 onResume 时还没就绪）
                try {
                    attachDecor(act)
                } catch (_: Throwable) {
                }
                val b2 = ball
                if (b2 == null || b2.parent == null) {
                    toast("日志猎手已注入。悬浮球未显示，请连按 ${cfg.float.volumeCount} 下音量键唤出面板")
                }
            }
        }, 2500)
    }

    @Volatile
    private var lifecycleAttached = false

    /**
     * P3-8：Xposed 路径下给目标应用的 Application 挂生命周期回调，
     * 页面恢复/销毁直接驱动悬浮球，不再靠 3 秒轮询自愈。
     * 回调真正派发过（onActivityResumed 到达）即视为生效，轮询链随之停止；
     * 虚拟容器里回调不生效时，轮询继续兜底。
     */
    @Volatile
    private var lifecycleHooked = false

    /** 生命周期回调是否已真正派发过（用于停掉轮询兜底） */
    @Volatile
    private var lifecycleWorks = false

    private fun hookTargetLifecycle(act: Activity) {
        if (lifecycleHooked) return
        val app = runCatching { act.application }.getOrNull() ?: return
        lifecycleHooked = true
        val ok = runCatching {
            app.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(a: Activity) {
                    lifecycleWorks = true
                    if (hostActivity !== a) {
                        hostActivity = a
                        wrapCallback(a)
                    }
                    onResume(a)
                }

                override fun onActivityDestroyed(a: Activity) {
                    // 只清理「挂在已销毁页面上的」球/面板；别的页面销毁不动当前宿主的视图
                    if (hostActivity !== a) return
                    hostActivity = null
                    HookEnv.runOnMain {
                        runCatching {
                            ball?.let { b -> (b.parent as? android.view.ViewGroup)?.removeView(b) }
                            panel?.let { p ->
                                p.onHide()
                                (p.root.parent as? android.view.ViewGroup)?.removeView(p.root)
                            }
                            panel = null
                            ball = null
                        }
                    }
                }

                override fun onActivityCreated(a: Activity, b: android.os.Bundle?) {}
                override fun onActivityStarted(a: Activity) {}
                override fun onActivityPaused(a: Activity) {}
                override fun onActivityStopped(a: Activity) {}
                override fun onActivitySaveInstanceState(a: Activity, out: android.os.Bundle) {}
            })
        }.isSuccess
        if (ok) HookEnv.diag("P3-8：已为目标应用挂上生命周期回调，悬浮球改由回调直接驱动")
        else lifecycleHooked = false
    }

    /**
     * 注入版 APK 用：不需要任何 Hook 框架，直接注册生命周期回调即可拿到当前页面。
     * 悬浮球挂在该页面的布局里，因此**不需要悬浮窗权限**。
     */
    fun attachLifecycle(app: android.app.Application) {
        if (lifecycleAttached) return
        lifecycleAttached = true
        app.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, bundle: android.os.Bundle?) {
                // 兜底：反射拿不到 Application 时，这里再补一次启动
                com.aicode.feature.loghunter.inject.LogInject.bootFromActivity(a)
            }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {
                hostActivity = a
                com.aicode.feature.loghunter.inject.LogInject.bootFromActivity(a)
                HookEnv.runOnMain {
                    try {
                        if (cfg.float.enabled) attachDecor(a)
                        if (panelVisible) showPanelInternal()
                        verifyAttached(a)
                    } catch (_: Throwable) {
                    }
                }
                wrapCallback(a)
            }
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, out: android.os.Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                if (hostActivity === a) hostActivity = null
                // A-2 修复：页面销毁时把挂在其布局上的球/面板一并摘除，
                // 否则视图会一直挂在已销毁 Activity 的 decorView 上造成泄漏与「幽灵悬浮球」
                HookEnv.runOnMain {
                    runCatching {
                        ball?.let { b -> (b.parent as? android.view.ViewGroup)?.removeView(b) }
                        panel?.let { p ->
                            p.onHide()
                            (p.root.parent as? android.view.ViewGroup)?.removeView(p.root)
                        }
                        panel = null
                        if (hostActivity == null) ball = null
                    }
                }
            }
        })
    }

    /** 包装 Window.Callback，实现免权限的音量键连击唤出 */
    private fun wrapCallback(act: Activity) {
        try {
            val w = act.window ?: return
            val old = w.callback ?: return
            if (old.javaClass.simpleName == "KeyCallback") return
            w.callback = KeyCallback(old)
        } catch (_: Throwable) {
        }
    }

    private class KeyCallback(private val old: android.view.Window.Callback) :
        android.view.Window.Callback by old {
        override fun dispatchKeyEvent(event: android.view.KeyEvent?): Boolean {
            val ev = event
            if (ev != null) {
                val act = currentActivity()
                if (VolumeTrigger.onKey(ev, cfg.float, act) && cfg.float.volumeConsume) {
                    return true
                }
            }
            return old.dispatchKeyEvent(event)
        }
    }

    // ===== 页面内注入 =====

    /** 强制显示悬浮球（主程序远程下令、或页面内注入失败时的补救入口） */
    fun forceBall() {
        HookEnv.runOnMain {
            lastForceAt = System.currentTimeMillis()
            val act = hostActivity
            if (act == null) {
                // 还没有可用的 Activity：退而求其次直接尝试面板
                showPanelInternal()
                return@runOnMain
            }
            try {
                attachDecor(act)
                ball?.visibility = View.VISIBLE
                if (ball?.parent == null) {
                    toast("悬浮球未能挂到当前页面，请连按 ${cfg.float.volumeCount} 下音量键唤出面板")
                }
            } catch (t: Throwable) {
                lastMessage = "强制显示失败: $t"
                toast("强制显示失败：" + t.message)
            }
        }
    }

    /**
     * 当前悬浮窗注入方式（用于主程序状态显示）。
     * P3-1：旧代码被指「恒返回页面内注入」——这不是 bug 而是事实：全局悬浮窗
     * 模式未实现（见类注释），这里如实返回，不再虚构 overlay 分支。
     */
    fun currentMode(): String {
        val act = hostActivity ?: return "等待页面"
        return "页面内注入（不需要悬浮窗权限）"
    }

    private fun attachDecor(act: Activity) {
        val content = act.findViewById<FrameLayout>(android.R.id.content)
            ?: (act.window?.decorView as? android.view.ViewGroup)
            ?: return
        var b = ball
        if (b == null) {
            b = BallView(act, cfg.float)
            ball = b
        }
        if (b.parent !== content) {
            (b.parent as? android.view.ViewGroup)?.removeView(b)
            val size = dp(act, cfg.float.ballSize.toFloat()).toInt()
            val lp = FrameLayout.LayoutParams(size, size).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = b.savedX
                topMargin = b.savedY
            }
            content.addView(b, lp)
        }
        b.visibility = View.VISIBLE
    }

    // ===== 面板 =====

    fun showPanel() {
        HookEnv.runOnMain { showPanelInternal() }
    }

    private fun showPanelInternal() {
        if (panelVisible) return
        val act = hostActivity ?: return
        var p = panel
        if (p != null && p.activity !== act) {
            p.onHide()
            (p.root.parent as? android.view.ViewGroup)?.removeView(p.root)
            panel = null
            p = null
        }
        if (p == null) {
            p = FloatPanel(act, cfg)
            panel = p
        }
        val content = act.findViewById<FrameLayout>(android.R.id.content)
            ?: (act.window?.decorView as? android.view.ViewGroup)
            ?: return
        if (p.root.parent !== content) {
            (p.root.parent as? android.view.ViewGroup)?.removeView(p.root)
            val h = (resourcesHeight(act) * cfg.float.panelHeight / 100).toInt()
            content.addView(p.root, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, h).apply {
                gravity = Gravity.BOTTOM
            })
        }

        panelVisible = true
        p.onShow()
    }

    fun hidePanel() {
        HookEnv.runOnMain {
            panel?.let { p ->
                p.onHide()
                (p.root.parent as? android.view.ViewGroup)?.removeView(p.root)
            }
            panelVisible = false
        }
    }

    fun togglePanel() {
        HookEnv.runOnMain {
            if (panelVisible) hidePanel() else showPanelInternal()
        }
    }

    fun hideBall() {
        HookEnv.runOnMain {
            ball?.let { b ->
                (b.parent as? android.view.ViewGroup)?.removeView(b)
            }
        }
    }

    fun toast(text: String) {
        HookEnv.runOnMain {
            val ctx = hostActivity ?: HookEnv.context ?: return@runOnMain
            try {
                Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
            }
        }
    }

    fun currentActivity(): Activity? = hostActivity

    private fun resourcesHeight(act: Activity): Int =
        act.resources.displayMetrics.heightPixels

    private fun dp(ctx: Context, v: Float): Float =
        v * ctx.resources.displayMetrics.density
}

/** 悬浮球：纯代码绘制，不依赖任何资源文件。 */
class BallView(ctx: Context, private val f: FloatConfig) : View(ctx) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    internal var savedX: Int = 12
    internal var savedY: Int = 180

    private var startX = 0f
    private var startY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downAt = 0L
    private var moved = false

    init {
        val size = (f.ballSize * resources.displayMetrics.density).toInt()
        layoutParams = FrameLayout.LayoutParams(size, size)
        alpha = (f.ballAlpha.coerceIn(20, 100) / 100f)
        textPaint.textSize = if (f.ballText.length > 2) 10f * resources.displayMetrics.density else 13f * resources.displayMetrics.density
        setOnTouchListener { _, ev -> handleTouch(ev) }
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val r = (minOf(width, height) / 2f) - 2f * resources.displayMetrics.density
        paint.color = 0xFF2E7DF6.toInt()
        canvas.drawCircle(width / 2f, height / 2f, r, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.color = 0x66FFFFFF
        canvas.drawCircle(width / 2f, height / 2f, r, paint)
        paint.style = Paint.Style.FILL
        val text = f.ballText.ifEmpty { "日志" }
        val y = height / 2f - (textPaint.ascent() + textPaint.descent()) / 2f
        canvas.drawText(text, width / 2f, y, textPaint)
    }

    private fun handleTouch(ev: MotionEvent): Boolean {
        when (ev.action) {
            MotionEvent.ACTION_DOWN -> {
                startX = ev.rawX
                startY = ev.rawY
                lastX = ev.rawX
                lastY = ev.rawY
                downAt = System.currentTimeMillis()
                moved = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - lastX
                val dy = ev.rawY - lastY
                lastX = ev.rawX
                lastY = ev.rawY
                if (abs(ev.rawX - startX) > 8 || abs(ev.rawY - startY) > 8) moved = true
                moveBy(dx, dy)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // P2-4 修复：旧逻辑「按住 ≥700ms 就隐藏」把慢速拖动也当成长按——
                // 用户小心翼翼地拖着球找位置，一松手球没了。隐藏仅限**原位长按**
                // （moved=false），拖动一律只做吸附。
                val held = System.currentTimeMillis() - downAt
                when {
                    !moved && held < 400 -> FloatController.togglePanel()
                    !moved && held >= 700 -> {
                        FloatController.hideBall()
                        FloatController.toast("悬浮球已隐藏，连按 ${f.volumeCount} 次音量键可唤出面板")
                    }
                    f.snapEdge -> snap()
                }
                return true
            }
        }
        return false
    }

    private fun moveBy(dx: Float, dy: Float) {
        val lp = layoutParams
        when (lp) {
            is WindowManager.LayoutParams -> {
                lp.x = (lp.x + dx).toInt()
                lp.y = (lp.y + dy).toInt()
                savedX = lp.x
                savedY = lp.y
                val manager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                try {
                    manager?.updateViewLayout(this, lp)
                } catch (_: Throwable) {
                }
            }
            is FrameLayout.LayoutParams -> {
                lp.leftMargin = (lp.leftMargin + dx).toInt()
                lp.topMargin = (lp.topMargin + dy).toInt()
                savedX = lp.leftMargin
                savedY = lp.topMargin
                layoutParams = lp
            }
            else -> {
                translationX += dx
                translationY += dy
            }
        }
    }

    private fun snap() {
        val lp = layoutParams
        val parentWidth = (parent as? View)?.width ?: resources.displayMetrics.widthPixels
        when (lp) {
            is WindowManager.LayoutParams -> {
                lp.x = if (lp.x + width / 2 > parentWidth / 2) parentWidth - width else 0
                savedX = lp.x
                val manager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                try {
                    manager?.updateViewLayout(this, lp)
                } catch (_: Throwable) {
                }
            }
            is FrameLayout.LayoutParams -> {
                lp.leftMargin = if (lp.leftMargin + width / 2 > parentWidth / 2) parentWidth - width else 0
                savedX = lp.leftMargin
                layoutParams = lp
            }
        }
    }
}

/** 音量键连击唤起（3 连击可配置）。 */
object VolumeTrigger {

    /** 连击状态：用「相邻两次按键的间隔」判定，比固定总窗口宽松得多 */
    /** P1-4 修复：按键事件可能来自不同线程（Hook 的三条路径 + Window.Callback），
     *  连击状态全部加 @Volatile 保证可见性，避免丢计数 / 重复触发 */
    @Volatile
    private var lastAt = 0L
    /** 当前连击序列第一次按下的时刻（P3-13：整体窗口判定用它，而不是刚被赋值的 lastAt） */
    @Volatile
    private var firstAt = 0L
    @Volatile
    private var count = 0
    @Volatile
    private var downAt = 0L
    @Volatile
    private var longFired = false
    /** 事件去重：同一个物理按键会同时经过 Activity / Window / View 三条路径，只算一次 */
    @Volatile
    private var lastEventTime = -1L
    @Volatile
    private var lastKeyCode = -1
    @Volatile
    private var lastAction = -1

    /** 只做按键判断，极轻量，供 View 层的高频回调先过滤 */
    fun isVolumeKey(ev: KeyEvent, f: FloatConfig): Boolean {
        if (!f.volumeEnabled) return false
        val ok = when (f.volumeKey) {
            "up" -> ev.keyCode == KeyEvent.KEYCODE_VOLUME_UP
            "down" -> ev.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
            else -> ev.keyCode == KeyEvent.KEYCODE_VOLUME_UP || ev.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        }
        return ok
    }

    fun onKey(ev: KeyEvent, f: FloatConfig, activity: Activity?): Boolean {
        if (!f.volumeEnabled) return false
        if (!isVolumeKey(ev, f)) return false

        // 同一事件去重复（三条 Hook 路径会各收到一次）
        if (ev.eventTime == lastEventTime && ev.keyCode == lastKeyCode && ev.action == lastAction) return false
        lastEventTime = ev.eventTime
        lastKeyCode = ev.keyCode
        lastAction = ev.action

        when (ev.action) {
            KeyEvent.ACTION_UP -> {
                // 松手即结束长按判定
                downAt = 0L
                longFired = false
                return false
            }
            KeyEvent.ACTION_DOWN -> {
                val now = android.os.SystemClock.uptimeMillis()
                if (ev.repeatCount == 0) {
                    downAt = now
                    longFired = false
                } else if (f.volumeLongPressMs > 0 && !longFired && downAt > 0 && now - downAt >= f.volumeLongPressMs) {
                    // 长按也能唤出：部分应用会吃掉短按
                    longFired = true
                    count = 0
                    lastAt = 0L
                    firstAt = 0L
                    fire(activity)
                    return true
                }

                // 连击判定：只看「与上一次按键的间隔」
                val gap = f.volumeGapMs.toLong().coerceAtLeast(200)
                if (lastAt > 0 && now - lastAt <= gap) count++ else count = 1
                lastAt = now
                if (count == 1) firstAt = now

                // 整体窗口兜底：太久以前的连击不算
                // P3-13：旧代码在 lastAt 刚赋值为 now 之后比较 now - lastAt，恒为 0，
                // 是死代码；改与序列第一次按下的时刻 firstAt 比较
                if (f.volumeWindowMs > 0 && now - firstAt > f.volumeWindowMs) {
                    count = 1
                    firstAt = now
                }

                if (count >= f.volumeCount.coerceAtLeast(2)) {
                    count = 0
                    lastAt = 0L
                    firstAt = 0L
                    fire(activity)
                    return true
                }
                return false
            }
            else -> return false
        }
    }

    private fun fire(activity: Activity?) {
        FloatController.noteActivity(activity)
        HookEnv.runOnMain {
            // 先确保面板与悬浮球都挂上，再切换可见性
            FloatController.ensureBall()
            val willShow = !FloatController.panelVisible
            FloatController.togglePanel()
            // 明确反馈，让用户知道按键被识别到了
            if (willShow) FloatController.toast("日志猎手：面板已唤出")
            else FloatController.toast("日志猎手：面板已收起")
        }
    }
}
