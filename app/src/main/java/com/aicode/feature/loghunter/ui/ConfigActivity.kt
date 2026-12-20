package com.aicode.feature.loghunter.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.aicode.feature.loghunter.common.CondRule
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.PrintRules
import com.aicode.feature.loghunter.common.Profile
import com.aicode.feature.loghunter.common.splitLines
import com.aicode.feature.loghunter.data.AppRepository
import com.aicode.feature.loghunter.data.ConfigStore

/** 单个目标应用的完整注入配置。 */
class ConfigActivity : AppCompatActivity() {

    private var pkg: String = ""
    private var p: Profile = Profile()
    private lateinit var box: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pkg = intent.getStringExtra(EXTRA_PKG) ?: run {
            finish()
            return
        }
        p = ConfigStore.get().scopes[pkg]?.copy() ?: ConfigStore.get().defaultProfile.copy()

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(topBar())
        val scroll = ScrollView(this).apply { isFillViewport = true }
        box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(6f), dp(12f), dp(40f))
        }
        scroll.addView(box)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        build()
    }

    private fun topBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            setBackgroundColor(colorAttr(com.google.android.material.R.attr.colorSurface))
        }
        val back = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "返回"
            textSize = 13f
            insetTop = 0
            insetBottom = 0
            setOnClickListener { finish() }
        }
        bar.addView(back)
        val title = TextView(this).apply {
            text = AppRepository.nameOf(this@ConfigActivity, pkg)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10f)
            }
        }
        bar.addView(title)
        val save = MaterialButton(this).apply {
            text = "保存"
            textSize = 13f
            insetTop = 0
            insetBottom = 0
            setOnClickListener {
                save()
                Toast.makeText(this@ConfigActivity, "已保存，重启目标应用后生效", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
        bar.addView(save)
        bar.addView(TextView(this).apply {
            text = pkg
            textSize = 11f
            setPadding(dp(8f), 0, 0, 0)
        })
        return bar
    }

    private fun save() {
        runCatching { ConfigStore.update { cfg -> cfg.scopes[pkg] = p } }
            .onFailure { com.aicode.feature.loghunter.common.AppLog.e("保存应用配置失败（$pkg）", it) }
    }

    override fun onPause() {
        save()
        super.onPause()
    }

    private fun rebuild() {
        box.removeAllViews()
        build()
    }

    /**
     * 「快速排除系统类名」多选对话框（2.3）。
     * 已存在于「排除的类」里的规则默认勾选；确认后合并且去重。
     */
    private fun showSystemClassPicker() {
        val current = p.classExclude.splitLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val checked = SYSTEM_CLASS_PRESETS.map { it.first in current }.toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle("快速排除系统类名")
            .setMultiChoiceItems(
                SYSTEM_CLASS_PRESETS.map { "${it.first}  ${it.second}" }.toTypedArray(),
                checked
            ) { _, which, isChecked -> checked[which] = isChecked }
            .setNegativeButton("取消", null)
            .setPositiveButton("合并进排除清单") { _, _ ->
                val picked = SYSTEM_CLASS_PRESETS.filterIndexed { i, _ -> checked[i] }.map { it.first }
                // 保留用户手写的自定义规则，只把预设项去重合并
                val custom = current.filter { c -> SYSTEM_CLASS_PRESETS.none { it.first == c } }
                p.classExclude = (custom + picked).joinToString("\n")
                rebuild()
            }
            .show()
    }

    private fun build() {
        val ctx = this

        box.addView(sectionCard(ctx, "基本设置",
            switchRow(ctx, "启用该应用", "关闭后不会对这个应用做任何注入", p.enabled) { p.enabled = it },
            spinnerRow(ctx, "注入方案（选择后会自动套用对应记录项）", Const.MODES, p.mode) {
                p.mode = it
                Profile.applyPreset(p)
                rebuild()
            },
            switchRow(ctx, "仅注入主进程", "关闭后可覆盖子进程（如 :push、:remote）", p.onlyMainProcess) { p.onlyMainProcess = it },
            switchRow(ctx, "放行分身框架的克隆进程", "分身里进程名常带 :puppet / :clone 等后缀，开启后不会被「仅主进程」拦掉", p.allowVirtualProcess) { p.allowVirtualProcess = it },
            editRow(ctx, "进程名包含", p.processInclude) { p.processInclude = it },
            editRow(ctx, "进程名排除", p.processExclude) { p.processExclude = it }
        ))

        // 时长/条数上限只对主动捕获有意义，实时捕获下隐藏，避免误以为实时也会自动停
        val captureChildren = listOfNotNull(
            spinnerRow(ctx, "捕获方式", Const.CAPTURE_MODES, p.captureMode) {
                p.captureMode = it
                rebuild()
            },
            sectionHint(ctx,
                when (p.captureMode) {
                    Const.CAPTURE_ACTIVE ->
                        "主动捕获：注入后先待命，点「开始」才记录；到点或到量会自动停止并提示。" +
                        "停止后可以再点「开始」抓下一段，并不是只能抓一次。"
                    Const.CAPTURE_PASSIVE ->
                        "（旧名「被动捕获」，行为与实时捕获相同，保存后会自动改名为实时捕获）"
                    else ->
                        "实时捕获（默认）：一注入进去就开始连续记录，日志实时写文件、面板实时刷新，永远不会自动停；" +
                        "想停就点「暂停」，再点「继续」。"
                }
            ),
            if (p.captureMode == Const.CAPTURE_ACTIVE) {
                sliderRow(ctx, "主动捕获时长（秒，0 表示不限）", 0f, 600f, p.activeDurationSec.toFloat(), 10f) {
                    p.activeDurationSec = it.toInt()
                }
            } else null,
            if (p.captureMode == Const.CAPTURE_ACTIVE) {
                sliderRow(ctx, "主动捕获最多条数（0 表示不限）", 0f, 20000f, p.activeMaxRecords.toFloat(), 100f) {
                    p.activeMaxRecords = it.toInt()
                }
            } else null,
            switchRow(ctx, "注入成功后在目标应用弹提示", "显示注入了多少类 / 方法，以及日志文件路径", p.showInjectToast) {
                p.showInjectToast = it
            },
            switchRow(ctx, "打开面板时提示文件路径", "", p.showPathToast) { p.showPathToast = it },
            switchRow(ctx, "主程序显示状态通知", "通知里显示正在记录的应用数、条数与最新文件", p.notifyEnabled) {
                p.notifyEnabled = it
            }
        )
        box.addView(sectionCard(ctx, "捕获方式与提示", *captureChildren.toTypedArray()))

        box.addView(sectionCard(ctx, "精确选择要注入的方法（推荐）",
            sectionHint(ctx,
                "全量记录会把生命周期、getter/setter、编译器生成的方法全部记下来，" +
                        "有用的日志会被淹没。点下面按钮从目标 APK 里手动挑方法，只注入你关心的那些。"),
            clickRow(ctx,
                if (p.explicitMethods.isEmpty()) "还没选择方法（当前是全量记录）"
                else "已选择 ${p.explicitMethods.size} 个方法（只注入这些）",
                "点击打开方法选择器") {
                MethodPickerActivity.open(ctx, pkg)
            },
            switchRow(ctx, "过滤琐碎方法", "跳过生命周期、getter/setter、编译器生成的方法", p.skipTrivial) {
                p.skipTrivial = it
            },
            sliderRow(ctx, "方法体最小指令数（仅 APK 静态注入时按指令数跳过）", 0f, 60f, p.minMethodSize.toFloat(), 1f) {
                p.minMethodSize = it.toInt()
            },
            sectionHint(ctx,
                "「方法体最小指令数」只对 APK 静态注入精确生效（注入前能数出方法体指令条数）；" +
                        "动态 Hook（Xposed / LSPosed / Root）在类加载现场拿不到指令条数，该滑块不生效——" +
                        "动态场景请在方法选择器里看每个方法的指令数，手动挑选。")
        ))

        box.addView(sectionCard(ctx, "插桩打印规则（同步 MT 管理器「打印字符串」）",
            sectionHint(ctx,
                "在匹配的调用点 / 字段点插入打印指令，运行到该位置即把返回值 / 参数 / 字段值写进日志管道，" +
                        "典型用途：字符串解密结果、签名密钥、Token 打印。"),
            clickRow(ctx,
                if (p.printRules.isEmpty()) "还没有打印规则（当前不插桩打印）"
                else "已配置 ${p.printRules.size} 条规则（${p.printRules.count { r -> r.enabled }} 条启用）",
                "点击打开规则工作台 · 仅 APK 静态注入生效，改完需重新注入") {
                PrintRuleActivity.open(ctx, pkg)
            }
        ))

        box.addView(sectionCard(ctx, "类与方法（2.3 起 dex 默认全量抓取）",
            sectionHint(ctx,
                "默认抓取全部类（含系统类）。* 匹配单层，** 匹配任意层级，! 开头表示排除；" +
                        "觉得日志太杂或应用变卡，就在「排除的类」里排除系统类名或自定义类名收敛范围。"),
            editRow(ctx, "需要注入的类（一行一个，留空 = 全部）", p.classInclude, multiline = true) { p.classInclude = it },
            editRow(ctx, "排除的类（一行一个，命中即不注入）", p.classExclude, multiline = true) { p.classExclude = it },
            buttonsRow(ctx,
                "快速排除系统类名" to { showSystemClassPicker() },
                "清空排除（恢复全抓）" to {
                    p.classExclude = ""
                    rebuild()
                }
            ),
            editRow(ctx, "方法名包含（正则）", p.methodInclude) { p.methodInclude = it },
            editRow(ctx, "方法名排除（正则）", p.methodExclude) { p.methodExclude = it },
            switchRow(ctx, "注入构造方法", "记录 <init>", p.hookCtor) { p.hookCtor = it },
            switchRow(ctx, "注入静态初始化", "记录 <clinit>。开启后由「方法名包含/排除」规则决定是否注入（默认排除了 <clinit>，需要时请自行放开）", p.hookClinit) { p.hookClinit = it },
            switchRow(ctx, "记录字段读写", "Hook Field.get / Field.set", p.hookField) { p.hookField = it },
            switchRow(ctx, "处理系统类", "默认开启（全量抓取）。关闭后 android.** / java.** 等系统类一律不碰，最省资源但会漏掉系统层调用", p.hookSystem) { p.hookSystem = it },
            switchRow(ctx, "安全模式", "默认关闭（全量抓取）。开启后类名过滤为空时只处理本应用自己的包名，绝不碰系统与三方库 —— 应用变卡/白屏时的救命开关", p.safeMode) {
                p.safeMode = it
            },
            switchRow(ctx, "异步挂载", "把注入放到后台线程，不阻塞类加载；关闭可换更早的覆盖但更容易卡", p.asyncInstrument) {
                p.asyncInstrument = it
            }
        ))

        box.addView(sectionCard(ctx, "so 层日志（native 库活动）",
            sectionHint(ctx,
                "记录 native 库的三类活动：① System.loadLibrary / System.load / Runtime.loadLibrary0 调用" +
                        "（库名、调用方、结果、耗时）；② 周期对比 /proc/self/maps 发现的新加载 / 消失的 so" +
                        "（含 native 直接 dlopen）。3.0 起与 dex 日志彻底分离：写「SO日志」目录、" +
                        "「时间-应用名-SO.log」文件名；该开关默认关闭，需手动开启。"),
            switchRow(ctx, "启用 so 层日志", "默认关闭；开启后记录 native 库加载与模块变化", p.soLog) { p.soLog = it },
            sliderRow(ctx, "maps 快照间隔（毫秒，0 = 只记主动加载）", 0f, 30000f, p.soScanMs.toFloat(), 500f) {
                p.soScanMs = it.toInt()
            },
            editRow(ctx, "so 排除规则（一行一个，匹配 so 名，支持 * 通配）", p.soExclude, multiline = true) { p.soExclude = it },
            buttonsRow(ctx,
                "恢复默认系统库排除" to {
                    p.soExclude = DEFAULT_SO_EXCLUDE
                    rebuild()
                },
                "清空 so 排除（全抓）" to {
                    p.soExclude = ""
                    rebuild()
                }
            ),
            sectionHint(ctx, "so 名匹配兼容多种写法：libfoo.so / libfoo / foo / *foo* 都算同一条")
        ))

        box.addView(sectionCard(ctx, "运行时插入 · 动态脱壳（3.0 高级功能）",
            sectionHint(ctx,
                "加固应用的 dex 加密后在内存里才露出真实内容。开启后按方案从内存层抓取，" +
                        "产出放「脱壳产出」目录并镜像到下载目录。"),
            switchRow(ctx, "启用运行时插入", "关闭时以下方案全部不挂载；重启目标应用后生效", p.unpackEnabled) { p.unpackEnabled = it },
            *Const.UNPACK_METHODS.map { id ->
                switchRow(ctx, Const.UNPACK_LABELS[id] ?: id, Const.UNPACK_DESCS[id] ?: "", p.unpackMethods.contains(id)) { on ->
                    if (on) p.unpackMethods.add(id) else p.unpackMethods.remove(id)
                }
            }.toTypedArray(),
            sliderRow(ctx, "最小 dex 体积（KB）", 1f, 1024f, p.unpackMinSize.toFloat(), 1f) {
                p.unpackMinSize = it.toInt()
            }
        ))

        box.addView(sectionCard(ctx, "Flutter 全栈适配（3.0 高级功能）",
            sectionHint(ctx,
                "自动识别 Flutter 应用（按 libflutter.so 判定，不搞错），记录 Java↔Dart 桥（MethodChannel）调用，" +
                        "并把 Dart AOT 快照 libapp.so dump 到「脱壳产出」目录。非 Flutter 应用开启无副作用，" +
                        "关掉后立即停止相关 dump 与记录。"),
            switchRow(ctx, "启用 Flutter 适配", "默认开启；Dart 侧 print 由 Logcat 输出一并捕获", p.flutterAdapt) { p.flutterAdapt = it }
        ))

        box.addView(sectionHint(ctx, "下面这些「记录项」只有 Hook 之后才有意义：改完立即对已注入的方法生效，无需重启。新应用的默认值在主程序「设置」里改。"))
        box.addView(sectionCard(ctx, "记录内容（Hook 后立即生效）",
            switchRow(ctx, "记录参数", "", p.recordParams) { p.recordParams = it },
            switchRow(ctx, "记录返回值", "", p.recordResult) { p.recordResult = it },
            switchRow(ctx, "记录异常", "", p.recordThrowable) { p.recordThrowable = it },
            switchRow(ctx, "记录耗时", "", p.recordCost) { p.recordCost = it },
            switchRow(ctx, "记录线程名", "", p.recordThread) { p.recordThread = it },
            switchRow(ctx, "记录调用堆栈", "开销较大，建议按需开启", p.recordStack) { p.recordStack = it },
            sliderRow(ctx, "堆栈深度", 2f, 32f, p.stackDepth.toFloat()) { p.stackDepth = it.toInt() },
            switchRow(ctx, "对象深度展开", "未重写 toString 的对象会展开字段", p.deepString) { p.deepString = it },
            sliderRow(ctx, "最多记录参数个数", 1f, 16f, p.maxParams.toFloat()) { p.maxParams = it.toInt() },
            sliderRow(ctx, "单条文本上限（字符）", 64f, 4096f, p.maxStringLen.toFloat(), 64f) { p.maxStringLen = it.toInt() }
        ))

        box.addView(sectionCard(ctx, "性能与限流",
            sliderRow(ctx, "采样率（每 N 次记录 1 次）", 1f, 200f, p.sampleRate.toFloat()) { p.sampleRate = it.toInt() },
            sliderRow(ctx, "慢方法阈值（毫秒，0 为关闭）", 0f, 2000f, p.slowThresholdMs.toFloat(), 10f) { p.slowThresholdMs = it.toInt() },
            sliderRow(ctx, "延迟启动（毫秒）", 0f, 10000f, p.delayStartMs.toFloat(), 100f) { p.delayStartMs = it.toInt() },
            sliderRow(ctx, "最大注入类数", 10f, 2000f, p.maxHookClasses.toFloat(), 10f) { p.maxHookClasses = it.toInt() },
            sliderRow(ctx, "单个类最多方法数", 5f, 300f, p.maxMethodsPerClass.toFloat(), 5f) { p.maxMethodsPerClass = it.toInt() },
            sliderRow(ctx, "总共最多方法数", 100f, 20000f, p.maxTotalMethods.toFloat(), 100f) { p.maxTotalMethods = it.toInt() },
            sliderRow(ctx, "每秒最多记录条数", 50f, 5000f, p.ratePerSec.toFloat(), 50f) { p.ratePerSec = it.toInt() },
            switchRow(ctx, "合并重复调用", "连续相同条目只记一条", p.dedupe) { p.dedupe = it },
            switchRow(
                ctx, "崩溃现场快照", "目标应用崩溃时把「崩溃栈 + 最近日志 + 当前配置 + 设备信息」" +
                        "打成 zip 落到「下载/日志猎手/」（默认开，只在崩溃瞬间动作一次）",
                p.crashSnapshot
            ) { p.crashSnapshot = it }
        ))

        box.addView(condSection(ctx))

        val out = ConfigStore.get().output
        box.addView(sectionCard(ctx, "输出方式",
            spinnerRow(ctx, "日志级别", Const.LEVELS + "全部", p.logLevel) { p.logLevel = it },
            editRow(ctx, "Logcat 标签前缀", p.tagPrefix) { p.tagPrefix = it },
            switchRow(ctx, "写入日志文件", "默认写应用专属目录，无需存储权限", out.writeFile) { out.writeFile = it },
            editRow(ctx, "日志文件路径模板", ConfigStore.get().output.pathTemplate) {
                ConfigStore.update { c -> c.output.pathTemplate = it }
            },
            switchRow(ctx, "输出到 Logcat", "", out.logcat) { out.logcat = it; ConfigStore.save() },
            switchRow(ctx, "同步到下载目录", "Android 10 及以上无需存储权限", out.mirrorDownloads) { out.mirrorDownloads = it; ConfigStore.save() },
            switchRow(ctx, "推回主程序", "让主程序实时看到日志", out.bridgeApp) { out.bridgeApp = it; ConfigStore.save() }
        ))

        box.addView(sectionCard(ctx, "运行期规则",
            sectionHint(ctx, "在悬浮面板里长按日志可屏蔽或只关注某个方法，规则保存在该应用本地"),
            buttonsRow(ctx,
                "查看屏蔽列表(${p.blockMethods.size})" to {
                    TextActivity.open(this, "屏蔽的方法", p.blockMethods.joinToString("\n").ifBlank { "（空）" })
                },
                "查看聚焦列表(${p.focusMethods.size})" to {
                    TextActivity.open(this, "只看这些方法", p.focusMethods.joinToString("\n").ifBlank { "（空）" })
                }
            ),
            buttonsRow(ctx,
                "清空规则" to {
                    p.blockMethods = emptyList()
                    p.focusMethods = emptyList()
                    save()
                    rebuild()
                },
                "恢复默认配置" to {
                    p = Profile()
                    Profile.applyPreset(p)
                    save()
                    rebuild()
                }
            )
        ))

        box.addView(sectionCard(ctx, "配置操作",
            buttonsRow(ctx,
                "查看 JSON 配置" to { TextActivity.open(this, "配置 JSON", p.toJson().toString(2)) },
                "复制配置" to { copyToClipboard(this, p.toJson().toString(2), "配置已复制") }
            ),
            buttonsRow(ctx,
                "查看日志格式说明" to { TextActivity.open(this, "日志格式占位符", formatHelp()) },
                "保存并返回" to {
                    save()
                    finish()
                }
            )
        ))
    }

    // ===== F4 条件记录（条件断点）=====

    /** 条件记录区块：规则列表 + 新增/示例/清空 */
    private fun condSection(ctx: Context): View {
        val rules = p.conditionRules
        val enabledCount = rules.count { it.enabled }
        val status = when {
            rules.isEmpty() -> "还没有规则（当前记录全部调用）"
            enabledCount == 0 -> "有 ${rules.size} 条规则但全部停用（当前记录全部调用）"
            else -> "已启用 $enabledCount 条规则，全部命中才记录：" +
                    rules.filter { it.enabled }.joinToString(" 且 ") { it.summary() }
        }
        val children = ArrayList<View>()
        children.add(sectionHint(ctx,
            "只记录满足条件的调用：所有启用的规则都命中（AND）才记录，任一不命中即丢弃。" +
                    "求值点在采样 / 限流 / 去重之前，把全量抓取的噪声直接压下去；" +
                    "崩溃等关键事件不受条件约束。"))
        children.add(sectionHint(ctx, status))
        rules.forEach { children.add(condRuleRow(ctx, it)) }
        children.add(buttonsRow(ctx,
            "新增规则" to { showCondEditor(null) },
            "清空规则" to {
                if (p.conditionRules.isNotEmpty()) {
                    AlertDialog.Builder(ctx)
                        .setTitle("清空条件规则")
                        .setMessage("确定删除全部 ${p.conditionRules.size} 条条件规则吗？")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("清空") { _, _ ->
                            p.conditionRules.clear()
                            save()
                            rebuild()
                        }
                        .show()
                }
            }
        ))
        children.add(buttonsRow(ctx,
            "例：返回 null" to { addCondPreset(CondRule(key = CondRule.KEY_RESULT, op = CondRule.OP_EQUALS, value = "null")) },
            "例：参数包含" to { addCondPreset(CondRule(key = CondRule.KEY_PARAMS, op = CondRule.OP_CONTAINS, value = "userId=")) }
        ))
        children.add(buttonsRow(ctx,
            "例：耗时>500ms" to { addCondPreset(CondRule(key = CondRule.KEY_COST, op = CondRule.OP_NUM_GT, value = "500")) },
            "例：抛异常" to { addCondPreset(CondRule(key = CondRule.KEY_THROWABLE, op = CondRule.OP_NOT_EMPTY)) }
        ))
        return sectionCard(ctx, "条件记录（条件断点）", *children.toTypedArray())
    }

    /** 单条规则行：点击编辑，右侧开关停用，长按删除 */
    private fun condRuleRow(ctx: Context, rule: CondRule): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, ctx.dp(6f), 0, ctx.dp(2f))
        }
        val text = TextView(ctx).apply {
            text = rule.summary() + if (rule.enabled) "" else "（已停用）"
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showCondEditor(rule) }
        }
        row.addView(text)
        row.addView(com.google.android.material.materialswitch.MaterialSwitch(ctx).apply {
            isChecked = rule.enabled
            setOnCheckedChangeListener { _, v ->
                rule.enabled = v
                save()
                rebuild()
            }
        })
        row.setOnLongClickListener {
            AlertDialog.Builder(ctx)
                .setTitle("删除规则")
                .setMessage("确定删除「${rule.summary()}」吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除") { _, _ ->
                    p.conditionRules.remove(rule)
                    save()
                    rebuild()
                }
                .show()
            true
        }
        return row
    }

    private fun addCondPreset(rule: CondRule) {
        p.conditionRules.add(rule)
        save()
        rebuild()
        Toast.makeText(this, "已添加示例规则，可按需改比较值", Toast.LENGTH_SHORT).show()
    }

    /** 规则编辑器对话框（新建传 null；匹配对象/运算符变化时就地重建表单） */
    private fun showCondEditor(target: CondRule?) {
        val ctx = this
        val editing = target ?: CondRule()
        val isNew = target == null
        val backup = editing.copy()
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(ctx).apply {
            addView(body)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(360f)
            )
        }

        fun render() {
            body.removeAllViews()
            val keyLabels = CondRule.KEYS.map { CondRule.KEY_LABELS[it] ?: it }
            body.addView(spinnerRow(ctx, "匹配对象", keyLabels,
                keyLabels.getOrNull(CondRule.KEYS.indexOf(editing.key)) ?: keyLabels[0]) { label ->
                editing.key = CondRule.KEYS.getOrNull(keyLabels.indexOf(label)) ?: CondRule.KEY_PARAMS
                render()
            })
            if (editing.key == CondRule.KEY_PARAMS) {
                body.addView(editRow(ctx, "第几个参数（0 = 整个参数串）", editing.paramIndex.toString()) { s ->
                    editing.paramIndex = s.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
                })
                body.addView(sectionHint(ctx,
                    "参数按渲染后的文本以「, 」分隔取第 N 个；参数自身含「, 」时可能对不齐，" +
                            "这种场景请用「整个参数串 + 包含」。"))
            }
            val opLabels = CondRule.OPS.map { CondRule.OP_LABELS[it] ?: it }
            body.addView(spinnerRow(ctx, "运算符", opLabels,
                opLabels.getOrNull(CondRule.OPS.indexOf(editing.op)) ?: opLabels[0]) { label ->
                editing.op = CondRule.OPS.getOrNull(opLabels.indexOf(label)) ?: CondRule.OP_CONTAINS
                render()
            })
            val noValue = editing.op == CondRule.OP_NOT_EMPTY || editing.op == CondRule.OP_EMPTY
            if (!noValue) {
                body.addView(editRow(ctx, "比较值", editing.value) { editing.value = it })
            }
            if (editing.op == CondRule.OP_REGEX) {
                body.addView(sectionHint(ctx,
                    if (editing.value.isEmpty()) "正则还没填"
                    else if (PrintRules.regexOk(editing.value)) "正则语法正确"
                    else "正则语法有误：保存后该规则会被跳过（其余规则不受影响）"))
            }
            body.addView(switchRow(ctx, "启用该规则", "停用后不参与求值", editing.enabled) { editing.enabled = it })
        }
        render()

        AlertDialog.Builder(ctx)
            .setTitle(if (isNew) "新增条件规则" else "编辑条件规则")
            .setView(scroll)
            .setNegativeButton("取消") { _, _ ->
                // 取消时把备份写回目标（新建则直接丢弃），避免半成品留在列表里
                if (!isNew) CondRule.copyInto(target!!, backup)
            }
            .setPositiveButton("保存") { _, _ ->
                val noValue = editing.op == CondRule.OP_NOT_EMPTY || editing.op == CondRule.OP_EMPTY
                if (!noValue && editing.value.isEmpty()) {
                    Toast.makeText(ctx, "请填写比较值", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (editing.op == CondRule.OP_REGEX && !PrintRules.regexOk(editing.value)) {
                    Toast.makeText(ctx, "正则语法有误，请修正后再保存", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (isNew) p.conditionRules.add(editing)
                save()
                rebuild()
            }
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
    [PARAMS]     参数列表（参数1: … 参数2: …）
    [RESULT]     返回值
    [THROW]      异常信息（含堆栈）
    [STACK]      调用堆栈
    [COST]       耗时（毫秒）
    [KIND]       记录类型 METHOD / CTOR / FIELD / CRASH / INFO
    [LOCATION]   类名.方法名

自定义路径模板可用占位符：

    [EXT_FILES]  应用专属外部目录（推荐，无需权限）
    [FILES]      应用内部目录
    [CACHE]      缓存目录
    [SDCARD]     公共存储根目录（无权限时会自动降级）
    [PACKAGE] / [PROCESS] / [DATE] / [TIME] / [PID]
""".trimIndent()

    companion object {
        private const val EXTRA_PKG = "pkg"

        /**
         * 「快速排除系统类名」预设清单（2.3）。
         * 勾选后以 ** 形式合并进「排除的类」，与已有规则去重。
         */
        private val SYSTEM_CLASS_PRESETS = listOf(
            "android.**" to "Android 框架（Activity/View/系统服务…）",
            "androidx.**" to "AndroidX / Material 组件库",
            "com.android.**" to "AOSP 系统应用与内部库",
            "java.**" to "Java 标准库",
            "javax.**" to "Java 扩展库",
            "kotlin.**" to "Kotlin 标准库",
            "kotlinx.**" to "Kotlin 协程与扩展库",
            "dalvik.**" to "Dalvik 虚拟机内部",
            "libcore.**" to "libcore（Apache Harmony 兼容层）",
            "com.google.android.**" to "Google Play 服务与 GMS",
            "org.apache.**" to "Apache 三方库",
            "okhttp3.**" to "OkHttp",
            "okio.**" to "Okio",
            "com.squareup.**" to "Square 系（retrofit 等）",
            "retrofit2.**" to "Retrofit",
            "io.reactivex.**" to "RxJava",
            "com.google.gson.**" to "Gson",
            "com.google.common.**" to "Guava",
            "com.google.protobuf.**" to "Protobuf",
            "org.json.**" to "org.json",
            "com.facebook.**" to "Facebook 系",
            "org.chromium.**" to "Chromium / WebView 内核",
            "org.webrtc.**" to "WebRTC",
            "com.tencent.**" to "腾讯系 SDK",
            "com.alibaba.**" to "阿里系 SDK",
            "com.baidu.**" to "百度系 SDK",
            "com.amap.**" to "高德 SDK",
            "com.bumptech.glide.**" to "Glide",
            "org.greenrobot.**" to "GreenRobot（EventBus/greenDAO）",
            "de.robv.**" to "Xposed 框架自身（始终硬排除，建议保留勾选）"
        )

        /** so 排除规则默认值：与 Profile.soExclude 保持一致，供「恢复默认」使用 */
        internal val DEFAULT_SO_EXCLUDE: String = Profile().soExclude

        fun open(ctx: Context, pkg: String) {
            val intent = Intent(ctx, ConfigActivity::class.java).putExtra(EXTRA_PKG, pkg)
            if (ctx !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        }
    }
}
