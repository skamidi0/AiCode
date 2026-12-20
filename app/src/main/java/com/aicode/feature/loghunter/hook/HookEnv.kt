package com.aicode.feature.loghunter.hook

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.GlobalConfig
import com.aicode.feature.loghunter.common.Profile
import de.robv.android.xposed.XSharedPreferences
import org.json.JSONObject
import java.io.File

/** Hook 进程的运行环境与配置来源（多层降级，兼容虚拟分身 / 免 Root 框架）。 */
object HookEnv {

    @Volatile
    var context: Context? = null

    @Volatile
    var packageName: String = ""

    /**
     * 真正被 Hook 的应用包名。
     * 普通场景等于 [packageName]；在莲藕 / BlackBox / VirtualApp 系分身容器里，
     * 模块是加载进「容器」进程的（[packageName] 是容器包名），
     * 而容器内运行的应用才是用户真正想记录的目标——它的包名由被 Hook 的
     * Application / Activity 的 Context 给出，见 HookLauncher 的各触发点。
     */
    @Volatile
    var targetPackage: String = ""

    /** 生效包名：优先用真实目标，拿不到时退回宿主/载体包名 */
    fun effPkg(): String = targetPackage.ifBlank { packageName }

    @Volatile
    var processName: String = ""

    @Volatile
    var isMainProcess: Boolean = true

    @Volatile
    var config: GlobalConfig = GlobalConfig.default()

    @Volatile
    var profile: Profile = Profile()

    @Volatile
    var configSource: String = "默认配置"

    @Volatile
    var started: Boolean = false

    @Volatile
    var xposedVersion: Int = -1

    val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    /** 目标应用本地配置文件（悬浮窗改动会写到这里） */
    fun localConfigFile(ctx: Context): File = File(ctx.filesDir, "loghunter_target.json")

    /**
     * 安全启动标记：上次运行发生过崩溃，本次就进入**最小模式**
     * （只做方法级记录，不装悬浮窗、不 Hook 生命周期与点击），
     * 保证目标应用一定能正常打开，不会因为本模块反复崩溃。
     */
    fun safeBootFile(ctx: Context): java.io.File = java.io.File(ctx.filesDir, "loghunter_safeboot")

    fun isSafeBoot(ctx: Context?): Boolean {
        val c = ctx ?: return false
        return runCatching { safeBootFile(c).exists() }.getOrDefault(false)
    }

    fun setSafeBoot(ctx: Context?, on: Boolean, reason: String) {
        val c = ctx ?: return
        runCatching {
            val f = safeBootFile(c)
            if (on) f.writeText("$reason\n${java.util.Date()}")
            else if (f.exists()) f.delete()
        }
    }

    /**
     * 收集四个下行通道的候选配置，按 updatedAt 取**最新者胜**。
     *
     * 历史缺陷（2.2.0 P0-4）：旧实现按固定通道顺序硬优先级，目标应用本地配置恒优先于
     * 主程序配置——用户在悬浮面板保存一次设置后，主程序后续的所有修改都会被本地旧配置
     * 永久盖掉。现改为时间戳竞争：主程序每次保存都会刷新 updatedAt，谁的配置最新用谁的；
     * 时间戳相同（含都为 0）时保持通道顺序，主程序配置优先。
     *
     * 历史缺陷（2.2.0 P0-3）：旧实现在所有通道失败时返回默认配置，token 为空导致
     * BridgeSink 永久禁用、命令轮询直接返回，分身环境下状态/日志/命令三断。
     * 现由 [ensureToken] 在 token 为空时生成本地随机 token 并持久化，保证桥接链始终有身份。
     */
    fun loadConfig(ctx: Context?, pkg: String): Pair<GlobalConfig, String> {
        data class Cand(val cfg: GlobalConfig, val src: String, val at: Long)
        val cands = ArrayList<Cand>()

        // 1. XSharedPreferences（LSPosed / LSPatch 等常规场景）
        runCatching {
            val pref = XSharedPreferences(Const.APP_ID, Const.PREF_MAIN)
            pref.reload()
            val json = pref.getString(Const.KEY_CONFIG, null)
            if (!json.isNullOrBlank()) {
                val c = GlobalConfig.fromJson(JSONObject(json))
                cands.add(Cand(c, "主程序配置", c.updatedAt))
            }
        }

        // 2. 目标应用本地配置（悬浮窗内保存过；与主程序配置按 updatedAt 竞争）
        if (ctx != null) {
            runCatching {
                val f = localConfigFile(ctx)
                if (f.exists() && f.length() > 0) {
                    val c = GlobalConfig.fromJson(JSONObject(f.readText()))
                    cands.add(Cand(c, "目标应用本地配置", c.updatedAt))
                }
            }
        }

        // 3. 主程序 ContentProvider 桥接
        if (ctx != null) {
            runCatching {
                val uri = Uri.parse("content://${Const.BRIDGE_AUTHORITY}")
                val bundle = ctx.contentResolver.call(uri, Const.BRIDGE_METHOD_CONFIG, pkg, null)
                val json = bundle?.getString(Const.BRIDGE_KEY_JSON)
                if (!json.isNullOrBlank()) {
                    val c = GlobalConfig.fromJson(JSONObject(json))
                    cands.add(Cand(c, "主程序桥接", c.updatedAt))
                }
            }
        }

        // 4. 下载目录里的配置同步文件（MediaStore，Android 10+ 无需存储权限）
        if (ctx != null) {
            runCatching {
                val json = MediaStoreIo.readText(ctx, Const.MIRROR_ROOT, Const.MIRROR_CONFIG_NAME)
                if (!json.isNullOrBlank()) {
                    val c = GlobalConfig.fromJson(JSONObject(json))
                    cands.add(Cand(c, "下载目录配置同步", c.updatedAt))
                }
            }
        }

        if (cands.isEmpty()) {
            return ensureToken(ctx, GlobalConfig.default()) to GlobalConfig.NO_CONFIG
        }
        // maxWithOrNull 在多个相等最大值时返回第一个——主程序配置排在最前，同戳时主程序优先
        val best = cands.maxWithOrNull(compareBy { it.at })!!
        return ensureToken(ctx, best.cfg) to best.src
    }

    /** P0-3：token 为空时生成本地随机 token 并持久化，避免桥接三断 */
    private fun ensureToken(ctx: Context?, cfg: GlobalConfig): GlobalConfig {
        if (cfg.token.isNotBlank() || ctx == null) return cfg
        cfg.token = java.util.UUID.randomUUID().toString().replace("-", "").take(Const.TOKEN_COUNT)
        runCatching { saveLocal(ctx, cfg) }
        return cfg
    }

    /** 把当前配置写入目标应用本地文件（供悬浮窗的设置改动持久化） */
    fun saveLocal(ctx: Context, cfg: GlobalConfig) {
        runCatching {
            cfg.updatedAt = System.currentTimeMillis()
            localConfigFile(ctx).writeText(cfg.toJson().toString())
        }
    }

    @Volatile
    var virtualEnv: Boolean = false

    private val diagLock = Any()

    /**
     * 诊断输出：写进目标应用的 Android/data/<包名>/files/日志猎手/模块诊断.txt，
     * 即使完全没有注入也能看到模块走到哪一步、为什么退出。
     */
    fun diag(msg: String) {
        val line = "${java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())} $msg"
        synchronized(diagLock) {
            android.util.Log.d("日志猎手", line)
        }
        val ctx = context ?: return
        // 1) 目标应用私有目录
        runCatching {
            val dir = java.io.File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "日志猎手")
            if (!dir.exists() && !dir.mkdirs()) return
            java.io.File(dir, "模块诊断.txt").appendText(line + "\n")
        }
        // 2) 同时写一份到「下载/日志猎手/」，不用 adb、不用 Root，文件管理器直接能看
        runCatching {
            MediaStoreIo.append(ctx, com.aicode.feature.loghunter.common.Const.MIRROR_ROOT, "模块诊断-${packageName}.txt", line + "\n")
        }
    }

    fun runOnMain(runnable: Runnable) {
        mainHandler.post(runnable)
    }

    private val CLONE_SUFFIX = listOf(
        ":puppet", ":virtual", ":clone", ":dual", ":parallel", ":multi", ":space",
        ":lbe", ":va", ":v", ":client", ":sub", ":plugin", ":bg", ":x", ":y", ":z"
    )

    /** 判断是否为分身框架创建的克隆进程（用于“仅主进程”时的放行判断） */
    fun isCloneProcess(processName: String): Boolean {
        val tail = processName.substringAfterLast(':')
        if (tail.isEmpty() || tail == processName) return false
        return CLONE_SUFFIX.any { processName.endsWith(it) } ||
                tail.matches(Regex("^[0-9]+$")) ||
                tail.length <= 3
    }

    /** 自己是否跑在分身/克隆环境里（读 /proc/self/maps 判断） */
    fun selfInVirtual(): Boolean {
        return try {
            val maps = java.io.File("/proc/self/maps").readText()
            val marks = listOf(
                "virtual", "lbe", "lspatch", "vaexposed", "blackbox", "bbox",
                "itoo", "lianou", "parallel", "dualaid", "vmos", "clone",
                "dual", "icebox", "sandbox"
            )
            marks.any { maps.contains(it, true) }
        } catch (_: Throwable) {
            false
        }
    }
}
