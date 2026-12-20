package com.aicode.feature.loghunter.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.aicode.feature.loghunter.common.PrintRule
import com.aicode.feature.loghunter.common.PrintRules
import com.aicode.feature.loghunter.common.Profile
import com.aicode.feature.loghunter.data.AppRepository
import com.aicode.feature.loghunter.data.ConfigStore
import org.json.JSONArray

/**
 * MT 管理器式「插桩打印」规则工作台（同步 MT 管理器「打印字符串」功能）。
 *
 * 三条能力：
 * · 打印方法返回值 —— 在调用现场捕获被调方法的返回值（字符串解密、密钥还原首选）；
 * · 打印方法参数 —— 在调用现场打印实参（可勾选第 1~6 个）；
 * · 打印字段读写 —— 在 iget/sget/iput/sput 现场打印字段值。
 *
 * **作用范围仅限 APK 静态注入**（dexlib2 离线插桩）：规则保存在该应用的配置里，
 * 注入时由 ApkInjector.injectPrintSites 在匹配的调用点 / 字段点插入打印指令，
 * 应用运行到该位置即把上下文写进日志管道。动态 Hook（Xposed / LSPosed / Root）
 * 没有调用点粒度的插桩能力，不受这些规则影响——请用「方法选择器」挑方法。
 */
class PrintRuleActivity : AppCompatActivity() {

    private var pkg: String = ""
    private lateinit var rules: MutableList<PrintRule>
    private lateinit var box: LinearLayout

    // ===== 规则编辑会话状态（对话框内改功能时需要重建对话框，且不能丢已改内容）=====
    private var editing = false
    private var editIsNew = false
    private var editBackup: PrintRule? = null
    private var editTarget: PrintRule? = null
    private var currentDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pkg = intent.getStringExtra(EXTRA_PKG) ?: run {
            finish()
            return
        }
        rules = ConfigStore.get().profileFor(pkg).printRules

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
            text = "插桩打印规则（MT 打印字符串）"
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
            setOnClickListener { save(); finish() }
        }
        bar.addView(save)
        bar.addView(TextView(this).apply {
            text = AppRepository.nameOf(this@PrintRuleActivity, pkg)
            textSize = 11f
            setPadding(dp(8f), 0, 0, 0)
        })
        return bar
    }

    private fun save() {
        runCatching {
            ConfigStore.update { cfg ->
                if (cfg.scopes[pkg] == null) {
                    cfg.scopes[pkg] = Profile.deepCopy(cfg.defaultProfile)
                }
                cfg.scopes[pkg]!!.printRules = rules.map { it.copy() }.toMutableList()
            }
        }.onFailure {
            com.aicode.feature.loghunter.common.AppLog.e("保存插桩打印规则失败（$pkg）", it)
            Toast.makeText(this, "保存失败：${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onPause() {
        save()
        super.onPause()
    }

    private fun rebuild() {
        box.removeAllViews()
        build()
    }

    private fun build() {
        val ctx = this
        box.addView(sectionCard(ctx, "这是什么",
            sectionHint(ctx,
                "同步 MT 管理器的「打印字符串」：在匹配的调用点 / 字段点插入打印指令，" +
                        "应用运行到该位置就把返回值 / 参数 / 字段值写进日志管道。" +
                        "典型用途：字符串解密结果、签名密钥、Token 打印。")
        ))

        box.addView(sectionCard(ctx, "作用范围（务必阅读）",
            sectionHint(ctx,
                "这些规则**只对 APK 静态注入生效**（「APK 注入」生成的修改版）。" +
                        "动态 Hook（Xposed / LSPosed / Root 注入）没有调用点粒度的插桩能力，" +
                        "不受本页规则影响；动态场景请用「配置 → 方法选择器」按指令数挑选方法。" +
                        "改完规则后需要重新注入 APK 才会写进修改版。")
        ))

        val enabledCount = rules.count { it.enabled }
        box.addView(sectionCard(ctx, "规则（${rules.size} 条，${enabledCount} 条启用）",
            *rules.map { ruleRow(it) }.toTypedArray(),
            buttonsRow(ctx,
                "新增规则" to { showEditor(null) },
                "导入 JSON" to { showImportDialog() }
            ),
            buttonsRow(ctx,
                "导出 JSON" to { exportJson() },
                "清空全部" to {
                    AlertDialog.Builder(ctx)
                        .setTitle("清空全部打印规则？")
                        .setMessage("删除后不可恢复（可先导出备份）")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("清空") { _, _ ->
                            rules.clear()
                            save()
                            rebuild()
                        }
                        .show()
                }
            ),
            sectionHint(ctx, "点规则本身编辑，长按删除，右侧开关控制是否启用")
        ))

        box.addView(sectionCard(ctx, "快速上手（三个示例，点一下即创建）",
            buttonsRow(ctx,
                "解密函数返回值" to { rules.add(presetDecrypt()); save(); rebuild() }
            ),
            buttonsRow(ctx,
                "方法实参" to { rules.add(presetParam()); save(); rebuild() }
            ),
            buttonsRow(ctx,
                "字段读写" to { rules.add(presetField()); save(); rebuild() }
            ),
            sectionHint(ctx, "示例只给了最常用的通配写法，创建后可点规则本身细改匹配条件")
        ))
    }

    private fun ruleRow(rule: PrintRule): View {
        val ctx = this
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6f), 0, dp(6f))
            isClickable = true
            isFocusable = true
            val ta = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
            try {
                background = ta.getDrawable(0)
            } finally {
                ta.recycle()
            }
            setOnClickListener { showEditor(rule) }
            setOnLongClickListener {
                AlertDialog.Builder(ctx)
                    .setTitle("删除这条规则？")
                    .setMessage(summaryOf(rule))
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ ->
                        rules.remove(rule)
                        save()
                        rebuild()
                    }
                    .show()
                true
            }
        }
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(ctx).apply {
            text = rule.func
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        })
        texts.addView(TextView(ctx).apply {
            text = summaryOf(rule)
            textSize = 12f
        })
        row.addView(texts)
        val sw = com.google.android.material.materialswitch.MaterialSwitch(ctx).apply {
            isChecked = rule.enabled
            setOnCheckedChangeListener { _, v ->
                rule.enabled = v
                save()
            }
        }
        row.addView(sw)
        return row
    }

    private fun summaryOf(rule: PrintRule): String {
        fun p(v: String) = v.ifBlank { "任意" }
        val head = when (rule.func) {
            PrintRules.FUNC_PARAM -> {
                val idx = if (rule.paramIndexes.isEmpty()) "全部参数"
                else "参数 ${rule.paramIndexes.sorted().joinToString("、")}"
                "参数（$idx）"
            }
            PrintRules.FUNC_FIELD -> "字段（${if (rule.fieldRead) "读" else ""}${if (rule.fieldRead && rule.fieldWrite) "/" else ""}${if (rule.fieldWrite) "写" else ""}）"
            else -> "返回值"
        }
        val base = "$head｜类 ${p(rule.clsPattern)}｜名 ${p(rule.namePattern)}"
        return if (rule.func == PrintRules.FUNC_FIELD) base else
            base + "｜指令 虚拟${if (rule.matchVirtual) "✓" else "✗"} 静态${if (rule.matchStatic) "✓" else "✗"} 直接${if (rule.matchDirect) "✓" else "✗"}"
    }

    // ===== 规则编辑器（对话框）=====

    /**
     * 打开编辑器。[origin] 为 null 表示新增。
     * 编辑期间所有改动都写在目标对象上；取消时用 [editBackup] 覆盖回去。
     * 改「功能」会重建对话框：会话状态（editing/editTarget/editBackup）保留，已改内容不丢。
     */
    private fun showEditor(origin: PrintRule?) {
        val ctx = this
        if (!editing) {
            editing = true
            editIsNew = origin == null
            editBackup = origin?.copy()
            editTarget = origin ?: PrintRule()
        }
        val rule = editTarget!!

        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6f), dp(4f), dp(6f), dp(4f))
        }

        content.addView(sectionHint(ctx, PrintRules.desc(rule.func)))
        content.addView(spinnerRow(ctx, "功能", PrintRules.FUNCS, rule.func) { picked ->
            rule.func = picked
            rebuildEditor()
        })

        content.addView(patternEdit(ctx, "方法所在类", "如 com.example.crypto.**；留空 = 任意类",
            rule.clsPattern, rule.clsRegex,
            { rule.clsPattern = it }, { rule.clsRegex = it }))
        content.addView(patternEdit(ctx, "方法名", "如 decrypt / get*Key；留空 = 任意方法",
            rule.namePattern, rule.nameRegex,
            { rule.namePattern = it }, { rule.nameRegex = it }))

        if (rule.func != PrintRules.FUNC_FIELD) {
            content.addView(patternEdit(ctx, "方法参数（参数类型描述符）",
                "如 Ljava/lang/String; 的入参写 Ljava/lang/String;；留空 = 任意",
                rule.argsPattern, rule.argsRegex,
                { rule.argsPattern = it }, { rule.argsRegex = it }))
            content.addView(patternEdit(ctx, "方法返回值（类型描述符）",
                "如 Ljava/lang/String;；留空 = 任意",
                rule.retPattern, rule.retRegex,
                { rule.retPattern = it }, { rule.retRegex = it }))

            content.addView(sectionTitle(ctx, "指令类型匹配"))
            content.addView(switchRow(ctx, "virtual / interface", "普通方法与接口方法调用", rule.matchVirtual) { rule.matchVirtual = it })
            content.addView(switchRow(ctx, "static", "静态方法调用", rule.matchStatic) { rule.matchStatic = it })
            content.addView(switchRow(ctx, "direct / super", "私有方法、构造方法与 super 调用", rule.matchDirect) { rule.matchDirect = it })

            if (rule.func == PrintRules.FUNC_PARAM) {
                content.addView(sectionTitle(ctx, "打印第几个参数"))
                val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                (1..6).forEach { n ->
                    row.addView(CheckBox(ctx).apply {
                        text = "$n"
                        textSize = 13f
                        isChecked = rule.paramIndexes.isEmpty() || rule.paramIndexes.contains(n)
                        setOnCheckedChangeListener { _, v ->
                            val cur = rule.paramIndexes.toMutableSet()
                            if (v) cur.add(n) else cur.remove(n)
                            rule.paramIndexes = cur.sorted()
                        }
                    })
                }
                content.addView(row)
                content.addView(buttonsRow(ctx,
                    "全部参数" to {
                        rule.paramIndexes = emptyList()
                        rebuildEditor()
                    }
                ))
                content.addView(sectionHint(ctx, "勾选后只打印选中的参数；点「全部参数」恢复打印所有实参"))
            }
        } else {
            content.addView(sectionTitle(ctx, "字段读写匹配"))
            content.addView(switchRow(ctx, "字段读取（iget / sget）", "", rule.fieldRead) { rule.fieldRead = it })
            content.addView(switchRow(ctx, "字段写入（iput / sput）", "", rule.fieldWrite) { rule.fieldWrite = it })
            content.addView(sectionHint(ctx, "字段模式按「方法所在类 + 方法名」匹配字段的声明类与字段名"))
        }

        val scroll = ScrollView(ctx).apply { addView(content) }
        val d = AlertDialog.Builder(ctx)
            .setTitle(if (editIsNew) "新增打印规则" else "编辑打印规则")
            .setView(scroll)
            .setNegativeButton("取消") { _, _ ->
                val backup = editBackup
                val target = editTarget
                if (!editIsNew && backup != null && target != null) {
                    copyRuleInto(backup, target)
                    rebuild()
                }
                endEditSession()
            }
            .setPositiveButton("确定") { _, _ ->
                if (editIsNew) rules.add(editTarget!!)
                save()
                endEditSession()
                rebuild()
            }
            .setOnDismissListener { endEditSession() }
            .show()
        currentDialog = d
    }

    /** 功能切换等需要重建对话框的场景（保留会话与已改内容） */
    private fun rebuildEditor() {
        currentDialog?.dismiss()
        currentDialog = null
        showEditor(null)
    }

    private fun endEditSession() {
        editing = false
        editIsNew = false
        editBackup = null
        editTarget = null
        currentDialog = null
    }

    private fun copyRuleInto(src: PrintRule, dst: PrintRule) {
        dst.enabled = src.enabled
        dst.func = src.func
        dst.clsPattern = src.clsPattern
        dst.namePattern = src.namePattern
        dst.argsPattern = src.argsPattern
        dst.retPattern = src.retPattern
        dst.clsRegex = src.clsRegex
        dst.nameRegex = src.nameRegex
        dst.argsRegex = src.argsRegex
        dst.retRegex = src.retRegex
        dst.matchVirtual = src.matchVirtual
        dst.matchStatic = src.matchStatic
        dst.matchDirect = src.matchDirect
        dst.paramIndexes = src.paramIndexes
        dst.fieldRead = src.fieldRead
        dst.fieldWrite = src.fieldWrite
    }

    /**
     * 一个匹配项 = 输入框 + 「按正则解释」开关 + 实时语法校验提示。
     * 通配语义：* 不跨包名分隔符、** 跨任意层级、! 前缀排除（与类名过滤一致）。
     */
    private fun patternEdit(
        ctx: Context,
        title: String,
        hint: String,
        value: String,
        regex: Boolean,
        onValue: (String) -> Unit,
        onRegex: (Boolean) -> Unit
    ): View {
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4f), 0, dp(4f))
        }
        val layout = TextInputLayout(ctx).apply {
            setHint(title)
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val err = TextView(ctx).apply {
            text = ""
            textSize = 11f
            setTextColor(0xFFB00020.toInt())
            setPadding(dp(4f), 0, 0, 0)
        }
        val edit = TextInputEditText(ctx).apply {
            setText(value)
            textSize = 14f
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        var regexMode = regex
        fun refresh() {
            val s = edit.text?.toString() ?: ""
            err.text = if (regexMode && s.isNotBlank() && !PrintRules.regexOk(s)) "正则语法有误，请检查" else ""
        }
        edit.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                onValue(s?.toString() ?: "")
                refresh()
            }
        })
        layout.addView(edit)
        wrap.addView(layout)
        wrap.addView(err)
        refresh()
        wrap.addView(CheckBox(ctx).apply {
            text = "按正则解释（不勾则用 * / ** / ! 通配）"
            textSize = 12f
            isChecked = regex
            setOnCheckedChangeListener { _, v ->
                regexMode = v
                onRegex(v)
                refresh()
            }
        })
        wrap.addView(TextView(ctx).apply {
            text = hint
            textSize = 11f
            setPadding(dp(4f), 0, 0, dp(2f))
        })
        return wrap
    }

    // ===== 导入 / 导出 =====

    private fun exportJson() {
        val arr = JSONArray()
        rules.forEach { arr.put(it.toJson()) }
        val text = arr.toString(2)
        val file = java.io.File(cacheDir, "打印规则-${System.currentTimeMillis()}.json")
        runCatching { file.writeText(text) }
            .onSuccess {
                shareFile(this, file, "application/json")
                copyToClipboard(this, text, "规则 JSON 已复制")
            }
            .onFailure { copyToClipboard(this, text, "规则 JSON 已复制") }
    }

    private fun showImportDialog() {
        val ctx = this
        val input = android.widget.EditText(ctx).apply {
            setText(JSONArray().apply { rules.forEach { put(it.toJson()) } }.toString(2))
            setSingleLine(false)
            minLines = 6
            gravity = Gravity.TOP
            textSize = 12f
            hint = "粘贴规则 JSON 数组：[{\"func\":\"打印方法返回值\",...},...]"
        }
        AlertDialog.Builder(ctx)
            .setTitle("导入规则 JSON")
            .setView(ScrollView(ctx).apply { addView(input) })
            .setNegativeButton("取消", null)
            .setPositiveButton("导入并替换") { _, _ ->
                val parsed = runCatching {
                    val arr = JSONArray(input.text.toString())
                    (0 until arr.length()).mapNotNull { i ->
                        arr.optJSONObject(i)?.let { PrintRule.fromJson(it) }
                    }
                }.getOrNull()
                if (parsed == null) {
                    Toast.makeText(ctx, "JSON 解析失败，请检查格式", Toast.LENGTH_SHORT).show()
                } else if (parsed.isEmpty()) {
                    Toast.makeText(ctx, "没有解析到任何规则", Toast.LENGTH_SHORT).show()
                } else {
                    rules.clear()
                    rules.addAll(parsed)
                    save()
                    rebuild()
                    Toast.makeText(ctx, "已导入 ${parsed.size} 条规则", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    // ===== 示例规则 =====

    private fun presetDecrypt() = PrintRule(
        func = PrintRules.FUNC_RETURN,
        clsPattern = "**",
        namePattern = "*decrypt*",
        retPattern = "Ljava/lang/String;"
    )

    private fun presetParam() = PrintRule(
        func = PrintRules.FUNC_PARAM,
        clsPattern = "**",
        namePattern = "*sign*",
        paramIndexes = listOf(1)
    )

    private fun presetField() = PrintRule(
        func = PrintRules.FUNC_FIELD,
        clsPattern = "**",
        namePattern = "*secret*"
    )

    companion object {
        private const val EXTRA_PKG = "pkg"

        fun open(ctx: Context, pkg: String) {
            val intent = Intent(ctx, PrintRuleActivity::class.java).putExtra(EXTRA_PKG, pkg)
            if (ctx !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        }
    }
}
