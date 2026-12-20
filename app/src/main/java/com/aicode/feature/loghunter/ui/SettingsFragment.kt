package com.aicode.feature.loghunter.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import com.aicode.BuildConfig
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.PackParser
import com.aicode.feature.loghunter.common.Profile
import com.aicode.feature.loghunter.data.ConfigStore
import com.aicode.feature.loghunter.data.Env
import com.aicode.feature.loghunter.data.EnvInfo
import com.aicode.R
import com.aicode.feature.loghunter.data.ExportStore
import com.aicode.feature.loghunter.data.Framework
import com.aicode.feature.loghunter.data.RootShell
import com.aicode.feature.loghunter.hook.RulePack

/** 全局设置。 */
class SettingsFragment : Fragment(), Refreshable {

    /** 导出目录授权：一次选择，长期可写，不需要任何存储权限、不需要 Root */
    private val pickDir = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val ctx = context ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        ExportStore.save(ctx, uri)
        Toast.makeText(ctx, "已设置导出目录：${ExportStore.savedPath(ctx)}", Toast.LENGTH_LONG).show()
        rebuild()
    }

    /** F1：自定义规则包文件导入（系统文件选择器选一个 .json / .txt） */
    private val pickPackFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val ctx = context ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        val text = runCatching {
            ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
        if (text.isNullOrBlank()) {
            Toast.makeText(ctx, "读取文件失败或文件为空", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        importPackText(text)
    }

    private var box: LinearLayout? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val scroll = ScrollView(ctx)
        val b = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(12f), ctx.dp(8f), ctx.dp(12f), ctx.dp(40f))
        }
        scroll.addView(b)
        box = b
        return scroll
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun refresh() {
        rebuild()
    }

    private fun rebuild() {
        val ctx = context ?: return
        val b = box ?: return
        b.removeAllViews()
        val cfg = ConfigStore.get()
        val out = cfg.output
        val ui = cfg.ui

        val env = Env.peek() ?: run {
            // 环境判定较重（枚举已装应用），放后台执行；完成前先展示占位，完成后自动重建本页
            Thread {
                runCatching { Env.detect(ctx.applicationContext) }
                    .onFailure { com.aicode.feature.loghunter.common.AppLog.e("环境判定失败（设置页）", it) }
                activity?.runOnUiThread { if (isAdded) rebuild() }
            }.start()
            EnvInfo(detail = "环境判定中…（后台进行，稍后自动刷新）")
        }
        // ===== 三层组织（2.3 新手向重构）：基础 / 高级 / 实验 =====
        // 90% 用户只动「基础」；「高级」给有明确目的的人；「实验」是可选强化功能，默认全关。
        b.addView(sectionTitle(ctx, "基础设置"))
        b.addView(sectionCard(ctx, "导出目录（不需要 Root / 不需要存储权限）",
            sectionHint(ctx,
                "Android 10 以后应用只能看到自己写的下载文件，所以主程序读不到 Hook 进程写的日志。" +
                        "在这里指定一个文件夹，导出的日志就直接落到那里，文件管理器随时可打开。"),
            clickRow(ctx,
                if (ExportStore.usable(ctx)) "当前：${ExportStore.savedPath(ctx)}"
                else "还没设置（点击用系统文件选择器选一个文件夹）",
                "一次授权，长期有效") {
                runCatching { pickDir.launch(null) }
            }
        ))

        b.addView(sectionCard(ctx, "给应用选方法（不需要 Hook / 不需要 Root）",
            sectionHint(ctx, "纯离线解析目标 APK 的 dex，列出方法让你勾选。应用没运行、没 Root 都能用。"),
            buttonsRow(ctx,
                "选择应用" to { (activity as? MainActivity)?.switchToPublic(R.id.nav_scope) },
                "查看说明" to { TextActivity.open(ctx, "方法选择器说明", HelpText.content()) }
            )
        ))

        b.addView(sectionCard(ctx, "类名与 so 过滤（2.3 起默认全量抓取）",
            sectionHint(ctx,
                "dex（Java/Kotlin 方法）与 so（native 库加载）默认全部记录，不挑食。" +
                        "日志太杂或目标应用变卡时，到「作用域页 → 该应用配置 → 类与方法 / so 层日志」里，" +
                        "排除系统类名或自定义类名收敛范围；「快速排除系统类名」可一键勾选常用系统库。"),
            buttonsRow(ctx,
                "去作用域页配置" to { (activity as? MainActivity)?.switchToPublic(R.id.nav_scope) },
                "查看过滤说明" to { TextActivity.open(ctx, "类名与 so 过滤说明", HelpText.filterHelp()) }
            )
        ))

        b.addView(sectionCard(ctx, "当前环境",
            sectionHint(ctx, "本页只设置「新应用的默认值」与全局项。已经在跑的应用，请到首页「正在记录的应用 → 配置」或悬浮面板里实时改，改完立即生效。"),
            clickRow(ctx, "跨进程注入通道：" + env.channel, env.detail) {
                TextActivity.open(ctx, "环境自检", Framework.diagnose(ctx))
            },
            clickRow(ctx, "排查「Hook 无任何反应」",
                "看 Logcat：adb logcat -s 日志猎手:E；或看目标应用内的 模块诊断.txt") {
                TextActivity.open(ctx, "排查无反应", troubleText())
            },
            clickRow(ctx, "查看主程序日志（卡死 / 出错时看这里）",
                "记录主程序自己的异常与关键事件，含时间与堆栈，可复制后贴给别人帮忙看") {
                TextActivity.open(ctx, "主程序日志", com.aicode.feature.loghunter.common.AppLog.read())
            },
            clickRow(ctx,
                if (env.virtual) "已检测到分身框架：${env.virtualNames.take(5).joinToString("、")}"
                else "未发现分身框架（可用分身框架模拟 Root 做跨进程 Hook）",
                "没有 Root 时，分身框架是拿到注入通道的主要方式") {
                TextActivity.open(ctx, "使用说明", HelpText.content())
            }
        ))

        b.addView(sectionCard(ctx, "全局",
            switchRow(ctx, "总开关", "关闭后所有目标应用都会停止记录", cfg.enabled) {
                ConfigStore.update { c -> c.enabled = it }
            },
            switchRow(ctx, "对所有应用生效", "3.0 起默认开启（Hook 机制解耦）：不必逐个勾选作用域，注入后自动适配；关闭后恢复为仅对勾选的应用生效", cfg.scopeAll) {
                ConfigStore.update { c -> c.scopeAll = it }
            },
            switchRow(ctx, "配置下发失败时仍注入", "分身环境存储隔离、读不到主程序配置时，仍按默认方案注入（救急用）", cfg.fallbackInject) {
                ConfigStore.update { c -> c.fallbackInject = it }
            },
            switchRow(ctx, "不注入时提示原因", "在目标应用里弹 Toast 说明为什么没注入，排查必开", cfg.showSkipToast) {
                ConfigStore.update { c -> c.showSkipToast = it }
            },
            spinnerRow(ctx, "默认注入方案（新加入作用域的应用使用）", Const.MODES, cfg.defaultProfile.mode) {
                ConfigStore.update { c ->
                    c.defaultProfile.mode = it
                    Profile.applyPreset(c.defaultProfile)
                }
                rebuild()
            },
            sectionHint(ctx, "已选择 ${cfg.scopes.size} 个应用，可在「作用域」页逐个微调")
        ))

        b.addView(sectionTitle(ctx, "高级设置"))
        b.addView(sectionCard(ctx, "日志输出",
            switchRow(ctx, "写入日志文件", "默认写应用专属目录，无需存储权限", out.writeFile) {
                ConfigStore.update { c -> c.output.writeFile = it }
            },
            editRow(ctx, "dex 日志路径模板", out.pathTemplate) {
                ConfigStore.update { c -> c.output.pathTemplate = it }
            },
            sectionHint(ctx, "可用占位符：[EXT_FILES] [FILES] [CACHE] [SDCARD] [PACKAGE] [PROCESS] [DATE] [TIME] [PID]"),
            editRow(ctx, "SO 日志路径模板（so 层日志单独存放）", out.soPathTemplate) {
                ConfigStore.update { c -> c.output.soPathTemplate = it }
            },
            sectionHint(ctx,
                "3.0 起 dex 与 SO 日志彻底分离：dex 日志写「dex日志」目录，so 日志写「SO日志」目录，" +
                        "文件名分别为「时间-应用名-dex.log」与「时间-应用名-SO.log」。so 采集默认关闭，需手动开启。"),
            sliderRow(ctx, "单个日志文件大小上限（MB）", 1f, 64f, (out.rotateBytes / 1024 / 1024).toFloat()) {
                ConfigStore.update { c -> c.output.rotateBytes = it.toInt() * 1024 * 1024 }
            },
            sliderRow(ctx, "最多保留的历史文件", 1f, 30f, out.keepFiles.toFloat()) {
                ConfigStore.update { c -> c.output.keepFiles = it.toInt() }
            },
            switchRow(ctx, "每天自动新建文件", "", out.rotateDaily) {
                ConfigStore.update { c -> c.output.rotateDaily = it }
            },
            switchRow(ctx, "同时输出到 Logcat", "可用电脑 adb logcat 抓取", out.logcat) {
                ConfigStore.update { c -> c.output.logcat = it }
            },
            switchRow(ctx, "同步到下载目录", "Android 10 及以上无需存储权限", out.mirrorDownloads) {
                ConfigStore.update { c -> c.output.mirrorDownloads = it }
            },
            sliderRow(ctx, "同步间隔（毫秒）", 500f, 10000f, out.mirrorEveryMs.toFloat(), 500f) {
                ConfigStore.update { c -> c.output.mirrorEveryMs = it.toInt() }
            },
            switchRow(ctx, "推回主程序", "让主程序实时看到目标应用的日志", out.bridgeApp) {
                ConfigStore.update { c -> c.output.bridgeApp = it }
            },
            sliderRow(ctx, "推回间隔（毫秒）", 300f, 10000f, out.bridgeEveryMs.toFloat(), 100f) {
                ConfigStore.update { c -> c.output.bridgeEveryMs = it.toInt() }
            },
            sliderRow(ctx, "内存缓冲条数", 500f, 10000f, out.bufferSize.toFloat(), 500f) {
                ConfigStore.update { c -> c.output.bufferSize = it.toInt() }
            },
            editRow(ctx, "日志格式模板", out.format, multiline = true) {
                ConfigStore.update { c -> c.output.format = it }
            },
            buttonsRow(ctx,
                "查看占位符说明" to { TextActivity.open(ctx, "日志格式占位符", formatHelp()) },
                "恢复默认格式" to {
                    ConfigStore.update { c -> c.output.format = Const.DEFAULT_FORMAT }
                    rebuild()
                }
            )
        ))

        // 捕获方式：实时捕获（默认）/ 主动捕获；时长与条数上限只在主动捕获下展示
        val captureChildren = listOfNotNull(
            spinnerRow(ctx, "捕获方式", Const.CAPTURE_MODES, cfg.defaultProfile.captureMode) {
                ConfigStore.update { c -> c.defaultProfile.captureMode = it }
                rebuild()
            },
            sectionHint(ctx,
                "实时捕获（默认）= 注入后立即连续记录，实时刷新，永远不会自动停，可随时暂停/继续；" +
                "主动捕获 = 必须手动点「开始」才记录，可设时长/条数自动停止，停止后能再次开始（不是只能抓一次）。" +
                "每个应用还能在自己的配置里单独改。"),
            if (cfg.defaultProfile.captureMode == Const.CAPTURE_ACTIVE) {
                sliderRow(ctx, "主动捕获默认时长（秒，0 不限）", 0f, 600f, cfg.defaultProfile.activeDurationSec.toFloat(), 10f) {
                    ConfigStore.update { c -> c.defaultProfile.activeDurationSec = it.toInt() }
                }
            } else null,
            if (cfg.defaultProfile.captureMode == Const.CAPTURE_ACTIVE) {
                sliderRow(ctx, "主动捕获默认最多条数（0 不限）", 0f, 20000f, cfg.defaultProfile.activeMaxRecords.toFloat(), 100f) {
                    ConfigStore.update { c -> c.defaultProfile.activeMaxRecords = it.toInt() }
                }
            } else null,
            switchRow(ctx, "so 层日志（native 库加载）", "3.0 起默认关闭：记录 System.loadLibrary / load 调用与 maps 模块变化，写入独立的「SO日志」目录", cfg.defaultProfile.soLog) {
                ConfigStore.update { c ->
                    c.defaultProfile.soLog = it
                    c.scopes.values.forEach { p -> p.soLog = it }
                }
            },
            switchRow(ctx, "注入后在目标应用弹提示", "显示注入了多少类 / 方法、日志文件路径", cfg.defaultProfile.showInjectToast) {
                ConfigStore.update { c -> c.defaultProfile.showInjectToast = it }
            },
            switchRow(ctx, "状态通知", "通知栏常驻显示正在记录的应用数与条数", cfg.defaultProfile.notifyEnabled) {
                ConfigStore.update { c ->
                    c.defaultProfile.notifyEnabled = it
                    c.scopes.values.forEach { p -> p.notifyEnabled = it }
                }
                if (it) requestNotify()
            }
        )
        b.addView(sectionCard(ctx, "捕获方式（新加入作用域的应用使用此默认值）", *captureChildren.toTypedArray()))

        b.addView(sectionCard(ctx, "运行时插入 · 动态脱壳（3.0 高级功能）",
            sectionHint(ctx,
                "加固应用的 dex 在磁盘上是加密壳，只有运行后才在内存里露出真实内容。" +
                        "开启后从内存层直接抓取：四种方案可自由组合，产出统一放「脱壳产出」目录，" +
                        "并镜像一份到下载目录（无 Root 也能取走）。建议配合「dex 立即扫描」使用。"),
            switchRow(ctx, "启用运行时插入", "关闭时以下方案全部不挂载；重启目标应用后生效", cfg.defaultProfile.unpackEnabled) {
                ConfigStore.update { c ->
                    c.defaultProfile.unpackEnabled = it
                    c.scopes.values.forEach { p -> p.unpackEnabled = it }
                }
            },
            sectionHint(ctx, "脱壳方案（至少保留一种）："),
            *Const.UNPACK_METHODS.map { id ->
                switchRow(ctx, Const.UNPACK_LABELS[id] ?: id, Const.UNPACK_DESCS[id] ?: "", cfg.defaultProfile.unpackMethods.contains(id)) { on ->
                    ConfigStore.update { c ->
                        val apply: (Profile) -> Unit = { p ->
                            if (on) p.unpackMethods.add(id) else p.unpackMethods.remove(id)
                        }
                        apply(c.defaultProfile)
                        c.scopes.values.forEach { apply(it) }
                    }
                }
            }.toTypedArray(),
            sliderRow(ctx, "最小 dex 体积（KB，小于该值的丢弃）", 1f, 1024f,
                cfg.defaultProfile.unpackMinSize.toFloat(), 1f) {
                ConfigStore.update { c ->
                    c.defaultProfile.unpackMinSize = it.toInt()
                    c.scopes.values.forEach { p -> p.unpackMinSize = it.toInt() }
                }
            },
            buttonsRow(ctx,
                "查看原理与说明" to { TextActivity.open(ctx, "运行时插入说明", unpackHelp()) }
            )
        ))

        b.addView(sectionCard(ctx, "Flutter 全栈适配（3.0 高级功能）",
            sectionHint(ctx,
                "Flutter 应用的业务逻辑在 Dart 侧。开启后自动识别 Flutter 应用（按 libflutter.so 判定，不会误判），" +
                        "记录 Java↔Dart 桥（MethodChannel）调用，并把 Dart AOT 快照 libapp.so " +
                        "dump 到「脱壳产出」目录供静态分析。非 Flutter 应用开启无副作用；" +
                        "对已注入运行中的应用，关掉后立即停止 dump 与桥记录。"),
            switchRow(ctx, "启用 Flutter 适配", "默认开启；Dart 侧 print 日志由 Logcat 输出捕获，两者拼出完整链路", cfg.defaultProfile.flutterAdapt) {
                ConfigStore.update { c ->
                    c.defaultProfile.flutterAdapt = it
                    c.scopes.values.forEach { p -> p.flutterAdapt = it }
                }
            }
        ))

        b.addView(sectionCard(ctx, "Root 增强（只有这三项需要 su，其余功能全部免 Root）",
            sectionHint(ctx,
                if (RootShell.checked && RootShell.available) "已获取 root 权限，以下按钮可用"
                else "当前未确认 root：按钮仍可点，失败会返回具体原因"
            ),
            buttonsRow(ctx,
                "检测 Root" to {
                    RootShell.check { activity?.runOnUiThread { rebuild() } }
                },
                "授权悬浮窗" to { rootAction({ RootShell.grantOverlay(it) }, "授予悬浮窗权限") }
            ),
            buttonsRow(ctx,
                "授权存储" to { rootAction({ RootShell.grantStorage(it) }, "授予存储权限") },
                "重启应用" to { rootAction({ RootShell.restart(it) }, "重启应用") }
            ),
            buttonsRow(ctx,
                "拉回日志" to { rootAction({ RootShell.pullLogs(it) }, "拉回日志") },
                "查看说明" to {
                    TextActivity.open(ctx, "Root 能力说明", rootHelp())
                }
            )
        ))

        b.addView(sectionCard(ctx, "界面",
            spinnerRow(ctx, "主题", listOf("跟随系统", "深色", "浅色"),
                when (ui.theme) { "dark" -> "深色"; "light" -> "浅色"; else -> "跟随系统" }) {
                val v = when (it) { "深色" -> "dark"; "浅色" -> "light"; else -> "auto" }
                ConfigStore.update { c -> c.ui.theme = v }
                activity?.recreate()
            },
            sliderRow(ctx, "正文字号", 11f, 20f, ui.fontSize.toFloat()) {
                ConfigStore.update { c -> c.ui.fontSize = it.toInt() }
            },
            switchRow(ctx, "最新日志在前", "", ui.newestFirst) {
                ConfigStore.update { c -> c.ui.newestFirst = it }
            },
            spinnerRow(ctx, "导出格式", listOf("txt", "zip"), ui.exportFormat) {
                ConfigStore.update { c -> c.ui.exportFormat = it }
            },
            editRow(ctx, "关键字高亮", ui.highlight, multiline = true) {
                ConfigStore.update { c -> c.ui.highlight = it }
            },
            sectionHint(ctx, "关键字用换行、空格或逗号分隔，命中的日志行会高亮显示")
        ))

        b.addView(sectionCard(ctx, "配置管理",
            buttonsRow(ctx,
                "查看配置" to { TextActivity.open(ctx, "当前配置", ConfigStore.exportJson()) },
                "复制配置" to { copyToClipboard(ctx, ConfigStore.exportJson(), "配置已复制") }
            ),
            buttonsRow(ctx,
                "导入配置" to { showImport() },
                "同步到下载目录" to {
                    ConfigStore.mirror()
                    android.widget.Toast.makeText(ctx, "已同步到 下载/${Const.MIRROR_ROOT}/${Const.MIRROR_CONFIG_NAME}", android.widget.Toast.LENGTH_SHORT).show()
                }
            ),
            buttonsRow(ctx,
                "恢复全部默认" to {
                    AlertDialog.Builder(ctx)
                        .setTitle("确认恢复默认")
                        .setMessage("会清空所有作用域与自定义设置，确定继续吗？")
                        .setPositiveButton("恢复") { _, _ ->
                            ConfigStore.reset()
                            rebuild()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                },
                "自检诊断" to { TextActivity.open(ctx, "自检诊断", Framework.diagnose(ctx)) }
            )
        ))

        b.addView(sectionTitle(ctx, "实验功能（可选强化，默认全部关闭）"))
        b.addView(sectionCard(ctx, "高级功能",
            sectionHint(ctx,
                "这些功能都会增加一点开销，按需开启、随时可关。" +
                        "调用链、脱敏、条件记录与规则包（含自定义包）支持配置热更新（最多 10 分钟内自动套用）；" +
                        "其余开关重启目标应用生效。" +
                        "每一项的作用、适用场景与代价，下面都有说明，也可以点最下面的「高级功能详解」看完整版。"),
            switchRow(ctx, "调用链重建", "记录每次调用的父子关系，日志页可按调用树查看；开销远低于记录堆栈", cfg.defaultProfile.callChain) {
                ConfigStore.update { c ->
                    c.defaultProfile.callChain = it
                    c.scopes.values.forEach { p -> p.callChain = it }
                }
            },
            sectionHint(ctx,
                "调用链重建做什么：日志里同一次业务操作常常是一连串方法调用，开启后每条日志会带上" +
                        "「被谁调用」的关系，日志页可以按调用树逐层展开，一眼看清执行路径。" +
                        "什么时候开：想还原某个功能的完整代码路径、而不是零散方法列表时。" +
                        "代价：内存与 CPU 各多一点点，比「记录调用堆栈」便宜得多，可长期开着。"),
            sectionHint(ctx, "业务 Hook 规则包——勾选后只记录对应业务事件，不再有系统噪声："),
            *RulePack.CATALOG.map { (id, title) ->
                switchRow(ctx, title, RulePack.DESCS[id] ?: "规则包 ID: $id", cfg.defaultProfile.rulePacks.contains(id)) { on ->
                    ConfigStore.update { c ->
                        val apply: (Profile) -> Unit = { p ->
                            if (on) {
                                if (!p.rulePacks.contains(id)) p.rulePacks.add(id)
                            } else {
                                p.rulePacks.remove(id)
                            }
                        }
                        apply(c.defaultProfile)
                        c.scopes.values.forEach { apply(it) }
                    }
                }
            }.toTypedArray(),
            sectionHint(ctx,
                "自定义规则包（3.1 新增）：按固定 JSON 格式写自己的规则，Hook 任意指定的类与方法。" +
                "导入只是登记，打开下面开关才挂载；已生效时改开关 / 删包 / 导入更新版，" +
                "最多 10 分钟内自动差量生效（真实卸载旧 Hook），不用重启目标应用。"),
            *cfg.customPacks.map { pack ->
                switchRow(ctx,
                    "自定义：${pack.title}",
                    "ID: ${pack.id}｜${pack.rules.size} 条规则｜" +
                            pack.rules.take(2).joinToString("；") { "${it.cls}.${it.method}" } +
                            if (pack.rules.size > 2) " 等" else "",
                    cfg.defaultProfile.rulePacks.contains(pack.id)) { on ->
                    ConfigStore.update { c ->
                        val apply: (Profile) -> Unit = { p ->
                            if (on) {
                                if (!p.rulePacks.contains(pack.id)) p.rulePacks.add(pack.id)
                            } else {
                                p.rulePacks.remove(pack.id)
                            }
                        }
                        apply(c.defaultProfile)
                        c.scopes.values.forEach { apply(it) }
                    }
                }
            }.toTypedArray(),
            *cfg.customPacks.map { pack ->
                clickRow(ctx, "删除「${pack.title}」", "移除这个规则包并取消勾选，目标应用内的 Hook 会在下次配置刷新时卸载") {
                    AlertDialog.Builder(ctx)
                        .setTitle("删除规则包")
                        .setMessage("确定删除「${pack.title}」吗？该包的开关也会一并取消。")
                        .setPositiveButton("删除") { _, _ ->
                            ConfigStore.update { c ->
                                c.customPacks.removeAll { it.id == pack.id }
                                val apply: (Profile) -> Unit = { p -> p.rulePacks.remove(pack.id) }
                                apply(c.defaultProfile)
                                c.scopes.values.forEach { apply(it) }
                            }
                            rebuild()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }.toTypedArray(),
            buttonsRow(ctx,
                "从文件导入" to {
                    runCatching { pickPackFile.launch(arrayOf("application/json", "text/plain", "*/*")) }
                },
                "粘贴 JSON 导入" to { showPackImport() },
                "格式说明" to { TextActivity.open(ctx, "规则包格式说明", PackParser.formatHelp()) }
            ),
            switchRow(ctx, "自动脱敏", "写入任何出口前统一替换手机号/身份证/邮箱/token/长串密钥", cfg.defaultProfile.redact) {
                ConfigStore.update { c ->
                    c.defaultProfile.redact = it
                    c.scopes.values.forEach { p -> p.redact = it }
                }
            },
            sectionHint(ctx,
                "自动脱敏做什么：日志写文件、同步下载目录、推回主程序之前，统一把手机号、身份证号、" +
                        "邮箱、token、长串密钥替换成占位符。什么时候开：日志要发给别人看、或存公共位置时，" +
                        "建议常开。注意：它按格式识别，自定义加密字段仍可能露出，敏感场景请再手工核查。"),
            editRow(ctx, "脱敏字段黑名单（键名，逗号分隔）", cfg.defaultProfile.redactFields) {
                ConfigStore.update { c ->
                    c.defaultProfile.redactFields = it
                    c.scopes.values.forEach { p -> p.redactFields = it }
                }
            },
            sectionHint(ctx, "黑名单里的键名（如 sessionKey、sign）出现时，它的值一律按脱敏处理，不管格式像不像。"),
            buttonsRow(ctx,
                "高级功能详解（新手必读）" to { TextActivity.open(ctx, "高级功能详解", advancedHelp()) },
                "加密导出说明" to { TextActivity.open(ctx, "加密导出", secureExportHelp()) }
            )
        ))

        b.addView(sectionCard(ctx, "关于",
            clickRow(ctx, "日志猎手 ${BuildConfig.VERSION_NAME}", "免 Root 方法调用日志 Hook 模块") {
                TextActivity.open(ctx, "使用说明", HelpText.content())
            },
            clickRow(ctx, "框架状态", Framework.detect(ctx).let { it.title + "：" + it.detail.lineSequence().first() }) {
                TextActivity.open(ctx, "自检诊断", Framework.diagnose(ctx))
            }
        ))
    }

    private fun showImport() {
        val ctx = context ?: return
        val edit = EditText(ctx).apply {
            hint = "粘贴配置 JSON"
            minLines = 4
            textSize = 13f
        }
        AlertDialog.Builder(ctx)
            .setTitle("导入配置")
            .setView(edit)
            .setPositiveButton("导入") { _, _ ->
                val ok = ConfigStore.importJson(edit.text.toString())
                android.widget.Toast.makeText(ctx, if (ok) "导入成功" else "配置格式不正确", android.widget.Toast.LENGTH_SHORT).show()
                if (ok) rebuild()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * F1：导入规则包文本（文件选择 / 粘贴共用）。
     * 流程：解析 → 与内置包 id 冲突检查 → 合并登记（同 id 覆盖 = 导入更新版）。
     */
    private fun importPackText(text: String) {
        val ctx = context ?: return
        val parsed = PackParser.parse(text)
        if (parsed.isFailure) {
            Toast.makeText(ctx, "导入失败：${parsed.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
            return
        }
        val packs = parsed.getOrNull() ?: return
        val conflict = packs.firstOrNull { RulePack.CATALOG.containsKey(it.id) }
        if (conflict != null) {
            Toast.makeText(
                ctx,
                "ID「${conflict.id}」与内置规则包重名，请换个 id 再导入",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        ConfigStore.update { c ->
            packs.forEach { np ->
                val idx = c.customPacks.indexOfFirst { it.id == np.id }
                if (idx >= 0) c.customPacks[idx] = np.copy() else c.customPacks.add(np.copy())
            }
        }
        val rules = packs.sumOf { it.rules.size }
        Toast.makeText(
            ctx,
            "已导入 ${packs.size} 个规则包（共 $rules 条规则），打开开关后生效",
            Toast.LENGTH_SHORT
        ).show()
        rebuild()
    }

    /** F1：粘贴 JSON 导入规则包 */
    private fun showPackImport() {
        val ctx = context ?: return
        val edit = EditText(ctx).apply {
            hint = "粘贴规则包 JSON"
            minLines = 4
            textSize = 13f
        }
        AlertDialog.Builder(ctx)
            .setTitle("导入规则包")
            .setView(edit)
            .setPositiveButton("导入") { _, _ -> importPackText(edit.text.toString()) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun formatHelp(): String = """
日志格式模板可用占位符（一行内所有占位符都为空时，该行会自动省略）：

    [TIME]       时:分:秒.毫秒
    [DATETIME]   年-月-日 时:分:秒.毫秒
    [DATE]       年月日
    [LEVEL]      日志级别 V/D/I/W/E
    [PACKAGE]    包名
    [PROCESS]    进程名
    [PID] / [TID]  进程号 / 线程号
    [THREAD]     线程名
    [CLASS]      类名（含包名）
    [METHOD]     方法名
    [SIGNATURE]  完整方法签名
    [PARAMS]     参数列表
    [RESULT]     返回值
    [THROW]      异常信息（含堆栈）
    [STACK]      调用堆栈
    [COST]       耗时（毫秒）
    [KIND]       记录类型
    [LOCATION]   类名.方法名
    [CHANNEL]    采集通道（dex / so）

说明：模板外的未知 [XXX] 会被自动移除，防止拼写错误变成字面量写进每条日志；
回车以外的控制字符会被替换为空格，保证「一条一行」的结构不乱。
""".trimIndent()

    private fun unpackHelp(): String = """
运行时插入 · 动态脱壳说明（3.0）

解决什么问题
  加固应用（腾讯乐固、360 加固、梆梆、网易易盾……）把真正的 dex 加密后打包，
  磁盘上的 APK 里只有解密壳。传统「读 APK 里的 classes.dex」对它无效，
  必须等应用运行、壳把 dex 解密交给自己后，从内存层把内容取出来。

四种方案（可组合，建议全开）
  M1 内存扫描   全内存区域搜索 DEX 魔数 dex\n035\0，按 DEX 头里的 file_size
                校验后整体 dump。与壳用什么方式加载 dex 完全无关，
                是覆盖最广的方案。启动 20 秒后每 60 秒扫一轮，最多 12 轮。
  M2 类加载拦截  hook BaseDexClassLoader 构造，拿到 dexPath 后直接复制；
                对「壳把 dex 写回磁盘再加载」的场景立竿见影。
  M3 DexFile 拦截  hook DexFile 构造（隐藏 API，框架 Hook 不受限制），
                直接拿 File 对象复制。
  M4 mCookie 派生  hook 后反射读 mCookie 指针，按 art::DexFile 的
                begin_/size_ 布局从内存还原 dex；布局不符时用魔数校验兜底。

产出位置
  应用私有目录：Android/data/<包名>/files/日志猎手/<包名>/file/脱壳产出/
  下载目录镜像：下载/日志猎手/<包名>/file/脱壳产出/（无 Root 也能取走）
  每次 dump 都会在标准日志里报一条（kind=UNPACK），与 dex/so 日志并列展示。

注意事项
  · 体积下限默认 4KB，误命中（内存里偶然出现的魔数）可调大过滤；
  · 扫描在独立低优先级线程执行，任何异常都不影响目标应用；
  · 对未加固应用同样安全——扫不到魔数就什么都不做；
  · 配合「dex 立即扫描」类过滤，可以在壳刚解密时就完成注入。
""".trimIndent()
    private fun requestNotify() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val ctx = context ?: return
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    requireActivity(), arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001
                )
            }
        }
    }

    private fun rootAction(action: (String) -> Pair<Boolean, String>, title: String) {
        val ctx = context ?: return
        val pkgs = ConfigStore.selectedPackages()
        if (pkgs.isEmpty()) {
            Toast.makeText(ctx, "请先在「作用域」里勾选应用", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(ctx, "正在执行：$title（共 ${pkgs.size} 个应用）", Toast.LENGTH_SHORT).show()
        Thread {
            val sb = StringBuilder()
            pkgs.forEach { pkg ->
                val (ok, out) = action(pkg)
                sb.append(pkg).append("：").append(if (ok) "成功" else "失败").append('\n')
                if (out.isNotBlank()) sb.append("   ").append(out.take(300)).append('\n')
            }
            activity?.runOnUiThread { TextActivity.open(ctx, "$title · 执行结果", sb.toString()) }
        }.start()
    }

    private fun rootHelp(): String = """
Root 增强能力说明

· 授权悬浮窗：appops set <包名> SYSTEM_ALERT_WINDOW allow
  让目标应用可以使用全局悬浮窗（免 Root 时靠页面内注入，也能用）。
· 授权存储：pm grant 读写存储 + appops 打开 legacy_storage
  让日志能写到 [SDCARD] 这类公共路径（默认路径本来就不需要权限）。
· 重启应用：am force-stop + 重新启动，改完配置立即生效。
· 拉回日志：把 /data/data/<包名>/files/日志猎手/ 下的日志复制到
  下载/日志猎手/<包名>/ 并 chmod 644，主程序与其它应用即可直接阅读。

以上操作都需要 su；未 Root 或未授权时会返回失败原因，不影响其余功能。
""".trimIndent()

    private fun secureExportHelp(): String = """
【加密导出（.lhz）】

日志本身是敏感数据（含 token、手机号、接口明文），明文分享等于二次泄露。
加密导出把日志打成 .lhz 文件：AES-256-GCM 认证加密，口令经 PBKDF2
（20 万次迭代）派生，GCM 同时保证完整性——口令错误会立刻报错，
不会解出一堆乱码。

怎么用：
1. 到「日志」页点「加密导出」，输入口令（至少 8 位，请牢记，无法找回）；
2. 得到 .lhz 文件，通过任意方式分享；
3. 在本 App「日志 → 解密查看」里选文件、输口令，即可读回明文。

注意：
· .lhz 只能用本 App 解密（格式私有），不要改后缀名；
· 口令忘记 = 数据作废，导出前先确认；
· 更低成本的做法是先开「自动脱敏」再导出，敏感信息根本不会落盘。
""".trimIndent()

    /** 实验功能总详解：每项都按「做什么 / 什么时候开 / 代价」讲清，面向新手 */
    private fun advancedHelp(): String = """
高级功能详解（新手向）

本页「实验功能」里的每一项都在这里展开讲。全部默认关闭，
按需开启、随时可关；除标注「热更新」的两项外，改动后重启目标应用生效。

一、调用链重建
· 做什么：同一次业务操作常常是一连串方法调用，开启后每条日志带「被谁调用」的
  父子关系，日志页可按调用树逐层展开。
· 什么时候开：想还原某个功能的完整代码路径，而不是零散的方法列表时。
· 代价：比记录调用堆栈便宜得多，可长期开。

二、业务 Hook 规则包（6 个，可多选）
通用 Hook 会产出大量系统噪声，规则包让你只记录感兴趣的业务事件：
· SQLite 数据库：建表/增删改查的 SQL 原文、表名、条件、影响行数。
  想看数据存在哪、缓存了什么时开。
· SharedPreferences：commit/apply 写入的键名与键值。
  找 token、设备 ID、开关状态存在哪个键里时最快。
· Intent 跳转：startActivity/startService 的目标组件与 Extra 键值。
  还原页面流转、抓深链跳转时开。
· OkHttp 网络请求：URL、方法、请求/响应体（超长自动截断）。
  应用用 OkHttp/Retrofit 时等于自带抓包旁路；自研网络栈抓不到。
· WebView：loadUrl 地址、URL 拦截、JS 桥调用。排查 H5 混合页时开。
· 加解密：Cipher 算法/模式/参数、MessageDigest 输入输出。
  分析签名与加密参数时开——注意密钥材料会明文入日志，别外传。
· 代价：都很低；OkHttp 包在 body 很大时会多耗一点。

三、自动脱敏（热更新，最多 10 分钟自动套用）
· 做什么：日志写文件、同步下载目录、推回主程序之前，统一替换手机号、
  身份证号、邮箱、token、长串密钥。
· 什么时候开：日志要外发或存公共位置时，建议常开。
· 局限：按格式识别，自定义字段请配合下面的「脱敏字段黑名单」。

四、脱敏字段黑名单
· 做什么：黑名单里的键名（如 sessionKey、sign）出现时，其值一律脱敏，
  不管格式像不像。
· 怎么填：逗号分隔的键名，大小写不敏感。

五、加密导出（.lhz）
· 做什么：AES-256-GCM + PBKDF2 口令派生，把日志打成只有本 App 能解的文件。
· 什么时候用：日志必须离开本机传播时。口令无法找回，忘记等于数据作废。
· 更省事的做法：先开「自动脱敏」，敏感信息不落盘，直接明文分享。

六、so 层日志（在「高级设置 → 捕获方式」里）
· 做什么：记录 System.loadLibrary / load 调用与 maps 模块变化，
  写入独立的「SO日志」目录。默认关闭——大多数调试只需要 dex 日志。
· 什么时候开：分析 native 库加载顺序、so 注入/脱壳时。

七、运行时插入 · 动态脱壳 4 方案（「高级设置」里）
· 做什么：加固应用的 dex 在磁盘上是加密壳，只有运行后才在内存露出真实内容。
  开启后从内存层直接抓取 dex，产出放「脱壳产出」目录并镜像到下载目录。
· 什么时候开：目标应用有壳（360/腾讯/梆梆等），dex 日志抓不到真实类时。
· 代价：中等，建议按需开，抓完就关。四种方案可组合，至少留一种。

八、Flutter 全栈适配（「高级设置」里）
· 做什么：识别 Flutter 应用，记录 Java↔Dart 桥（MethodChannel）调用，
  并 dump Dart AOT 快照 libapp.so 供静态分析。非 Flutter 应用开启无副作用。

九、Root 增强（「高级设置」里，仅这三项需要 su）
授权悬浮窗 / 授权存储 / 重启应用 / 拉回日志。未 Root 时按钮会返回失败原因，
不影响其余功能。

一句话建议：日常只用默认（dex 日志 + 悬浮球）；
排查数据流时加「SQLite + SharedPreferences」两个规则包；
日志要外发时加「自动脱敏」或「加密导出」。
""".trimIndent()

    private fun troubleText(): String = """
「Hook 无任何反应」排查步骤

第 1 步：确认模块有没有被框架加载
    adb logcat -s 日志猎手:E
    看到 “模块已装载：<包名>/<进程>” → 模块生效了，继续第 2 步；
    一行都没有 → 框架没加载本模块：检查模块是否勾选、作用域是否勾选、目标应用是否彻底重启。

第 2 步：看它为什么退出
    同一条 logcat 里会明确打印 “未注入：原因”，常见原因：
    · 没读到主程序配置（作用域未知） → 打开「配置下发失败时仍注入」，或在分身里也启动一次主程序；
    · 该应用不在作用域里 → 去作用域页勾选；
    · 仅主进程生效，当前进程被跳过 → 关闭「仅主进程」或开启「放行分身克隆进程」；
    · 进程名被过滤 → 检查进程过滤规则。

第 3 步：确认注入数量
    注入成功 3 秒后会打印 “战果：N 个类 / M 个方法 / T 条日志；文件=…”，
    同时在目标应用内弹提示。若战果是 0 个类：
    · 类名过滤写错（先清空「需要注入的类」）；
    · 目标类在模块启动前就已加载（把「最大注入类数」调大，或开启 dex 立即扫描）。

第 4 步：不用 adb 也能看
    目标应用的 Android/data/<包名>/files/日志猎手/模块诊断.txt
    记录了模块每一步（含未注入原因）。已 Root 可用首页「拉回日志」取出来。
""".trimIndent()
}
