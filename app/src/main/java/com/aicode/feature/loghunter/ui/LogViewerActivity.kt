package com.aicode.feature.loghunter.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import com.aicode.R
import com.aicode.feature.loghunter.common.LogRecord
import com.aicode.feature.loghunter.data.AppRepository
import com.aicode.feature.loghunter.data.CallGraph
import com.aicode.feature.loghunter.data.ConfigStore
import com.aicode.feature.loghunter.data.LogRepository
import com.aicode.databinding.ActivityLogViewerBinding
import com.aicode.databinding.ItemLogBinding

/** 日志查看器：支持搜索、级别筛选、复制、导出、分享、删除。 */
class LogViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLogViewerBinding
    private var pkg: String? = null
    private var mirrorName: String? = null
    private var records: List<LogRecord> = emptyList()
    private var rawLines: List<String> = emptyList()
    private var query = ""
    private var kind = "全部"
    /** 视图模式：flat=平铺 / chain=调用树 / hot=热点统计 */
    private var viewMode = "flat"
    private val adapter = LineAdapter()

    /** 击键防抖（P3-9）：搜索框每次击旧实现对全部 records 逐条 format，万级记录下输入即卡 */
    private val handler = Handler(Looper.getMainLooper())
    private var pendingFilter: Runnable? = null

    /**
     * 预格式缓存（P3-9）：records → 渲染行的映射只在数据加载或格式模板变化时计算一次，
     * 之后搜索/筛选只做轻量的字符串匹配，不再逐条 format。
     * cacheKey 记录生成缓存时使用的格式模板，模板被改（设置页）后自动失效重算。
     */
    private var formattedCache: List<String>? = null
    private var cacheKey: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLogViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        pkg = intent.getStringExtra(EXTRA_PKG)
        mirrorName = intent.getStringExtra(EXTRA_NAME)
        val title = pkg?.let { AppRepository.nameOf(this, it) } ?: mirrorName ?: "日志查看"
        supportActionBar?.title = title
        binding.toolbar.title = title

        binding.recycler.layoutManager = LinearLayoutManager(this)
        binding.recycler.adapter = adapter

        binding.etSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                query = s?.toString()?.trim() ?: ""
                // P3-9：防抖 250ms，连续击键只算最后一次，避免每次击键全量重算
                pendingFilter?.let { handler.removeCallbacks(it) }
                pendingFilter = Runnable {
                    if (isFinishing || isDestroyed) return@Runnable
                    adapter.submit(currentLines())
                }.also { handler.postDelayed(it, 250) }
            }
        })

        val chips = listOf(binding.chipAll to "全部", binding.chipError to "异常",
            binding.chipSlow to "耗时", binding.chipField to "字段")
        chips.forEach { (button, value) ->
            button.setOnClickListener {
                kind = value
                chips.forEach { (b, _) -> b.setBackgroundColor(0x00000000) }
                button.setBackgroundColor(0x334C9AFF)
                adapter.submit(currentLines())
            }
        }
        binding.chipAll.setBackgroundColor(0x334C9AFF)

        binding.btnCopy.setOnClickListener { copyToClipboard(this, adapter.items.joinToString("\n")) }
        binding.btnExport.setOnClickListener { export(false) }
        binding.btnShare.setOnClickListener { export(true) }
        binding.btnDelete.setOnClickListener { delete() }

        // 视图切换：平铺 / 调用树 / 热点（高级功能，2.3 新增）
        val viewButtons = listOf(binding.btnViewFlat to "flat", binding.btnViewChain to "chain", binding.btnViewHot to "hot")
        viewButtons.forEach { (button, mode) ->
            button.setOnClickListener {
                viewMode = mode
                viewButtons.forEach { (b, _) -> b.setBackgroundColor(0x00000000) }
                button.setBackgroundColor(0x334C9AFF)
                adapter.submit(currentLines())
            }
        }
        binding.btnViewFlat.setBackgroundColor(0x334C9AFF)

        load()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onDestroy() {
        pendingFilter?.let { handler.removeCallbacks(it) }
        pendingFilter = null
        super.onDestroy()
    }

    private fun load() {
        val p = pkg
        if (p != null) {
            Thread {
                val list = LogRepository.readAll(this, p)
                // P3-9：预格式缓存放在读取线程里一起算掉，首屏渲染不再逐条 format
                val cfg = ConfigStore.get()
                val pre = list.map { it.format(cfg.output.format).trimEnd() }
                runOnUiThread {
                    records = list
                    formattedCache = pre
                    cacheKey = cfg.output.format
                    adapter.submit(currentLines())
                    Snackbar.make(binding.root, "共 ${list.size} 条", Snackbar.LENGTH_SHORT).show()
                }
            }.start()
        } else {
            val name = mirrorName
            if (name != null) {
                Thread {
                    val text = LogRepository.mirrorText(this, name) ?: ""
                    runOnUiThread {
                        rawLines = text.split('\n')
                        adapter.submit(currentLines())
                    }
                }.start()
            }
        }
    }

    /** 取（必要时重建）records 的预格式渲染行；与 records 逐下标对齐 */
    private fun formattedLines(fmt: String): List<String> {
        val hit = formattedCache
        if (hit != null && cacheKey == fmt) return hit
        val built = records.map { it.format(fmt).trimEnd() }
        formattedCache = built
        cacheKey = fmt
        return built
    }

    private fun currentLines(): List<String> {
        val cfg = ConfigStore.get()
        val lines = ArrayList<String>()
        if (pkg != null) {
            // 高级视图：调用树 / 热点统计（需要 callId 数据；没有时给出提示而非空白）
            if (viewMode == "chain" || viewMode == "hot") {
                return when (viewMode) {
                    "chain" -> {
                        val hasChain = records.any { it.callId != 0L }
                        if (!hasChain) listOf("（没有调用链数据。请到「设置 → 实验功能」打开「调用链重建」后重启目标应用）")
                        else CallGraph.render(CallGraph.build(records)) { r ->
                            "${r.timeMs}-${r.className.substringAfterLast('.')}.${r.methodName}(${r.costMs}ms)"
                        }.trimEnd().split('\n')
                    }
                    else -> {
                        if (records.isEmpty()) listOf("（暂无数据）")
                        else buildList {
                            add("方法调用热点（按总耗时排序，前 20；F3 起含均值与 P50/P90/P99 分位数）：")
                            CallGraph.hotspotReport(records).forEach { m ->
                                add("  ${m.key} · ${m.count} 次 · 总 ${m.totalMs}ms")
                                add("      均 ${m.avgMs}ms · 最大 ${m.maxMs}ms · P50 ${m.p50Ms}ms · P90 ${m.p90Ms}ms · P99 ${m.p99Ms}ms")
                            }
                        }
                    }
                }
            }
            // P3-9：用预格式缓存按下标取渲染行，只做轻量匹配，不再逐条 format
            val formatted = formattedLines(cfg.output.format)
            for (i in records.indices) {
                val r = records[i]
                when (kind) {
                    "异常" -> if (r.throwable.isEmpty()) continue
                    "耗时" -> if (r.costMs < 0) continue
                    "字段" -> if (r.kind != "FIELD") continue
                }
                if (query.isNotEmpty() && !r.className.contains(query, true) &&
                    !r.methodName.contains(query, true) &&
                    !r.params.contains(query, true) &&
                    !r.result.contains(query, true) &&
                    !r.throwable.contains(query, true)
                ) continue
                lines.add(formatted[i])
            }
        } else {
            for (line in rawLines) {
                if (query.isNotEmpty() && !line.contains(query, true)) continue
                lines.add(line)
            }
        }
        if (cfg.ui.newestFirst) lines.reverse()
        return lines
    }

    private fun export(share: Boolean) {
        val lines = adapter.items
        if (lines.isEmpty()) {
            Snackbar.make(binding.root, "没有可导出的内容", Snackbar.LENGTH_SHORT).show()
            return
        }
        val name = "${pkg ?: mirrorName?.removeSuffix(".log")}-${LogRepository.stamp()}"
        val cfg = ConfigStore.get()
        if (pkg != null) {
            val list = records
            val file = if (cfg.ui.exportFormat == "zip")
                LogRepository.exportZip(this, "$name.zip", list, cfg.output.format)
            else
                LogRepository.exportFile(this, "$name.txt", list, cfg.output.format)
            if (share) shareFile(this, file) else
                Snackbar.make(binding.root, "已导出到 ${file.absolutePath}", Snackbar.LENGTH_LONG).show()
        } else {
            val file = LogRepository.exportFile(this, "$name.txt", emptyList(), cfg.output.format)
            file.writeText(lines.joinToString("\n"))
            if (share) shareFile(this, file) else
                Snackbar.make(binding.root, "已导出到 ${file.absolutePath}", Snackbar.LENGTH_LONG).show()
        }
    }

    private fun delete() {
        val p = pkg
        if (p != null) {
            LogRepository.clear(this, p)
            records = emptyList()
            adapter.submit(emptyList())
            Snackbar.make(binding.root, "已删除该应用的日志", Snackbar.LENGTH_SHORT).show()
        } else {
            Snackbar.make(binding.root, "镜像文件请在文件管理器中删除", Snackbar.LENGTH_SHORT).show()
        }
    }

    private inner class LineAdapter : RecyclerView.Adapter<LineAdapter.Holder>() {

        val items = ArrayList<String>()
        private var highlights = emptyList<String>()

        fun submit(list: List<String>) {
            items.clear()
            items.addAll(list)
            highlights = ConfigStore.get().ui.highlight.split('\n', ',', ' ')
                .map { it.trim() }.filter { it.isNotEmpty() }
            notifyDataSetChanged()
            if (items.isEmpty()) {
                Snackbar.make(binding.root, "没有匹配的日志", Snackbar.LENGTH_SHORT).show()
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val b = ItemLogBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(b)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val text = items[position]
            holder.b.tvLog.text = text
            val hit = highlights.any { text.contains(it, true) }
            holder.b.tvLog.setTextColor(
                ContextCompat.getColor(
                    this@LogViewerActivity,
                    if (hit) R.color.warn else R.color.log_text
                )
            )
        }

        override fun getItemCount(): Int = items.size

        inner class Holder(val b: ItemLogBinding) : RecyclerView.ViewHolder(b.root)
    }

    companion object {
        private const val EXTRA_PKG = "pkg"
        private const val EXTRA_NAME = "name"

        fun open(ctx: Context, pkg: String) {
            val intent = Intent(ctx, LogViewerActivity::class.java).putExtra(EXTRA_PKG, pkg)
            if (ctx !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        }

        fun openMirror(ctx: Context, name: String) {
            val intent = Intent(ctx, LogViewerActivity::class.java).putExtra(EXTRA_NAME, name)
            if (ctx !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        }
    }
}
