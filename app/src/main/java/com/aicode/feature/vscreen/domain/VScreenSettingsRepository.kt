package com.aicode.feature.vscreen.domain

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** 虚拟屏设置持久化；只保存开关与通道，特权可用性由 ViewModel 实时探测。 */
@Singleton
class VScreenSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val prefs = context.getSharedPreferences("vscreen_settings", Context.MODE_PRIVATE)

    @Volatile
    private var snapshot = load()
    private val _settings = MutableStateFlow(snapshot)
    val settings: StateFlow<VScreenSettings> = _settings.asStateFlow()

    fun current(): VScreenSettings = snapshot

    fun update(transform: (VScreenSettings) -> VScreenSettings) {
        val next = transform(snapshot)
        snapshot = next
        _settings.value = next
        prefs.edit()
            .putBoolean(KEY_ENABLED, next.enabled)
            .putString(KEY_CHANNEL, next.channel.name)
            .apply()
    }

    private fun load(): VScreenSettings {
        val channel = prefs.getString(KEY_CHANNEL, VScreenChannel.SHIZUKU.name)
            ?.let { runCatching { VScreenChannel.valueOf(it) }.getOrNull() }
            ?: VScreenChannel.SHIZUKU
        return VScreenSettings(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            channel = channel
        )
    }

    private companion object {
        const val KEY_ENABLED = "enabled"
        const val KEY_CHANNEL = "channel"
    }
}
