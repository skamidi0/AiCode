package com.aicode.feature.loghunter.hook

import android.app.Activity
import android.app.AndroidAppHelper
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.aicode.feature.loghunter.common.GlobalConfig
import com.aicode.feature.loghunter.common.LogRecord
import com.aicode.feature.loghunter.common.Profile

/**
 * 与注入方式无关的统一启动流程。
 *
 * 外部（Xposed 入口 / Root 进程内注入入口）只需要构造 [TargetEnv] 并调用 [install]，
 * 之后的配置读取、条件判断、引擎启动、进度播报全部在这里完成，
 * 且**每一步都会留下痕迹**（Logcat tag=日志猎手 / Xposed 日志 / 下载目录下的诊断文件）。
 */
object HookLauncher {

    /** 没读到任何配置（由调用方按内置默认方案兜底注入） */
    const val REASON_NO_CONFIG = "__NO_CONFIG__"

    fun install(env: TargetEnv) {
        HookEnv.packageName = env.packageName
        HookEnv.processName = env.processName
        HookEnv.isMainProcess = env.isMainProcess
        HookEnv.virtualEnv = HookEnv.selfInVirtual()

        say("模块已装载：${env.packageName} / ${env.processName}（主进程=${env.isMainProcess}，分身=${HookEnv.virtualEnv}，引擎=${Hookers.current.name()}）")

        // 触发点 1：标准生命周期
        if (!Hookers.hookByName(
                "android.app.Instrumentation", env.classLoader,
                object : HookCallback() {
                    override fun after(param: HookParam) {
                        runCatching {
                            val app = param.args?.getOrNull(0) as? Application ?: return
                            // 容器（莲藕/BlackBox 等）内：Application 的真实包名才是用户想记录的目标
                            onReady(env, app.applicationContext ?: app, app.packageName)
                        }
                    }
                },
                "callApplicationOnCreate", Application::class.java
            )
        ) say("触发点1 挂载失败")

        // 触发点 2：壳 / 插件化环境里可能不走 Instrumentation
        if (!Hookers.hookByName(
                "android.app.Activity", env.classLoader,
                object : HookCallback() {
                    override fun after(param: HookParam) {
                        runCatching {
                            val act = param.thisObject as? Activity ?: return
                            val real = act.applicationContext?.packageName ?: act.packageName
                            onReady(env, act.applicationContext ?: act, real)
                        }
                    }
                },
                "onCreate", Bundle::class.java
            )
        ) say("触发点2 挂载失败")

        // 触发点 3：延时直接取 Application
        Handler(Looper.getMainLooper()).postDelayed({
            runCatching {
                val app = AndroidAppHelper.currentApplication()
                if (app != null) onReady(env, app.applicationContext ?: app, app.packageName)
                else say("触发点3 取不到 Application")
            }
        }, 3000)
    }

    fun say(msg: String) {
        runCatching { Log.e("日志猎手", msg) }
        runCatching { de.robv.android.xposed.XposedBridge.log("日志猎手：$msg") }
        HookEnv.diag(msg)
    }

    private var retried = 0
    private var watching = false

    /**
     * P1-2 修复：本进程是否处于最小模式（上次崩溃后的低风险运行态）。
     * 用进程内标记而非每次查持久化标记：「恢复完整模式」命令只清持久化标记、
     * 明示要重启才恢复，若热更新按持久化标记放行，当前会话会被立刻解除限制，
     * 崩溃风险回升——最小模式必须活过整个进程生命周期。
     */
    private var minimalMode = false

    /** 已套用的配置 updatedAt（P1-1：仅当配置真的变了才重新应用，避免每轮无谓重建管道） */
    private var appliedAt = -1L

    /** 是否已套用过任一有效配置（决定轮询间隔：没找到配置时密集找，找到后放慢） */
    private var configApplied = false

    /** onReady 时记下 env，供热更新补装（so/脱壳/Flutter）使用 */
    private var lastEnv: TargetEnv? = null

    fun onReady(env: TargetEnv, ctx: Context, realPkg: String = env.packageName) {
        if (HookEnv.started) return
        HookEnv.context = ctx

        // 虚拟容器（莲藕 / BlackBox / VirtualApp 系）内：模块加载在容器进程里，
        // realPkg 是容器内正在运行的应用的真实包名——它才是用户要记录的目标。
        if (realPkg.isNotBlank() && realPkg != env.packageName) {
            HookEnv.targetPackage = realPkg
            say("容器内应用：宿主=${env.packageName}，真实目标=$realPkg（作用域与配置按真实目标匹配）")
        } else {
            HookEnv.targetPackage = env.packageName
        }
        val target = HookEnv.effPkg()

        val (cfg, source) = HookEnv.loadConfig(ctx, target)
        HookEnv.config = cfg
        HookEnv.configSource = source

        if (source == GlobalConfig.NO_CONFIG && retried < 6) {
            // 配置还没到（分身 / 虚拟机里主程序与 Hook 进程存储常常是隔离的）：
            // 先重试几次，仍读不到就**用内置默认方案直接注入**，绝不能因此不干活。
            retried++
            if (retried == 1) say("暂未读到主程序配置，开始重试")
            Handler(Looper.getMainLooper()).postDelayed({
                runCatching { onReady(env, ctx) }
            }, 3000)
            return
        }

        var reason = check(cfg, env)
        if (reason == REASON_NO_CONFIG) {
            // 读不到配置时的兜底策略由「兜底注入」开关决定（B-1 修复：旧版无条件兜底，
            // 设置里的开关形同虚设）。3.0 默认开启：本软件必须在不依赖 Root 的
            // 分身 / 虚拟机 / APK 注入场景里可用。
            if (!cfg.fallbackInject) {
                say("未注入：未读到主程序配置，且「兜底注入」开关已关闭")
                if (cfg.showSkipToast) toast(ctx, "日志猎手未注入：未读到主程序配置（兜底注入已关闭）")
                return
            }
            reason = null
            cfg.enabled = true
            // 3.0 解耦：兜底时直接对所有应用生效，不再依赖手动选定目标
            cfg.scopeAll = true
            say("未读到主程序配置 → 已启用内置默认方案注入（全量记录 + 页面内悬浮球 + 三连音量键），并在后台继续尝试读取")
            if (cfg.showSkipToast) {
                toast(ctx, "日志猎手：未读到主程序配置，已按内置默认方案注入")
            }
        }
        if (reason != null) {
            say("未注入：$reason")
            if (cfg.showSkipToast) toast(ctx, "日志猎手未注入：$reason")
            return
        }

        var p = cfg.profileFor(HookEnv.effPkg())
        if (HookEnv.isSafeBoot(ctx)) {
            // 最小模式：把挂载量压到极低，只验证「能不能记录」，绝不冒险
            val copy = Profile()
            Profile.copyInto(copy, p)
            copy.enabled = true
            copy.maxHookClasses = 10
            copy.maxTotalMethods = 100
            copy.maxMethodsPerClass = 10
            copy.recordStack = false
            copy.hookField = false
            copy.safeMode = true
            p = copy
            minimalMode = true
        }
        HookEnv.profile = p
        HookEnv.started = true
        lastEnv = env
        appliedAt = cfg.updatedAt
        configApplied = source != GlobalConfig.NO_CONFIG
        start(env, ctx, cfg, p)
        watchConfig(env, ctx)
    }

    /**
     * 应用一份新配置（watchConfig 定时热更新 / Bridge「刷新配置」/ 面板「重新读取主程序配置」共用）。
     *
     * P1-3 修复：必须用 [Profile.copyInto] 原地写进 **同一个** [HookEnv.profile] 对象——
     * 旧版两条路径都执行 `HookEnv.profile = cfg.profileFor(...)` 替换引用，
     * 而 Instrumentor 挂载时已把旧 Profile 传进 MethodLogCallback，回调继续按旧配置工作，
     * 导致「记录项」类开关（recordParams/recordResult/recordStack…）手动刷新后不生效。
     * watchConfig 一向用的是正确的 copyInto 手法，本方法把正确手法统一给所有路径。
     *
     * P1-2 修复：最小模式期间 copyInto 会把用户的真实配置写回来（maxHookClasses、
     * recordStack、hookField 等全部被放开），崩溃风险静默回升——这里在覆盖后
     * 重新压上最小模式约束，保证「本次以最小模式运行」名副其实。
     */
    fun applyConfig(ctx: Context, cfg: GlobalConfig, announce: Boolean = true) {
        val newProfile = cfg.profileFor(HookEnv.effPkg())
        Profile.copyInto(HookEnv.profile, newProfile)
        if (minimalMode) {
            HookEnv.profile.enabled = true
            HookEnv.profile.maxHookClasses = 10
            HookEnv.profile.maxTotalMethods = 100
            HookEnv.profile.maxMethodsPerClass = 10
            HookEnv.profile.recordStack = false
            HookEnv.profile.hookField = false
            HookEnv.profile.safeMode = true
        }
        LogEngine.cfg = cfg
        LogEngine.profile = HookEnv.profile
        Bridge.cfg = cfg
        // B-3 修复：热更新时重建文件/镜像 sink，换路径模板、开关输出立即生效
        runCatching { LogEngine.start(ctx, cfg, HookEnv.profile) }
        // P2-7 修复：captureMode 实时↔主动热切换后重估 paused，避免「日志停了但显示记录中」
        LogEngine.reevaluatePaused()
        // 高级功能开关热更新：调用链重建、自动脱敏、条件记录、so 排除
        CallTracer.sync(HookEnv.profile)
        Redact.sync(HookEnv.profile)
        Condition.sync(HookEnv.profile)
        SoExcl.sync(HookEnv.profile)
        // S-1 修复：过滤规则变更后，此前被拒绝的类重新获得评估机会
        Instrumentor.onConfigChanged()
        Matcher.clearCache()
        val env = lastEnv
        if (env != null) {
            // F1：规则包差量热更新（勾选变化 / 自定义包导入、删除、更新），
            // 与调用链/脱敏等同步在本 choke point 生效，无需重启目标应用
            runCatching { RulePack.applyPackChanges(env, HookEnv.profile, cfg.customPacks) }
                .onFailure { say("规则包热更新失败：$it") }
            // so 日志 / 脱壳 / Flutter 中途开启时补装、中途关闭时立即停
            runCatching {
                if (HookEnv.profile.soLog && !SoWatcher.installed) {
                    SoWatcher.install(env)
                    ModuleMap.start()
                }
            }
            runCatching {
                if (HookEnv.profile.unpackEnabled && !ShellHunter.installed) {
                    ShellHunter.install(env, HookEnv.profile)
                }
            }
            runCatching {
                if (HookEnv.profile.flutterAdapt) {
                    if (!FlutterWatch.installed) {
                        FlutterWatch.install(env, HookEnv.profile)
                    } else if (FlutterWatch.stopped) {
                        // 用户关掉后又打开：恢复桥记录并补排 dump
                        FlutterWatch.resume()
                    }
                } else if (FlutterWatch.installed) {
                    // 用户刚关闭 Flutter 适配：立即停 dump 与桥记录，
                    // 不用重启应用（已挂载的钩子先空转，重启后彻底移除）
                    FlutterWatch.stop()
                }
            }
        }
        appliedAt = cfg.updatedAt
        configApplied = true
        if (announce) {
            say("已套用新配置（updatedAt=${cfg.updatedAt}），已就地生效")
            toast(ctx, "日志猎手：已套用新配置")
        }
    }

    /**
     * 启动后持续在后台找配置并跟踪变化：找到了就地更新，已装的 Hook 立即按新配置工作（无需重启应用）。
     *
     * P1-1 修复：旧实现找到一次配置就 `return` 停止轮询，「配置热更新」实际只生效一次，
     * 之后用户改配置只能靠「刷新配置」按钮手动触发；而设置页/帮助文案却承诺
     * 「最多 10 分钟内自动套用」——那其实是 120×5s 的**启动期搜索上限**，被误植成了热更新周期。
     * 现改为持续轮询：未套用过配置时 5 秒一轮密集查找；已套用后放慢到 15 秒一轮，
     * 且仅当 updatedAt 变化才重新应用（无变化时零成本空转）。
     */
    private fun watchConfig(env: TargetEnv, ctx: Context) {
        if (watching) return
        watching = true
        val task = object : Runnable {
            override fun run() {
                runCatching {
                    val (cfg, source) = HookEnv.loadConfig(ctx, HookEnv.effPkg())
                    if (source != GlobalConfig.NO_CONFIG && (!configApplied || cfg.updatedAt != appliedAt)) {
                        HookEnv.config = cfg
                        HookEnv.configSource = source
                        applyConfig(ctx, cfg, announce = true)
                    }
                }
                val interval = if (configApplied) 15_000L else 5_000L
                Handler(Looper.getMainLooper()).postDelayed(this, interval)
            }
        }
        Handler(Looper.getMainLooper()).postDelayed(task, 5000)
    }

    /** 返回 null 表示可以注入，否则返回原因 */
    private fun check(cfg: GlobalConfig, env: TargetEnv): String? {
        if (!cfg.enabled) return "主程序总开关是关闭的"
        val noConfig = HookEnv.configSource == GlobalConfig.NO_CONFIG
        if (noConfig) {
            // 由 onReady 兜底处理（默认方案注入），这里只返回哨兵
            return REASON_NO_CONFIG
        }
        val target = HookEnv.effPkg()
        // 作用域匹配「真实目标」与「宿主/载体」任一命中即可：
        // 用户在作用域页勾选容器内应用（真实包名）或勾选容器本身，都应生效。
        val scoped = cfg.scopeAll || cfg.inScope(target) || cfg.inScope(env.packageName)
        if (!scoped) {
            // 虚拟容器内 Hook：用户把模块装进莲藕/BlackBox 这类容器，意图就是记录
            // 容器里的各个应用，不可能逐个手选；且模块已跑在容器进程里本身就是明证。
            // 检测信号：maps 特征，或「真实目标 != 宿主包名」（插件/容器环境的确证）。
            if (HookEnv.virtualEnv || target != env.packageName) {
                say("虚拟容器环境（宿主=${env.packageName}，目标=$target）：未手选进作用域，已自动放行")
                return null
            }
            return "该应用不在作用域里（已选 ${cfg.scopes.size} 个：${cfg.scopes.keys.take(3).joinToString("、")}）"
        }
        val p = cfg.profileFor(target)
        if (!p.enabled) return "该应用的配置被单独关闭了"
        val clone = HookEnv.isCloneProcess(env.processName)
        if (p.onlyMainProcess && !env.isMainProcess && !(p.allowVirtualProcess && clone)) {
            return "仅主进程生效，当前进程 ${env.processName} 被跳过"
        }
        if (!Matcher.allowProcess(p, env.processName)) {
            return "进程名被过滤规则排除：${env.processName}"
        }
        return null
    }

    fun start(env: TargetEnv, ctx: Context, cfg: GlobalConfig, p: Profile) {
        try {
            LogEngine.start(ctx, cfg, p)
            Instrumentor.start(env, p)
            CrashTrap.install()
            Bridge.start(ctx, HookEnv.effPkg(), cfg)
            // so 层日志（3.0 起默认关闭，需手动开启）：拦截 native 库加载 + maps 快照对比
            runCatching {
                if (p.soLog) {
                    SoWatcher.install(env)
                    ModuleMap.start()
                }
            }.onFailure { say("so 层日志装载失败：$it") }
            // 3.0 高级功能：运行时插入 / 动态脱壳（加固应用内存层直接记录）
            runCatching {
                if (p.unpackEnabled) {
                    ShellHunter.install(env, p)
                }
            }.onFailure { say("运行时插入（脱壳）装载失败：$it") }
            // 3.0 高级功能：Flutter 全栈检测与适配
            runCatching {
                if (p.flutterAdapt) {
                    FlutterWatch.install(env, p)
                }
            }.onFailure { say("Flutter 适配装载失败：$it") }
            // 业务 Hook 规则包（高级功能，默认关闭；勾选后才挂载。F1：含用户导入的自定义包）
            runCatching { RulePack.install(env, p, cfg.customPacks) }
                .onFailure { say("业务规则包装载失败：$it") }

            val safe = HookEnv.isSafeBoot(ctx)
            if (safe) {
                say("上次发生崩溃 → 本次进入最小模式：只记录日志，不装悬浮窗、不 Hook 页面与点击")
                toast(ctx, "日志猎手：上次崩溃，本次以最小模式运行（可在主程序设置里恢复完整模式）")
            } else {
                // 悬浮窗整体隔离：任何异常都不能影响目标应用
                runCatching { FloatController.install(env, cfg) }
                    .onFailure { say("悬浮窗装载失败：$it") }
            }
            // P2-7 修复：旧实现只在这里补 onlyRecordWhenOpen，主动捕获的暂停在 Bridge.start
            // 里另设一次，两处割裂。现统一由 reevaluatePaused() 按
            // 「主动捕获默认暂停 / 仅面板打开时记录」一次性推导。
            LogEngine.reevaluatePaused()

            LogEngine.submit(
                LogRecord.info(
                    HookEnv.effPkg(), env.processName,
                    "已注入 | 引擎: ${Hookers.current.name()} | 配置: ${HookEnv.configSource} | 方案: ${p.mode} | 捕获: ${p.captureMode}"
                ),
                force = true
            )
            say("注入已启动，等待类装载")

            Handler(Looper.getMainLooper()).postDelayed({
                say("战果：" + Instrumentor.statsLine() + " / ${LogEngine.total} 条；文件=${LogEngine.filePath()}")
                if (Instrumentor.hookedClassCount == 0 && !HookEnv.isSafeBoot(ctx)) {
                    // 一个类都没挂上：启用保底记录，保证用户至少能看到页面与点击日志
                    runCatching { Instrumentor.installFallback(env) }
                        .onFailure { say("保底记录装载失败：$it") }
                }
                if (p.showInjectToast) {
                    val path = LogEngine.filePath()
                    val n = Instrumentor.hookedClassCount
                    val body = if (n == 0) {
                        "暂未挂载到类（${Instrumentor.statsLine()}）。" +
                                "可到「该应用配置 → 注入范围」填入具体包名，或关闭安全模式"
                    } else {
                        "已挂载 $n 个类 / ${Instrumentor.hookedMethodCount} 个方法"
                    }
                    toast(
                        ctx,
                        "日志猎手已注入：$body" +
                                (if (path.isNotBlank()) "\n日志：$path" else "\n（未开启文件输出）")
                    )
                }
            }, 3000)
        } catch (t: Throwable) {
            say("启动失败：$t")
        }
    }

    private fun toast(ctx: Context, msg: String) {
        runCatching {
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
