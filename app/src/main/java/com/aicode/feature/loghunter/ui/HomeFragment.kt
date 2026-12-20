package com.aicode.feature.loghunter.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.snackbar.Snackbar
import com.aicode.R
import com.aicode.feature.loghunter.common.AppLog
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.LogRecord
import com.aicode.feature.loghunter.data.AppRepository
import com.aicode.feature.loghunter.data.CommandStore
import com.aicode.feature.loghunter.data.ConfigStore
import com.aicode.feature.loghunter.data.Env
import com.aicode.feature.loghunter.data.EnvInfo
import com.aicode.feature.loghunter.data.ExportStore
import com.aicode.feature.loghunter.data.Framework
import com.aicode.feature.loghunter.data.LogRepository
import com.aicode.feature.loghunter.data.RootShell
import com.aicode.feature.loghunter.data.StatusStore
import com.aicode.feature.loghunter.hook.MediaStoreIo
import com.aicode.databinding.FragmentHomeBinding
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HomeFragment : Fragment(), Refreshable {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!
    private val handler = Handler(Looper.getMainLooper())
    private var ticker: Runnable? = null

    /** 后台加载重 IO 的防重入标志（首页 5 秒 ticker + onResume 可能重叠触发） */
    private var loading = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.btnGoScope.setOnClickListener {
            (activity as? MainActivity)?.switchToPublic(R.id.nav_scope)
        }
        binding.btnDiagnose.setOnClickListener { TextActivity.open(requireContext(), "自检诊断", diagnoseText()) }
        binding.btnHelp.setOnClickListener { TextActivity.open(requireContext(), "使用说明", HelpText.content()) }
        binding.btnMoreLogs.setOnClickListener {
            (activity as? MainActivity)?.switchToPublic(R.id.nav_logs)
        }
        binding.btnExportAll.setOnClickListener { exportAll() }
        binding.btnInject.setOnClickListener { InjectActivity.open(requireContext()) }
        binding.btnRootInject.setOnClickListener {
            RootInjectActivity.open(requireContext(), ConfigStore.selectedPackages().firstOrNull() ?: "")
        }
        binding.btnRootTools.setOnClickListener {
            TextActivity.open(requireContext(), "Root 能力说明", rootText())
        }
        binding.switchTotal.setOnCheckedChangeListener { _, v ->
            ConfigStore.update { it.enabled = v }
            refresh()
        }
        // 一键开始：3 步变 1 步。自动完成 开总开关 → 检查通道 → 引导作用域 → 去日志页
        binding.btnQuickStart.setOnClickListener { quickStart() }
        if (!RootShell.checked) RootShell.check {
            // 顺带在后台预热环境判定（枚举已装应用较慢，只做一次）
            Env.detect(requireContext().applicationContext)
            activity?.runOnUiThread { refresh() }
        }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        startTicker()
        refresh()
    }

    override fun onPause() {
        stopTicker()
        super.onPause()
    }

    /** 页面可见时每 5 秒刷新一次运行状态，让注入进度可见（2.2.0 P1-5：旧为 2 秒且全量重读日志计数，主线程卡顿） */
    private fun startTicker() {
        stopTicker()
        ticker = object : Runnable {
            override fun run() {
                if (_binding != null) refresh()
                handler.postDelayed(this, 5000)
            }
        }
        handler.postDelayed(ticker!!, 5000)
    }

    private fun stopTicker() {
        ticker?.let { handler.removeCallbacks(it) }
        ticker = null
    }

    /**
     * 刷新首页。
     *
     * 历史缺陷（用户实测「有时候会卡死」）：旧实现把以下重活全放在主线程，
     * 且 ticker 每 5 秒重复一遍——
     * · Env.detect：枚举全部已装应用 + 逐个读应用名（首次可达数百毫秒）；
     * · LogRepository.countAll / recent：遍历 filesDir/bridge 下所有日志文件；
     * · LogRepository.mirrorFiles：MediaStore 查询下载目录；
     * · StatusStore.all：读取所有状态 JSON。
     * 现在：纯内存数据立即刷新；重 IO 全部进后台线程，完成后回主线程。
     */
    override fun refresh() {
        if (_binding == null) return
        val ctx = requireContext()
        val cfg = ConfigStore.get()

        // ===== 立即刷新纯内存数据（无 IO，不卡界面）=====
        binding.switchTotal.isChecked = cfg.enabled
        binding.tvStatScope.text = cfg.scopes.size.toString()
        binding.tvStatMode.text = cfg.defaultProfile.mode
        // 环境判定已有缓存就直接展示（MainActivity 启动时已在后台预热过）
        Env.peek()?.let { applyEnv(it) }

        // ===== 重 IO 放后台，防重入 =====
        if (loading) return
        loading = true
        Thread {
            val env = runCatching { Env.peek() ?: Env.detect(ctx) }.getOrNull()
            if (env == null) AppLog.e("环境判定失败（首页刷新）")
            val total = runCatching { LogRepository.countAll(ctx) }.getOrDefault(-1)
            val files = runCatching { LogRepository.mirrorFiles(ctx) }.getOrDefault(emptyList())
            val recent = runCatching { LogRepository.recent(ctx, 3) }.getOrDefault(emptyList())
            val all = runCatching { StatusStore.all(ctx) }.getOrDefault(emptyList())
            activity?.runOnUiThread {
                loading = false
                if (_binding == null) return@runOnUiThread
                runCatching {
                    env?.let { applyEnv(it) }
                    binding.tvStatLogs.text = total.toString()
                    binding.tvStatFiles.text = files.size.toString()
                    applyRecent(recent)
                    buildRunningList(all)
                }.onFailure { AppLog.e("首页刷新 UI 更新失败", it) }
            }
        }.start()
    }

    /** 环境三态展示：alive=通道可用(绿) / unknown=待确认(黄) / none=无通道(红) */
    private fun applyEnv(env: EnvInfo) {
        val ctx = requireContext()
        // P0-1 修复：不再用 Class.forName 误判框架；unknown 时总开关保持可操作，
        // 用户打开软件即可直接开启功能，通道状态仅作提示，不阻断使用。
        when (env.state) {
            "alive" -> {
                binding.tvModuleStatus.text = "通道可用"
                binding.tvModuleHint.text = env.detail + "\n跨进程注入通道：" + env.channel
                binding.tvModuleBadge.text = "通道可用"
                binding.tvModuleBadge.background.setTint(ContextCompat.getColor(ctx, R.color.ok))
            }
            "unknown" -> {
                binding.tvModuleStatus.text = "通道待确认"
                binding.tvModuleHint.text = env.detail + "\n跨进程注入通道：" + env.channel
                binding.tvModuleBadge.text = "待确认"
                binding.tvModuleBadge.background.setTint(ContextCompat.getColor(ctx, R.color.warn))
            }
            else -> {
                binding.tvModuleStatus.text = "未检测到注入通道"
                binding.tvModuleHint.text = env.detail
                binding.tvModuleBadge.text = "无通道"
                binding.tvModuleBadge.background.setTint(ContextCompat.getColor(ctx, R.color.danger))
            }
        }
        // 总开关永远可操作（2.2.0 P0-1：旧代码在 canHook=false 时禁用并强制取消开关，
        // 用户装好框架也被自己的 App 告知不能用）。无通道时仅提示，不阻断。
        binding.switchTotal.isEnabled = true

        val rootOk = RootShell.checked && RootShell.available
        binding.tvRunMode.text = "注入通道：" + env.channel +
                (if (env.virtual) "\n分身框架：${env.virtualNames.take(3).joinToString("、")}" else "") +
                (if (rootOk) "\nRoot：su 可用（可授权悬浮窗/存储、拉回私有日志、自动重启应用）" else "")
        binding.tvRootState.text = when {
            !RootShell.checked -> "Root 状态：检测中…（有没有 Root 只决定用哪种方式拿注入通道）"
            rootOk -> "Root 状态：已 Root（su 可用）"
            RootShell.isRootedLikely() -> "Root 状态：疑似已 Root，但未授权本应用 su"
            else -> "Root 状态：未 Root" + (if (env.virtual) "，但已检测到分身框架，靠它跨进程 Hook" else "，且未发现分身框架 → 无法 Hook")
        }
        binding.btnRootTools.text = if (rootOk) "Root 工具与说明（可用）" else "Root 工具与说明"
    }

    private fun applyRecent(recent: List<LogRecord>) {
        listOf(binding.tvRecent1, binding.tvRecent2, binding.tvRecent3).forEachIndexed { i, tv ->
            tv.text = recent.getOrNull(i)?.oneLine() ?: ""
        }
        if (recent.isEmpty()) binding.tvRecent1.text = "暂无日志，去「作用域」勾选应用后重启它"
    }

    private fun buildRunningList(all: List<Pair<String, org.json.JSONObject>>) {
        val ctx = context ?: return
        val box = binding.boxRunning
        box.removeAllViews()
        val alive = all.filter { StatusStore.alive(it.second) }
        if (alive.isEmpty()) {
            binding.tvNoRunning.visibility = View.VISIBLE
            val dead = all.filter { !StatusStore.alive(it.second) }
            if (dead.isNotEmpty()) {
                binding.tvNoRunning.text = "最近运行过但已退出：" +
                        dead.joinToString("、") { AppRepository.nameOf(ctx, it.first) } +
                        "。若从未出现在这里，说明模块没被框架加载，请看「自检诊断」。"
            } else {
                binding.tvNoRunning.text =
                    "暂无应用在运行。勾选作用域后，强制停止并重新打开目标应用即可看到进度。"
            }
            return
        }
        binding.tvNoRunning.visibility = View.GONE
        alive.forEach { (pkg, o) -> box.addView(runningRow(pkg, o)) }
    }

    private fun runningRow(pkg: String, o: JSONObject): View {
        val ctx = requireContext()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, ctx.dp(8f), 0, ctx.dp(8f))
        }
        val name = AppRepository.nameOf(ctx, pkg)
        val paused = o.optBoolean("paused", false)
        val recording = if (paused) "已暂停" else "记录中"
        val t = SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date(o.optLong("t", 0L)))
        val file = o.optString("file", "")
        val classes = o.optInt("classes", 0)
        val methods = o.optInt("methods", 0)
        val total = o.optLong("total", 0L)
        val kb = o.optLong("bytes", 0L) / 1024
        val floatMode = o.optString("floatMode", "")

        box.addView(clickRow(ctx, "$name（$recording）",
            "$pkg · 进程 ${o.optString("process")} · 心跳 $t") { })
        box.addView(TextView(ctx).apply {
            text = "已注入 $classes 个类 / $methods 个方法 · 共 $total 条 · 悬浮窗：$floatMode"
            textSize = 12f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_sub))
        })
        box.addView(TextView(ctx).apply {
            text = if (file.isBlank()) "日志文件：未开启文件输出（仅面板 / Logcat）"
            else "日志文件：$file（$kb KB，点击复制路径）"
            textSize = 12f
            setTextColor(ContextCompat.getColor(ctx, R.color.brand))
            setOnClickListener { if (file.isNotBlank()) copyToClipboard(ctx, file, "已复制路径") }
        })

        val rootOk = RootShell.checked && RootShell.available
        box.addView(buttonsRow(ctx,
            (if (paused) "开始" else "停止") to {
                CommandStore.push(pkg, if (paused) "开始" else "停止")
                Toast.makeText(ctx, "已下发「${if (paused) "开始" else "停止"}」命令", Toast.LENGTH_SHORT).show()
            },
            "显示面板" to {
                CommandStore.push(pkg, "显示面板")
                Toast.makeText(ctx, "已远程请求显示面板；若仍不出现，把注入方式改为「页面内注入」", Toast.LENGTH_SHORT).show()
            },
            "写盘" to {
                CommandStore.push(pkg, "写盘")
                Toast.makeText(ctx, "已要求立即写入文件", Toast.LENGTH_SHORT).show()
            }
        ))
        box.addView(buttonsRow(ctx,
            "清空" to { CommandStore.push(pkg, "清空") },
            "刷新配置" to { CommandStore.push(pkg, "刷新配置") },
            (if (rootOk) "重启应用" else "重启(需Root)") to { restartApp(pkg, name, rootOk) }
        ))
        box.addView(buttonsRow(ctx,
            "导出日志" to { exportPkg(pkg) },
            "选方法" to { MethodPickerActivity.open(ctx, pkg) },
            "查看日志" to { LogViewerActivity.open(ctx, pkg) }
        ))
        box.addView(buttonsRow(ctx,
            "恢复完整模式" to {
                CommandStore.push(pkg, "恢复完整模式")
                Toast.makeText(ctx, "已清除最小模式，重启目标应用后恢复悬浮窗", Toast.LENGTH_LONG).show()
            },
            "最小模式" to {
                CommandStore.push(pkg, "最小模式")
                Toast.makeText(ctx, "已开启最小模式（只记录日志），重启目标应用后生效", Toast.LENGTH_LONG).show()
            }
        ))
        return box
    }

    private fun restartApp(pkg: String, name: String, rootOk: Boolean) {
        val ctx = context ?: return
        if (!rootOk) {
            Toast.makeText(ctx, "需要 Root：请先在 Root 管理器授权本应用 su", Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            val (ok, out) = RootShell.restart(pkg)
            activity?.runOnUiThread {
                Toast.makeText(ctx, if (ok) "已重启 $name" else "重启失败：$out", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    /**
     * 导出某个应用的日志：不需要 Root，写到授权目录与下载目录。
     *
     * 历史缺陷（P2-6）：旧实现把 readAll（读全量日志文件）+ 排序 + 逐条 format
     * 全放在主线程，万级记录时直接 ANR。现在全链路进后台线程，完成后回主线程。
     */
    private fun exportPkg(pkg: String) {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        val appName = AppRepository.nameOf(appCtx, pkg)
        Toast.makeText(ctx, "正在导出，请稍候…", Toast.LENGTH_SHORT).show()
        Thread {
            val all = runCatching { LogRepository.readAll(appCtx, pkg) }.getOrNull() ?: emptyList()
            if (all.isEmpty()) {
                activity?.runOnUiThread {
                    Toast.makeText(appCtx, "主程序还没收到 $appName 的日志", Toast.LENGTH_SHORT).show()
                }
                return@Thread
            }
            val cfg = ConfigStore.get()
            val name = "日志猎手-$pkg-${LogRepository.stamp()}.txt"
            val sb = StringBuilder()
            all.sortedBy { it.timeMs }.forEach { sb.append(it.format(cfg.output.format)) }
            val text = sb.toString()
            val where = ArrayList<String>()
            if (ExportStore.usable(appCtx) && ExportStore.write(appCtx, name, "text/plain", text)) {
                where.add(ExportStore.savedPath(appCtx) + "/" + name)
            }
            if (MediaStoreIo.create(appCtx, Const.MIRROR_ROOT + "/导出", name, text) != null) {
                where.add("下载/${Const.MIRROR_ROOT}/导出/$name")
            }
            val shared = runCatching { LogRepository.exportFile(appCtx, name, all, cfg.output.format) }.getOrNull()
            activity?.runOnUiThread {
                if (_binding == null) return@runOnUiThread
                shared?.let { runCatching { shareFile(appCtx, it) } }
                Toast.makeText(
                    appCtx,
                    if (where.isEmpty()) "导出失败：请先到「日志」页设置导出目录"
                    else "已导出 ${all.size} 条：\n${where.joinToString("\n")}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }.start()
    }

    /**
     * 导出全部日志（P2-6：旧实现主线程遍历所有包 readAll + zip 打包，大数据量 ANR）。
     * 现在枚举与读取全部进后台线程，完成后回主线程提示并弹分享。
     */
    private fun exportAll() {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        Snackbar.make(binding.root, "正在导出，请稍候…", Snackbar.LENGTH_SHORT).show()
        Thread {
            val pkgs = runCatching { LogRepository.packages(appCtx) }.getOrNull() ?: emptyList()
            val all = ArrayList<LogRecord>()
            pkgs.forEach { all.addAll(LogRepository.readAll(appCtx, it)) }
            activity?.runOnUiThread {
                if (_binding == null) return@runOnUiThread
                if (all.isEmpty()) {
                    Snackbar.make(binding.root, "还没有任何日志", Snackbar.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val cfg = ConfigStore.get()
                val name = "日志猎手-全部-${LogRepository.stamp()}.${cfg.ui.exportFormat}"
                val file = if (name.endsWith(".zip")) LogRepository.exportZip(appCtx, name, all, cfg.output.format)
                else LogRepository.exportFile(appCtx, name, all, cfg.output.format)
                Snackbar.make(binding.root, "已导出 ${all.size} 条到 ${file.absolutePath}", Snackbar.LENGTH_LONG).show()
                runCatching { shareFile(appCtx, file) }
            }
        }.start()
    }

    /** 一键开始（新手向）：把「开开关 → 查通道 → 勾作用域 → 看日志」压缩成一次点击 */
    private fun quickStart() {
        val ctx = requireContext()
        // 1. 开启总开关（幂等）
        if (!ConfigStore.get().enabled) {
            ConfigStore.update { it.enabled = true }
        }
        refresh()
        // 2. 检查注入通道，给出针对性引导
        val env = Env.peek() ?: Env.detect(ctx)
        when (env.state) {
            "none" -> {
                Snackbar.make(
                    binding.root,
                    "还没有注入通道：请先安装 LSPosed（需 Root）或任一分身框架，再把本模块加进去。点「使用说明」看图文步骤。",
                    Snackbar.LENGTH_LONG
                ).show()
                return
            }
            "unknown" -> {
                Snackbar.make(
                    binding.root,
                    "通道待确认：请打开框架/分身的模块管理，确认本模块已启用且作用域勾了目标应用，然后重启目标应用。",
                    Snackbar.LENGTH_LONG
                ).show()
            }
        }
        // 3. 没勾作用域 → 先去勾；已勾 → 直接去日志页
        val scoped = ConfigStore.get().scopes.isNotEmpty()
        if (!scoped) {
            Toast.makeText(ctx, "第一步：勾选要 Hook 的应用", Toast.LENGTH_SHORT).show()
            (activity as? MainActivity)?.switchToPublic(R.id.nav_scope)
        } else {
            (activity as? MainActivity)?.switchToPublic(R.id.nav_logs)
        }
    }

    private fun diagnoseText(): String = Framework.diagnose(requireContext())

    private fun rootText(): String = buildString {
        append("【Root 与免 Root，到底是什么关系】\n\n")
        append("1. 注入能力来自框架，不是来自 Root。\n")
        append("   本模块是 Xposed / LSPosed 模块，进程注入由框架完成；\n")
        append("   LSPosed 依赖 Magisk（通常要 Root），LSPatch / 虚拟分身则完全免 Root。\n")
        append("   因此“有 Root 能用、没 Root 也能用”是正常的：\n")
        append("   Root 决定的是框架怎么装，以及下面这些增强能力能不能用。\n\n")
        append("2. Root 带来的额外能力（免 Root 时按钮会置灰并说明原因）：\n")
        append("   · 一键授予目标应用悬浮窗权限（appops set … SYSTEM_ALERT_WINDOW allow）\n")
        append("   · 一键授予存储权限，让 [SDCARD] 这类公共路径真正可写\n")
        append("   · 强制停止 / 重新启动目标应用，改完配置不必手动杀进程\n")
        append("   · 把目标应用私有目录里的日志直接拉回「下载/日志猎手/」并放开权限\n\n")
        append("3. 免 Root 时为什么照样能写日志：\n")
        append("   日志默认写到 Android/data/目标包名/files/日志猎手/目标包名/file/\n")
        append("   下的 dex日志/（Java 方法）与 SO日志/（native 库）子目录，\n")
        append("   属于应用自己的专属目录，任何安卓版本都不需要存储权限。\n\n")
        append("4. 当前状态\n")
        append("   Root 检测：").append(
            when {
                !RootShell.checked -> "未检测"
                RootShell.available -> "已获取 root（su 可用）"
                RootShell.isRootedLikely() -> "疑似已 Root 但未授权 su"
                else -> "未 Root"
            }
        ).append('\n')
        append("   探测输出：").append(RootShell.lastOutput.ifBlank { "（无）" }).append('\n')
        append("   设备信息：").append(if (RootShell.available) RootShell.deviceInfo() else "（需要 Root）").append('\n')
    }
}
