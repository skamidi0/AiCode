package com.aicode.feature.loghunter.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.aicode.R
import com.aicode.feature.loghunter.common.Profile
import com.aicode.feature.loghunter.data.AppRepository
import com.aicode.feature.loghunter.data.ConfigStore
import com.aicode.feature.loghunter.data.DexScanner
import com.aicode.feature.loghunter.data.MethodEntry

/**
 * 方法选择器：从目标 APK 里解析出全部类与方法，让你**手动挑出真正关心的方法**。
 *
 * 这是解决「全是系统无用函数日志」的关键——全量 Hook 会记录下所有生命周期、
 * getter/setter 与编译器生成的方法，真正有价值的业务日志反而被淹没了。
 * 挑好之后只会注入这些方法。
 */
class MethodPickerActivity : AppCompatActivity() {

    private var pkg: String = ""
    private val selected = LinkedHashSet<String>()
    private var allGroups: List<com.aicode.feature.loghunter.data.ClassGroup> = emptyList()
    private var rows: ArrayList<Row> = ArrayList()
    private lateinit var adapter: Adapter
    private lateinit var statusText: TextView
    private lateinit var searchBox: EditText
    private var onlyOwn = true
    private var hideTrivial = true
    private var minSize = 3

    sealed class Row {
        data class Cls(val name: String, val count: Int, var expanded: Boolean) : Row()
        data class Mth(val entry: MethodEntry, var checked: Boolean) : Row()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pkg = intent.getStringExtra(EXTRA_PKG) ?: ""
        if (pkg.isBlank()) {
            finish()
            return
        }
        title = "选择要注入的方法"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            setBackgroundColor(ContextCompat.getColor(this@MethodPickerActivity, R.color.brand_soft))
        }
        setContentView(root)

        val name = AppRepository.nameOf(this, pkg)
        root.addView(TextView(this).apply {
            text = "$name（$pkg）"
            textSize = 14f
            setTextColor(ContextCompat.getColor(this@MethodPickerActivity, R.color.brand))
        })
        statusText = TextView(this).apply {
            text = "准备扫描…"
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@MethodPickerActivity, R.color.text_sub))
            setPadding(0, dp(4f), 0, dp(6f))
        }
        root.addView(statusText)

        searchBox = EditText(this).apply {
            hint = "搜索类名或方法名"
            setSingleLine(true)
            textSize = 13f
        }
        root.addView(searchBox)
        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = rebuild()
        })

        // 过滤开关
        root.addView(filterRow())

        val rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MethodPickerActivity)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        adapter = Adapter()
        rv.adapter = adapter
        root.addView(rv)

        root.addView(bottomBar())

        // 载入已保存的选择
        val saved = ConfigStore.get().profileFor(pkg).explicitMethods
        selected.addAll(saved)

        scan()
    }

    private fun filterRow(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun cb(text: String, init: Boolean, onChange: (Boolean) -> Unit): CheckBox =
            CheckBox(this).apply {
                this.text = text
                textSize = 12f
                isChecked = init
                setOnCheckedChangeListener { _, v ->
                    onChange(v)
                    scan()
                }
            }
        box.addView(cb("只看本应用", onlyOwn) { onlyOwn = it })
        box.addView(cb("隐藏琐碎方法", hideTrivial) { hideTrivial = it })
        return box
    }

    private fun bottomBar(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8f), 0, 0)
        }
        val btnSave = MaterialButton(this).apply {
            text = "保存（0）"
            textSize = 13f
            setOnClickListener { save() }
        }
        box.addView(btnSave, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        saveBtn = btnSave
        box.addView(MaterialButton(this).apply {
            text = "全选可见"
            textSize = 12f
            setOnClickListener { selectVisible(true) }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(MaterialButton(this).apply {
            text = "清空"
            textSize = 12f
            setOnClickListener { selectVisible(false) }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return box
    }

    private lateinit var saveBtn: MaterialButton

    private fun scan() {
        statusText.text = "正在解析 dex…"
        rows.clear()
        adapter.notifyDataSetChanged()
        Thread {
            val info = try {
                packageManager.getApplicationInfo(pkg, 0)
            } catch (_: Throwable) {
                null
            }
            val paths = DexScanner.apkPaths(pkg, info)
            val result = DexScanner.scan(paths, cacheDir, pkg, onlyOwn, hideTrivial, minSize) { msg ->
                runOnUiThread { statusText.text = msg }
            }
            runOnUiThread {
                if (result.error != null) {
                    statusText.text = "解析失败：${result.error}\n路径：${paths.joinToString("\n")}"
                    return@runOnUiThread
                }
                allGroups = result.classes
                statusText.text = "共 ${result.classes.size} 个类 / ${result.totalMethods} 个方法" +
                        if (selected.isEmpty()) "" else "（已选 ${selected.size} 个）"
                rebuild()
            }
        }.start()
    }

    private fun rebuild() {
        val q = searchBox.text.toString().trim()
        rows.clear()
        for (g in allGroups) {
            val ms = if (q.isEmpty()) g.methods
            else g.methods.filter { it.cls.contains(q, true) || it.name.contains(q, true) }
            if (ms.isEmpty()) continue
            rows.add(Row.Cls(g.name, ms.size, q.isNotEmpty()))
            if (q.isNotEmpty()) {
                ms.forEach { rows.add(Row.Mth(it, selected.contains(it.key))) }
            }
        }
        adapter.notifyDataSetChanged()
        if (::saveBtn.isInitialized) saveBtn.text = "保存（${selected.size}）"
    }

    private fun selectVisible(on: Boolean) {
        rows.filterIsInstance<Row.Mth>().forEach { r ->
            if (on) selected.add(r.entry.key) else selected.remove(r.entry.key)
            r.checked = on
        }
        adapter.notifyDataSetChanged()
        saveBtn.text = "保存（${selected.size}）"
    }

    private fun save() {
        ConfigStore.update { c ->
            // P1-8 修复：对未勾选进作用域的应用选方法时，profileFor(pkg) 返回的是
            // defaultProfile——旧实现把 explicitMethods 原地写进默认配置，
            // 之后所有新勾选的应用都继承这批方法，用户完全不知情。
            // 现在没有独立配置就先深拷贝一份默认配置（P1-9），再写入。
            if (c.scopes[pkg] == null) {
                c.scopes[pkg] = Profile.deepCopy(c.defaultProfile)
            }
            val p = c.scopes[pkg]!!
            p.explicitMethods = ArrayList(selected)
        }
        Toast.makeText(
            this,
            "已保存 ${selected.size} 个方法。重启目标应用后只会注入这些方法。",
            Toast.LENGTH_LONG
        ).show()
        finish()
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemViewType(pos: Int): Int =
            if (rows[pos] is Row.Cls) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, type: Int): RecyclerView.ViewHolder {
            return if (type == 0) {
                val tv = TextView(this@MethodPickerActivity).apply {
                    textSize = 13.5f
                    setTextColor(ContextCompat.getColor(this@MethodPickerActivity, R.color.text_main))
                    setPadding(dp(6f), dp(10f), dp(6f), dp(10f))
                    background = ContextCompat.getDrawable(
                        this@MethodPickerActivity, android.R.drawable.list_selector_background
                    )
                }
                object : RecyclerView.ViewHolder(tv) {}
            } else {
                val cb = CheckBox(this@MethodPickerActivity).apply {
                    textSize = 12.5f
                    setPadding(dp(18f), dp(6f), dp(6f), dp(6f))
                }
                object : RecyclerView.ViewHolder(cb) {}
            }
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val row = rows[pos]
            if (row is Row.Cls) {
                val tv = h.itemView as TextView
                tv.text = "▸ ${row.name.substringAfterLast('.')}（${row.count}）"
                tv.setOnClickListener {
                    row.expanded = !row.expanded
                    if (row.expanded) {
                        val g = allGroups.firstOrNull { it.name == row.name }
                        if (g == null) { notifyItemChanged(rows.indexOf(row)); return@setOnClickListener }
                        val idx = rows.indexOf(row)
                        val add = g.methods.map { Row.Mth(it, selected.contains(it.key)) }
                        rows.addAll(idx + 1, add)
                        notifyItemRangeInserted(idx + 1, add.size)
                        notifyItemChanged(idx)
                    } else {
                        val idx = rows.indexOf(row)
                        var end = idx + 1
                        while (end < rows.size && rows[end] is Row.Mth) end++
                        if (end > idx + 1) {
                            rows.subList(idx + 1, end).clear()
                            notifyItemRangeRemoved(idx + 1, end - idx - 1)
                        }
                    }
                }
            } else if (row is Row.Mth) {
                val cb = h.itemView as CheckBox
                cb.text = "${row.entry.pretty()}   [${row.entry.size} 条指令]"
                cb.setOnCheckedChangeListener(null)
                cb.isChecked = row.checked
                cb.setOnCheckedChangeListener { _, v ->
                    row.checked = v
                    if (v) selected.add(row.entry.key) else selected.remove(row.entry.key)
                    if (::saveBtn.isInitialized) saveBtn.text = "保存（${selected.size}）"
                }
            }
        }

        override fun getItemCount(): Int = rows.size
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val EXTRA_PKG = "pkg"

        fun open(ctx: Context, pkg: String) {
            val i = Intent(ctx, MethodPickerActivity::class.java)
                .putExtra(EXTRA_PKG, pkg)
            if (ctx is Activity) ctx.startActivity(i)
            else {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(i)
            }
        }
    }
}
