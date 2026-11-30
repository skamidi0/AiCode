package com.aicode.feature.virtualscreen.domain

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** 虚拟屏 / AI 悬浮窗的持久化设置。 */
data class VirtualScreenSettings(
    /** 虚拟屏总开关。 */
    val enabled: Boolean = false,
    /** 允许 AI 操作走 Shizuku shell。 */
    val shizukuChannel: Boolean = true,
    /** 允许 AI 操作走 root shell。 */
    val rootChannel: Boolean = false,
    /** 悬浮窗宽度（dp）。 */
    val widthDp: Int = 360,
    /** 悬浮窗高度（dp）。 */
    val heightDp: Int = 640,
    /** 悬浮窗左上角位置（px，WindowManager 坐标系）。-1 表示由系统/首次布局决定。 */
    val overlayX: Int = -1,
    val overlayY: Int = -1,
    /** 已最小化为悬浮图标。 */
    val minimized: Boolean = false,
    /** 贴边后隐藏在侧边栏，只露出窄条。 */
    val edgeHidden: Boolean = false,
    /** 最近一次 AI 操作摘要，供悬浮窗展示。 */
    val lastAction: String = "",
    /** 最近一次操作的详细输出/错误摘要。 */
    val lastDetail: String = "",
    /** 当前虚拟屏 displayId；-1 表示尚未创建。 */
    val displayId: Int = -1,
    /** 用户点击终止后，本轮操作应尽快停止。 */
    val stopRequested: Boolean = false
)

/**
 * 虚拟屏设置持久化。
 *
 * UI 通过 [settings] 观察；AI 工具和悬浮窗服务通过 [current] 同步读取快照。
 */
@Singleton
class VirtualScreenSettingsRepository @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val prefs = context.getSharedPreferences("virtual_screen", Context.MODE_PRIVATE)

    @Volatile
    private var snapshot = loadFromPrefs()

    private val _settings = MutableStateFlow(snapshot)
    val settings: StateFlow<VirtualScreenSettings> = _settings.asStateFlow()

    fun current(): VirtualScreenSettings = snapshot

    fun update(transform: (VirtualScreenSettings) -> VirtualScreenSettings) {
        val next = transform(snapshot)
        snapshot = next
        _settings.value = next
        prefs.edit()
            .putBoolean(KEY_ENABLED, next.enabled)
            .putBoolean(KEY_SHIZUKU_CHANNEL, next.shizukuChannel)
            .putBoolean(KEY_ROOT_CHANNEL, next.rootChannel)
            .putInt(KEY_WIDTH, next.widthDp)
            .putInt(KEY_HEIGHT, next.heightDp)
            .putInt(KEY_X, next.overlayX)
            .putInt(KEY_Y, next.overlayY)
            .putBoolean(KEY_MINIMIZED, next.minimized)
            .putBoolean(KEY_EDGE_HIDDEN, next.edgeHidden)
            .putString(KEY_LAST_ACTION, next.lastAction)
            .putString(KEY_LAST_DETAIL, next.lastDetail)
            .putInt(KEY_DISPLAY_ID, next.displayId)
            .putBoolean(KEY_STOP_REQUESTED, next.stopRequested)
            .apply()
    }

    private fun loadFromPrefs() = VirtualScreenSettings(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        shizukuChannel = prefs.getBoolean(KEY_SHIZUKU_CHANNEL, true),
        rootChannel = prefs.getBoolean(KEY_ROOT_CHANNEL, false),
        widthDp = prefs.getInt(KEY_WIDTH, DEFAULT_WIDTH_DP).coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP),
        heightDp = prefs.getInt(KEY_HEIGHT, DEFAULT_HEIGHT_DP).coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP),
        overlayX = prefs.getInt(KEY_X, -1),
        overlayY = prefs.getInt(KEY_Y, -1),
        minimized = prefs.getBoolean(KEY_MINIMIZED, false),
        edgeHidden = prefs.getBoolean(KEY_EDGE_HIDDEN, false),
        lastAction = prefs.getString(KEY_LAST_ACTION, "").orEmpty(),
        lastDetail = prefs.getString(KEY_LAST_DETAIL, "").orEmpty(),
        displayId = prefs.getInt(KEY_DISPLAY_ID, -1),
        stopRequested = prefs.getBoolean(KEY_STOP_REQUESTED, false)
    )

    companion object {
        const val DEFAULT_WIDTH_DP = 360
        const val DEFAULT_HEIGHT_DP = 640
        const val MIN_WIDTH_DP = 220
        const val MAX_WIDTH_DP = 520
        const val MIN_HEIGHT_DP = 300
        const val MAX_HEIGHT_DP = 900

        private const val KEY_ENABLED = "enabled"
        private const val KEY_SHIZUKU_CHANNEL = "shizuku_channel"
        private const val KEY_ROOT_CHANNEL = "root_channel"
        private const val KEY_WIDTH = "width_dp"
        private const val KEY_HEIGHT = "height_dp"
        private const val KEY_X = "overlay_x"
        private const val KEY_Y = "overlay_y"
        private const val KEY_MINIMIZED = "minimized"
        private const val KEY_EDGE_HIDDEN = "edge_hidden"
        private const val KEY_LAST_ACTION = "last_action"
        private const val KEY_LAST_DETAIL = "last_detail"
        private const val KEY_DISPLAY_ID = "display_id"
        private const val KEY_STOP_REQUESTED = "stop_requested"
    }
}
