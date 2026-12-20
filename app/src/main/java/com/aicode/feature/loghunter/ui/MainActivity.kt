package com.aicode.feature.loghunter.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.aicode.R
import com.aicode.feature.loghunter.data.ConfigStore
import com.aicode.feature.loghunter.data.Env
import com.aicode.feature.loghunter.data.RootShell
import com.aicode.databinding.ActivityMainBinding

/**
 * 主界面：ViewPager2 承载 5 个页签，左右滑动即可切换；
 * 底部导航与滑动双向同步（点导航=翻页，翻页=选中导航）。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    /** 页签顺序与底部导航一致：首页 / 作用域 / 日志 / 悬浮球 / 设置 */
    private val tabIds = listOf(R.id.nav_home, R.id.nav_scope, R.id.nav_logs, R.id.nav_float, R.id.nav_settings)
    private val tabTitles = listOf(R.string.tab_home, R.string.tab_scope, R.string.tab_logs, R.string.tab_float, R.string.tab_settings)

    /** 防止「翻页→选中导航→又设置翻页」的循环触发 */
    private var syncing = false

    private val pageCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) {
            syncing = true
            binding.bottomNav.selectedItemId = tabIds[position]
            binding.toolbar.setTitle(if (position == 0) R.string.lh_app_name else tabTitles[position])
            syncing = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        runCatching {
            applyTheme()
            super.onCreate(savedInstanceState)
            binding = ActivityMainBinding.inflate(layoutInflater)
            setContentView(binding.root)
            setSupportActionBar(binding.toolbar)

            binding.pager.adapter = PagerAdapter(this)
            binding.pager.registerOnPageChangeCallback(pageCallback)

            ensureNotifyPermission()
            if (!RootShell.checked) RootShell.check { }
            Thread { Env.detect(applicationContext) }.start()

            binding.bottomNav.setOnItemSelectedListener { item ->
                val index = tabIds.indexOf(item.itemId)
                if (index >= 0 && !syncing) binding.pager.currentItem = index
                true
            }
            binding.bottomNav.setOnItemReselectedListener {
                // 再次点击当前页签时刷新（FragmentStateAdapter 的 fragment tag 固定为 "f"+position）
                val f = supportFragmentManager.findFragmentByTag("f" + binding.pager.currentItem)
                if (f is Refreshable) f.refresh()
            }
        }.onFailure { com.aicode.feature.loghunter.common.AppLog.e("MainActivity.onCreate", it) }
    }

    private fun applyTheme() {
        when (ConfigStore.get().ui.theme) {
            "dark" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
            "light" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
            else -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        }
    }

    /** 状态通知需要 Android 13+ 的通知权限，用到时才申请 */
    private fun ensureNotifyPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val cfg = ConfigStore.get()
        if (!cfg.enabled || !cfg.defaultProfile.notifyEnabled) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
        }
    }

    /** 供子页面跳转到指定页签（并保持底部选中态） */
    fun switchToPublic(id: Int) {
        val index = tabIds.indexOf(id)
        if (index >= 0) binding.pager.currentItem = index
    }

    private inner class PagerAdapter(fa: FragmentActivity) : FragmentStateAdapter(fa) {
        override fun getItemCount(): Int = tabIds.size
        override fun createFragment(position: Int): Fragment = when (position) {
            1 -> ScopeFragment()
            2 -> LogFragment()
            3 -> FloatFragment()
            4 -> SettingsFragment()
            else -> HomeFragment()
        }
    }
}

interface Refreshable {
    fun refresh()
}
