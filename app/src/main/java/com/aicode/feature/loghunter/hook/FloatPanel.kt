package com.aicode.feature.loghunter.hook

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.aicode.feature.loghunter.common.Const
import com.aicode.feature.loghunter.common.GlobalConfig
import com.aicode.feature.loghunter.common.LogRecord
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 悬浮面板：完全用代码构建界面（Hook 进程内拿不到模块资源，也不能依赖 androidx）。
 * 功能：实时日志流 / 过滤 / 级别 / 暂停 / 清空 / 导出 / 分享 / 复制 / 运行期设置 / 屏蔽或聚焦方法。
 */
class FloatPanel(val activity: Activity, private val cfg: GlobalConfig) {

    val root: FrameLayout = FrameLayout(activity)
    private val ctx: Context = activity
    private val body: FrameLayout = FrameLayout(ctx)
    private lateinit var listView: ListView
    private lateinit var statsView: TextView
    private lateinit var pathView: TextView
    private lateinit var pauseBtn: Button
    private lateinit var levelBtn: Button
    private lateinit var searchEdit: EditText
    private lateinit var settingsView: ScrollView

    private val adapter = PanelAdapter()
    private val items = ArrayList<LogRecord>()
    private val all = ArrayList<LogRecord>()

    private var filterText = ""
    private var levelFilter = "全部"
    private var lastRefresh = 0L
    private var listener: ((List<LogRecord>) -> Unit)? = null

    private val dark: Boolean get() = cfg.float.theme != "light"

    private fun bg() = if (dark) 0xEE1C1C22.toInt() else 0xEEFAFAFA.toInt()
    private fun fg() = if (dark) 0xFFEDEDED.toInt() else 0xFF1F1F1F.toInt()
    private fun sub() = if (dark) 0xFF9AA0A6.toInt() else 0xFF5F6368.toInt()
    private fun accent() = 0xFF64B5FF.toInt()

    init {
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(bg())
                cornerRadius = dp(14f).toFloat()
            }
        }
        root.addView(content, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        content.addView(header())
        content.addView(searchRow())
        content.addView(body, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        content.addView(footer())
        buildList()
        buildSettings()
        body.addView(listView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        body.addView(settingsView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            settingsView.visibility = View.GONE
        })
    }

    // ===== 界面构建 =====

    private fun header(): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(6f), dp(10f), dp(2f))
        }
        val title = TextView(ctx).apply {
            text = "日志猎手 · ${HookEnv.effPkg()}"
            setTextColor(fg())
            textSize = 13f
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(title)
        pauseBtn = btn(recordLabel()) { toggleRecord() }
        row.addView(pauseBtn)
        row.addView(btn("清空") {
            LogEngine.clear()
            all.clear()
            items.clear()
            adapter.notifyDataSetChanged()
            toast("日志已清空")
        })
        row.addView(btn("脱壳") { runUnpackNow() })
        row.addView(btn("设置") { toggleSettings() })
        row.addView(btn("收起") { FloatController.hidePanel() })
        return row
    }

    /** 悬浮窗「立即脱壳」：手动跑一轮 M1 内存扫描；Flutter 应用顺带 dump libapp.so */
    private fun runUnpackNow() {
        val p = HookEnv.profile
        if (!p.unpackEnabled && !p.flutterAdapt) {
            toast("未开启运行时插入（主程序设置里打开，重启应用后生效）")
            return
        }
        toast(if (p.unpackEnabled) "正在内存扫描 dex…" else "正在 dump Flutter 快照…")
        Thread {
            var n = 0
            runCatching { if (p.unpackEnabled) n += ShellHunter.runScanNow() }
            // 是否 Flutter 应用、是否已关闭，都由 FlutterWatch 内部判定（诊断里有依据）
            runCatching { if (p.flutterAdapt && FlutterWatch.dumpAppSoNow()) n++ }
            HookEnv.runOnMain {
                toast(if (n > 0) "本轮新 dump $n 个（见 脱壳产出 目录）" else "本轮没有新内容（可能已全部导出，或当前不是 Flutter 应用）")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun searchRow(): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(2f), dp(10f), dp(4f))
        }
        searchEdit = EditText(ctx).apply {
            hint = "过滤类名 / 方法名 / 内容"
            setHintTextColor(sub())
            setTextColor(fg())
            textSize = 12f
            setSingleLine(true)
            setBackgroundColor(if (dark) 0x33FFFFFF else 0x11000000)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    filterText = s?.toString()?.trim() ?: ""
                    applyFilter()
                }
            })
        }
        row.addView(searchEdit)
        levelBtn = btn(levelFilter) {
            levelFilter = when (levelFilter) {
                "全部" -> "E"
                "E" -> "W"
                "W" -> "I"
                "I" -> "D"
                else -> "全部"
            }
            levelBtn.text = levelFilter
            applyFilter()
        }
        row.addView(levelBtn)
        return row
    }

    private fun buildList() {
        listView = ListView(ctx).apply {
            dividerHeight = 1
            isFastScrollEnabled = true
            adapter = this@FloatPanel.adapter
            setBackgroundColor(0x00000000)
        }
        listView.onItemClickListener = AdapterView.OnItemClickListener { _, _, pos, _ ->
            val r = items.getOrNull(pos) ?: return@OnItemClickListener
            showDetail(r)
        }
        listView.onItemLongClickListener = AdapterView.OnItemLongClickListener { _, v, pos, _ ->
            val r = items.getOrNull(pos) ?: return@OnItemLongClickListener true
            showItemMenu(v, r)
            true
        }
    }

    private fun footer(): View {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10f), dp(2f), dp(10f), dp(6f))
        }
        statsView = TextView(ctx).apply {
            setTextColor(sub())
            textSize = 11f
            text = "等待日志…"
        }
        box.addView(statsView)
        pathView = TextView(ctx).apply {
            setTextColor(accent())
            textSize = 11f
            setSingleLine(true)
            text = "文件：读取中…"
            setOnClickListener {
                copyText(LogEngine.filePath())
                toast("已复制日志文件路径")
            }
        }
        box.addView(pathView)
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(btn("导出") { export(false) })
        row.addView(btn("分享") { export(true) })
        row.addView(btn("复制全部") { copy(items) })
        row.addView(btn("仅此应用") { focusToggle() })
        row.addView(btn("关闭") { FloatController.hidePanel() })
        box.addView(row)
        return box
    }

    private fun btn(text: String, cb: () -> Unit): Button = Button(ctx).apply {
        this.text = text
        textSize = 11f
        isAllCaps = false
        setTextColor(accent())
        setBackgroundColor(Color.TRANSPARENT)
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
        setOnClickListener { cb() }
    }

    private fun dp(v: Float): Int = (v * ctx.resources.displayMetrics.density).toInt()

    // ===== 设置页 =====

    private fun buildSettings() {
        val p = HookEnv.profile
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(6f), dp(12f), dp(10f))
        }
        box.addView(label("运行期设置（改动立即生效，可保存为本应用默认）", true))

        box.addView(switchRow("记录参数", p.recordParams) { p.recordParams = it })
        box.addView(switchRow("记录返回值", p.recordResult) { p.recordResult = it })
        box.addView(switchRow("记录耗时", p.recordCost) { p.recordCost = it })
        box.addView(switchRow("记录堆栈", p.recordStack) { p.recordStack = it })
        box.addView(switchRow("记录异常", p.recordThrowable) { p.recordThrowable = it })
        box.addView(switchRow("写入日志文件", LogEngine.cfg.output.writeFile) {
            LogEngine.cfg.output.writeFile = it
        })
        box.addView(switchRow("输出到 Logcat", LogEngine.cfg.output.logcat) {
            LogEngine.cfg.output.logcat = it
        })
        box.addView(switchRow("同步到下载目录", LogEngine.cfg.output.mirrorDownloads) {
            LogEngine.cfg.output.mirrorDownloads = it
        })
        box.addView(switchRow("推回主程序", LogEngine.cfg.output.bridgeApp) {
            LogEngine.cfg.output.bridgeApp = it
        })

        box.addView(label("类名包含（一行一个，支持 * 和 **）"))
        box.addView(edit(p.classInclude) { p.classInclude = it })
        box.addView(label("类名排除"))
        box.addView(edit(p.classExclude) { p.classExclude = it })
        box.addView(label("方法名包含（正则）"))
        box.addView(edit(p.methodInclude) { p.methodInclude = it })
        box.addView(label("方法名排除（正则）"))
        box.addView(edit(p.methodExclude) { p.methodExclude = it })
        box.addView(label("采样率（1 表示全部记录）"))
        box.addView(edit(p.sampleRate.toString()) {
            p.sampleRate = it.toIntOrNull()?.coerceIn(1, 1000) ?: 1
        })

        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(btn("保存为本应用配置") {
            Matcher.clearCache()
            HookEnv.context?.let { HookEnv.saveLocal(it, HookEnv.config) }
            toast("已保存到本应用，下次启动自动生效")
        })
        row.addView(btn("重新读取主程序配置") {
            HookEnv.context?.let { c ->
                val (newCfg, src) = HookEnv.loadConfig(c, HookEnv.effPkg())
                HookEnv.configSource = src
                // P1-3 修复：旧实现替换 HookEnv.profile 引用，已挂载 Hook 的回调
                // 持旧对象不生效；现走 HookLauncher.applyConfig（copyInto 原地写）。
                HookLauncher.applyConfig(c, newCfg, announce = false)
                toast("已读取：$src")
            }
        })
        row.addView(btn("返回日志") { toggleSettings() })
        box.addView(row)

        settingsView = ScrollView(ctx).apply { addView(box) }
    }

    private fun label(text: String, bold: Boolean = false): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(if (bold) fg() else sub())
        textSize = 12f
        paint.isFakeBoldText = bold
        setPadding(0, dp(6f), 0, dp(2f))
    }

    private fun switchRow(title: String, checked: Boolean, cb: (Boolean) -> Unit): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tv = TextView(ctx).apply {
            text = title
            setTextColor(fg())
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(tv)
        val sw = Switch(ctx).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, v -> cb(v) }
        }
        row.addView(sw)
        return row
    }

    private fun edit(text: String, cb: (String) -> Unit): EditText = EditText(ctx).apply {
        setText(text)
        setTextColor(fg())
        textSize = 12f
        setPadding(dp(6f), dp(4f), dp(6f), dp(4f))
        setBackgroundColor(if (dark) 0x33FFFFFF else 0x11000000)
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { cb(s?.toString() ?: "") }
        })
    }

    private fun toggleSettings() {
        val showList = listView.visibility == View.VISIBLE
        listView.visibility = if (showList) View.GONE else View.VISIBLE
        settingsView.visibility = if (showList) View.VISIBLE else View.GONE
    }

    // ===== 捕获控制 =====

    private fun activeMode(): Boolean = HookEnv.profile.captureMode == Const.CAPTURE_ACTIVE

    private fun recordLabel(): String = if (activeMode()) {
        if (Bridge.recording) "停止" else "开始"
    } else {
        if (LogEngine.paused) "继续" else "暂停"
    }

    private fun toggleRecord() {
        if (activeMode()) {
            if (Bridge.recording) {
                Bridge.stop()
                toast("已停止记录")
            } else {
                Bridge.begin()
                val sec = HookEnv.profile.activeDurationSec
                toast(if (sec > 0) "已开始记录，${sec} 秒后自动停止" else "已开始记录")
            }
        } else {
            // P2-7：走三态暂停模型（手动暂停与模式派生暂停分离，配置热切换不冲掉手动状态）
            val nowPaused = LogEngine.togglePaused()
            toast(if (nowPaused) "已暂停记录" else "已继续记录")
        }
        pauseBtn.text = recordLabel()
    }

    // ===== 数据 =====

    fun onShow() {
        listener = { _ -> refresh() }
        LogEngine.addListener(listener!!)
        refresh()
        if (HookEnv.profile.showPathToast) {
            val path = LogEngine.filePath()
            toast(if (path.isBlank()) "当前未开启文件输出，日志只在面板与 Logcat" else "日志文件：$path")
        }
    }

    fun onHide() {
        listener?.let { LogEngine.removeListener(it) }
        listener = null
    }

    private fun refresh() {
        val now = System.currentTimeMillis()
        if (now - lastRefresh < 400) return
        lastRefresh = now
        all.clear()
        all.addAll(LogEngine.snapshot())
        applyFilter()
    }

    private fun applyFilter() {
        val lv = if (levelFilter == "全部") null else levelFilter
        val list = ArrayList<LogRecord>()
        for (i in all.indices) {
            val r = all[i]
            if (lv != null && !levelAtLeast(r.level, lv)) continue
            if (filterText.isNotEmpty() && !match(r, filterText)) continue
            list.add(r)
        }
        if (cfg.ui.newestFirst) list.reverse()
        items.clear()
        items.addAll(list.take(600))
        adapter.notifyDataSetChanged()
        if (cfg.float.autoScroll) listView.setSelection(items.size - 1)
        val path = LogEngine.filePath()
        pathView.text = if (path.isBlank())
            "文件：未开启文件输出（仅面板与 Logcat）"
        else
            "文件：$path（${LogEngine.fileBytes() / 1024} KB，点击复制路径）"
        statsView.text = "${LogEngine.stats()} · 显示 ${items.size} 条" +
                (if (Bridge.recording) " · 录制中" else "") +
                (if (LogEngine.paused) " · 已暂停" else "")
        pauseBtn.text = recordLabel()
    }

    private fun levelAtLeast(level: String, min: String): Boolean {
        val order = listOf("V", "D", "I", "W", "E")
        return order.indexOf(level) >= order.indexOf(min)
    }

    private fun match(r: LogRecord, text: String): Boolean {
        val lower = text.toLowerCase(Locale.CHINA)
        return r.className.toLowerCase(Locale.CHINA).contains(lower) ||
                r.methodName.toLowerCase(Locale.CHINA).contains(lower) ||
                r.params.toLowerCase(Locale.CHINA).contains(lower) ||
                r.result.toLowerCase(Locale.CHINA).contains(lower) ||
                r.throwable.toLowerCase(Locale.CHINA).contains(lower)
    }

    private fun focusToggle() {
        val p = HookEnv.profile
        if (p.focusMethods.isEmpty()) {
            p.focusMethods = items.take(50).map { it.key() }.distinct()
            toast("已仅保留当前 ${p.focusMethods.size} 个方法")
        } else {
            p.focusMethods = emptyList()
            toast("已取消聚焦，恢复全部方法")
        }
        HookEnv.context?.let { HookEnv.saveLocal(it, HookEnv.config) }
    }

    // ===== 交互 =====

    private fun showDetail(r: LogRecord) {
        val dialog = android.app.AlertDialog.Builder(activity).create()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(14f), dp(18f), dp(10f))
        }
        val text = TextView(ctx).apply {
            this.text = r.format(cfg.output.format)
            setTextColor(0xFFDDDDDD.toInt())
            textSize = 12f
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(ctx).apply { addView(text) }
        box.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(btn("复制") { copy(listOf(r)); dialog.dismiss() })
        row.addView(btn("复制堆栈") { copyText(r.stack); dialog.dismiss() })
        row.addView(btn("屏蔽此方法") {
            val p = HookEnv.profile
            p.blockMethods = p.blockMethods + r.key()
            HookEnv.context?.let { HookEnv.saveLocal(it, HookEnv.config) }
            toast("已屏蔽 ${r.key()}")
            dialog.dismiss()
        })
        row.addView(btn("关闭") { dialog.dismiss() })
        box.addView(row)
        try {
            dialog.setView(box)
            dialog.show()
        } catch (t: Throwable) {
            toast("无法弹出窗口：" + t.message)
        }
    }

    private fun showItemMenu(v: View, r: LogRecord) {
        try {
            val menu = PopupMenu(ctx, v)
            menu.menu.add("复制这条日志")
            menu.menu.add("复制调用堆栈")
            menu.menu.add("屏蔽此方法")
            menu.menu.add("只看此方法")
            menu.menu.add("清空屏蔽与聚焦")
            menu.setOnMenuItemClickListener { item ->
                when (item.title.toString()) {
                    "复制这条日志" -> copy(listOf(r))
                    "复制调用堆栈" -> copyText(r.stack)
                    "屏蔽此方法" -> addRule(block = true, key = r.key())
                    "只看此方法" -> addRule(block = false, key = r.key())
                    "清空屏蔽与聚焦" -> {
                        HookEnv.profile.blockMethods = emptyList()
                        HookEnv.profile.focusMethods = emptyList()
                        HookEnv.context?.let { HookEnv.saveLocal(it, HookEnv.config) }
                        toast("已清空运行期规则")
                    }
                }
                true
            }
            menu.show()
        } catch (t: Throwable) {
            toast("菜单不可用：" + t.message)
        }
    }

    private fun addRule(block: Boolean, key: String) {
        val p = HookEnv.profile
        if (block) {
            p.blockMethods = (p.blockMethods + key).distinct()
        } else {
            p.focusMethods = (p.focusMethods + key).distinct()
        }
        HookEnv.context?.let { HookEnv.saveLocal(it, HookEnv.config) }
        toast(if (block) "已屏蔽 $key" else "仅记录 $key")
    }

    private fun copy(list: List<LogRecord>) {
        val text = buildString {
            list.forEach { append(it.format(cfg.output.format)) }
        }
        copyText(text)
    }

    private fun copyText(text: String) {
        try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("日志猎手", text))
            toast("已复制 ${text.length} 个字符")
        } catch (t: Throwable) {
            toast("复制失败：" + t.message)
        }
    }

    private fun export(share: Boolean) {
        val text = buildString {
            items.forEach { append(it.format(cfg.output.format)) }
        }
        if (text.isEmpty()) {
            toast("没有可导出的日志")
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())
        val name = "${HookEnv.effPkg()}-$stamp.log"
        val uri = MediaStoreIo.create(ctx, Const.MIRROR_ROOT, name, text)
        if (uri == null) {
            // 兜底：写到应用专属目录
            try {
                val dir = HookEnv.context?.getExternalFilesDir("日志猎手") ?: HookEnv.context?.filesDir
                val f = java.io.File(dir, name)
                f.writeText(text)
                toast("已导出到 ${f.absolutePath}")
            } catch (t: Throwable) {
                toast("导出失败：" + t.message)
            }
            return
        }
        if (share) {
            try {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, name)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(Intent.createChooser(intent, "分享日志").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (t: Throwable) {
                toast("分享失败：" + t.message)
            }
        } else {
            toast("已导出到 下载/日志猎手/$name")
        }
    }

    private fun toast(text: String) {
        try {
            Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }

    // ===== 列表适配器 =====

    private inner class PanelAdapter : BaseAdapter() {
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): LogRecord = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val r = items[position]
            val holder: Holder
            val view: LinearLayout
            if (convertView is LinearLayout && convertView.tag is Holder) {
                view = convertView
                holder = convertView.tag as Holder
            } else {
                view = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
                }
                val l1 = TextView(ctx).apply { textSize = 12f; setTextColor(fg()) }
                val l2 = TextView(ctx).apply { textSize = 11f; setTextColor(sub()) }
                val l3 = TextView(ctx).apply { textSize = 11f; setTextColor(accent()) }
                view.addView(l1)
                view.addView(l2)
                view.addView(l3)
                holder = Holder(l1, l2, l3)
                view.tag = holder
            }

            val head = StringBuilder()
            head.append(r.time(LogRecord.TIME_FMT)).append(' ')
            head.append(r.className.substringAfterLast('.')).append('.').append(r.methodName)
            if (r.costMs >= 0 && cfg.float.showCost) head.append("  耗时 ").append(r.costMs).append("ms")
            if (cfg.float.showThread && r.thread.isNotEmpty()) head.append("  [").append(r.thread).append(']')
            holder.line1.text = head.toString()

            val second = StringBuilder()
            if (r.params.isNotEmpty()) second.append("参数: ").append(r.params.replace('\n', ' '))
            holder.line2.text = second.toString()

            val third = StringBuilder()
            if (r.throwable.isNotEmpty()) third.append("异常: ").append(r.throwable.replace('\n', ' '))
            else if (r.result.isNotEmpty()) third.append("返回: ").append(r.result.replace('\n', ' '))
            holder.line3.text = third.toString()
            holder.line3.setTextColor(if (r.throwable.isNotEmpty()) 0xFFFF6B6B.toInt() else accent())
            return view
        }
    }

    private class Holder(val line1: TextView, val line2: TextView, val line3: TextView)
}
