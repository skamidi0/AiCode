package com.aicode.feature.loghunter.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import android.widget.Toast
import com.google.android.material.snackbar.Snackbar
import com.aicode.R
import com.aicode.feature.loghunter.data.AppEntry
import com.aicode.feature.loghunter.data.AppRepository
import com.aicode.feature.loghunter.data.ConfigStore
import com.aicode.databinding.FragmentScopeBinding
import com.aicode.databinding.ItemAppBinding
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class ScopeFragment : Fragment(), Refreshable {

    private var _binding: FragmentScopeBinding? = null
    private val binding get() = _binding!!
    private val adapter = AppAdapter()
    private var userOnly = true

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentScopeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onDestroyView() {
        // 图标线程池随视图销毁，避免 Fragment 重建后拿到已关闭的池
        adapter.shutdownIcons()
        _binding = null
        super.onDestroyView()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.recycler.layoutManager = LinearLayoutManager(requireContext())
        binding.recycler.adapter = adapter

        binding.etSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                adapter.query = s?.toString()?.trim() ?: ""
                adapter.refresh()
            }
        })

        binding.switchUserOnly.isChecked = userOnly
        binding.switchUserOnly.setOnCheckedChangeListener { _, v ->
            userOnly = v
            load()
        }

        binding.btnSelectAll.setOnClickListener {
            adapter.current().forEach { ConfigStore.setScope(it.pkg, true) }
            adapter.notifyDataSetChanged()
            Snackbar.make(binding.root, "已把当前列表全部加入作用域", Snackbar.LENGTH_SHORT).show()
        }

        binding.btnRootInject.setOnClickListener {
            RootInjectActivity.open(requireContext(), ConfigStore.selectedPackages().firstOrNull() ?: "")
        }
        binding.btnInject.setOnClickListener {
            val selected = ConfigStore.selectedPackages()
            val target = selected.firstOrNull()
            InjectActivity.open(requireContext(), target ?: "")
            if (target == null) {
                Toast.makeText(requireContext(), "没勾选应用也能用：进去后可直接选一个 APK 文件", Toast.LENGTH_LONG).show()
            }
        }
        binding.btnClearAll.setOnClickListener {
            ConfigStore.update { it.scopes.clear() }
            adapter.notifyDataSetChanged()
            Snackbar.make(binding.root, "已清空作用域", Snackbar.LENGTH_SHORT).show()
        }

        load()
    }

    private fun load() {
        binding.progress.visibility = View.VISIBLE
        binding.tvEmpty.visibility = View.GONE
        val ctx = requireContext()
        Thread {
            val list = runCatching { AppRepository.load(ctx, userOnly) }
                .onFailure { com.aicode.feature.loghunter.common.AppLog.e("读取应用列表失败", it) }
                .getOrDefault(emptyList())
            activity?.runOnUiThread {
                if (_binding == null) return@runOnUiThread
                adapter.submit(list)
                binding.progress.visibility = View.GONE
                binding.tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            }
        }.start()
    }

    override fun refresh() {
        if (_binding == null) return
        adapter.notifyDataSetChanged()
    }

    private inner class AppAdapter : RecyclerView.Adapter<AppAdapter.Holder>() {

        private val all = ArrayList<AppEntry>()
        private val shown = ArrayList<AppEntry>()

        // 图标缓存：只存成功加载的结果（null 绝不入缓存，否则 bind 时 containsKey 为真
        // 却 setImageDrawable(null)，图标直接空白——这正是「显示不全」的根因）
        private val iconCache = ConcurrentHashMap<String, Drawable>()
        /** 已知加载失败的包名：占位图展示，不再反复重试 */
        private val iconFailed = ConcurrentHashMap.newKeySet<String>()
        /** 正在加载中的包名：同包不重复派发任务 */
        private val iconLoading = ConcurrentHashMap.newKeySet<String>()
        var query: String = ""

        /**
         * 图标加载线程池：固定 2 个并发、稍低优先级。
         * 旧实现每 bind 一个未缓存图标就 new 一条线程，快速滑动时会瞬时几十条线程
         * 抢 PackageManager（binder 调用），既卡又乱——「图标混乱不堪」的根因。
         */
        @Volatile
        private var iconExec: ExecutorService? = null

        private fun iconExecutor(): ExecutorService =
            iconExec ?: synchronized(this) {
                iconExec ?: Executors.newFixedThreadPool(2) { r ->
                    Thread(r, "日志猎手-图标").apply { priority = Thread.NORM_PRIORITY - 1 }
                }.also { iconExec = it }
            }

        /** 视图销毁时调用：停掉图标加载，Fragment 重建时按需重新建池 */
        fun shutdownIcons() {
            synchronized(this) {
                iconExec?.shutdownNow()
                iconExec = null
            }
            iconLoading.clear()
        }

        fun submit(list: List<AppEntry>) {
            all.clear()
            all.addAll(list)
            refresh()
        }

        fun current(): List<AppEntry> = shown

        fun refresh() {
            shown.clear()
            val q = query.lowercase()
            for (e in all) {
                if (q.isEmpty() || e.name.lowercase().contains(q) || e.pkg.lowercase().contains(q)) {
                    shown.add(e)
                }
            }
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val b = ItemAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(b)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(shown[position])
        }

        override fun getItemCount(): Int = shown.size

        private inner class Holder(private val b: ItemAppBinding) : RecyclerView.ViewHolder(b.root) {

            fun bind(e: AppEntry) {
                b.tvName.text = e.name
                b.tvPkg.text = e.pkg
                val selected = ConfigStore.isSelected(e.pkg)
                b.check.isChecked = selected

                // 图标：缓存命中直接显示；否则先占位，再交给限量线程池异步加载。
                // 加载完成后按包名找到当前位置 notifyItemChanged——不直接戳 ViewHolder，
                // 彻底消除快速滑动时的「图标张冠李戴」。
                val cached = iconCache[e.pkg]
                if (cached != null) {
                    b.ivIcon.setImageDrawable(cached)
                } else {
                    b.ivIcon.setImageDrawable(placeholder)
                    if (e.pkg !in iconFailed && iconLoading.add(e.pkg)) {
                        val appCtx = requireContext().applicationContext
                        iconExecutor().execute {
                            val d = runCatching { loadIcon(appCtx, e.pkg) }.getOrNull()
                            iconLoading.remove(e.pkg)
                            if (d != null) iconCache[e.pkg] = d else iconFailed.add(e.pkg)
                            activity?.runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                val pos = shown.indexOfFirst { it.pkg == e.pkg }
                                if (pos >= 0) notifyItemChanged(pos)
                            }
                        }
                    }
                }

                if (selected) {
                    b.tvMode.visibility = View.VISIBLE
                    b.tvMode.text = ConfigStore.profileOf(e.pkg).mode
                } else {
                    b.tvMode.visibility = View.GONE
                }

                // 选方法是纯离线解析目标 APK，**不需要 Hook、不需要 Root、也不需要应用在运行**
                val n = ConfigStore.profileOf(e.pkg).explicitMethods.size
                b.tvPick.text = if (n > 0) "选方法($n)" else "选方法"
                b.tvPick.setOnClickListener {
                    MethodPickerActivity.open(requireContext(), e.pkg)
                }

                b.check.setOnClickListener {
                    ConfigStore.setScope(e.pkg, b.check.isChecked)
                    if (b.check.isChecked) {
                        b.tvMode.visibility = View.VISIBLE
                        b.tvMode.text = ConfigStore.profileOf(e.pkg).mode
                    } else {
                        b.tvMode.visibility = View.GONE
                    }
                }
                b.ivConfig.setOnClickListener {
                    ConfigActivity.open(requireContext(), e.pkg)
                }
                b.root.setOnClickListener { b.check.toggle() }
            }
        }
    }

    /** 图标占位图（图标加载完成前 / 加载失败时显示，避免空白） */
    private val placeholder: Drawable? by lazy {
        runCatching { ContextCompat.getDrawable(requireContext(), R.drawable.ic_placeholder) }.getOrNull()
    }

    /**
     * 加载应用图标并降采样到列表尺寸。
     * 全分辨率图标（常见 192~256px）缓存几百个要吃几十 MB 内存；自适应图标与旧式
     * 图标混排显示效果也不统一。统一画到列表尺寸的位图上，两个问题一起解决。
     */
    private fun loadIcon(ctx: android.content.Context, pkg: String): Drawable? {
        val d = try {
            ctx.packageManager.getApplicationIcon(pkg)
        } catch (_: Throwable) {
            return null
        }
        val px = (38f * ctx.resources.displayMetrics.density + 0.5f).toInt().coerceIn(48, 128)
        return try {
            val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            d.setBounds(0, 0, px, px)
            d.draw(canvas)
            BitmapDrawable(ctx.resources, bmp)
        } catch (_: Throwable) {
            d // 降采样失败就用原图，总比空白好
        }
    }
}
