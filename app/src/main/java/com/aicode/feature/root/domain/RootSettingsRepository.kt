package com.aicode.feature.root.domain

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Root 权限页的三项设置。 */
data class RootSettings(
    /** 总开关：开启后 AI 才可获得 uid 0 身份直接操作系统。 */
    val enabled: Boolean = false,
    /** 允许读写 /data/data 等其它应用私有目录（包含登录凭证，风险更高）。 */
    val allowOtherAppData: Boolean = false,
    /** 跳过逐次确认：root 命令不再每次弹窗，由 AI 直接执行。 */
    val skipConfirm: Boolean = false,
    /** 最近一次探测是否真正拿到 uid 0；持久化后工具可用性无需等用户进设置页才刷新。 */
    val suReady: Boolean = false
)

/**
 * Root 权限设置持久化（SharedPreferences，与项目里其它轻量设置一致）。
 *
 * [settings] 供 UI 观察；[current] 给工具层同步读取（工具不是 Composable，拿不到 Flow）。
 */
@Singleton
class RootSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val prefs = context.getSharedPreferences("root_permission", Context.MODE_PRIVATE)

    @Volatile
    private var snapshot = loadFromPrefs()

    private val _settings = MutableStateFlow(snapshot)
    val settings: StateFlow<RootSettings> = _settings.asStateFlow()

    fun current(): RootSettings = snapshot

    fun update(transform: (RootSettings) -> RootSettings) {
        val next = transform(snapshot)
        snapshot = next
        _settings.value = next
        prefs.edit()
            .putBoolean(KEY_ENABLED, next.enabled)
            .putBoolean(KEY_ALLOW_OTHER_APP_DATA, next.allowOtherAppData)
            .putBoolean(KEY_SKIP_CONFIRM, next.skipConfirm)
            .putBoolean(KEY_SU_READY, next.suReady)
            .apply()
    }

    private fun loadFromPrefs() = RootSettings(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        allowOtherAppData = prefs.getBoolean(KEY_ALLOW_OTHER_APP_DATA, false),
        skipConfirm = prefs.getBoolean(KEY_SKIP_CONFIRM, false),
        suReady = prefs.getBoolean(KEY_SU_READY, false)
    )

    private companion object {
        const val KEY_ENABLED = "enabled"
        const val KEY_ALLOW_OTHER_APP_DATA = "allow_other_app_data"
        const val KEY_SKIP_CONFIRM = "skip_confirm"
        const val KEY_SU_READY = "su_ready"
    }
}
