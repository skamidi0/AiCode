package com.aicode.feature.settings.data.local

import android.content.Context

/**
 * 侧边栏插件分区展开/折叠状态持久化：重启 App 后保持用户上次选择，而不是每次默认展开。
 */
class DrawerPluginSectionStore(context: Context) {

    private val prefs = context.getSharedPreferences("drawer_plugin_section", Context.MODE_PRIVATE)

    fun isPluginSectionExpanded(): Boolean =
        prefs.getBoolean(KEY_PLUGIN_EXPANDED, DEFAULT_EXPANDED)

    fun savePluginSectionExpanded(expanded: Boolean) {
        prefs.edit().putBoolean(KEY_PLUGIN_EXPANDED, expanded).apply()
    }

    private companion object {
        const val KEY_PLUGIN_EXPANDED = "plugin_section_expanded"
        const val DEFAULT_EXPANDED = true
    }
}
