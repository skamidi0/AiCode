package com.aicode.feature.unpack

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

data class RuntimeTraceSettings(
    val binderTraceEnabled: Boolean = false,
    val networkRecorderEnabled: Boolean = false,
    val dexModelEnabled: Boolean = false
)

/** 运行时观察开关持久化；开关只允许 AI 调用，真正执行前仍需重新检测 Root。 */
@Singleton
class RuntimeTraceSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val prefs = context.getSharedPreferences("runtime_trace_prefs", Context.MODE_PRIVATE)

    @Volatile
    private var snapshot = load()

    fun current(): RuntimeTraceSettings = snapshot

    fun update(transform: (RuntimeTraceSettings) -> RuntimeTraceSettings) {
        val next = transform(snapshot)
        snapshot = next
        prefs.edit()
            .putBoolean(KEY_BINDER, next.binderTraceEnabled)
            .putBoolean(KEY_NETWORK, next.networkRecorderEnabled)
            .putBoolean(KEY_DEX_MODEL, next.dexModelEnabled)
            .apply()
    }

    private fun load() = RuntimeTraceSettings(
        binderTraceEnabled = prefs.getBoolean(KEY_BINDER, false),
        networkRecorderEnabled = prefs.getBoolean(KEY_NETWORK, false),
        dexModelEnabled = prefs.getBoolean(KEY_DEX_MODEL, false)
    )

    private companion object {
        const val KEY_BINDER = "binder_trace_enabled"
        const val KEY_NETWORK = "network_recorder_enabled"
        const val KEY_DEX_MODEL = "dex_model_enabled"
    }
}
