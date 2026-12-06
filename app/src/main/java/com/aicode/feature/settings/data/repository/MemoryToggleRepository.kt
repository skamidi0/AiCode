package com.aicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.aicode.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private val Context.memoryToggleDataStore by preferencesDataStore(
    name = "memory_toggle",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 记忆能力开关：只控制设置页入口、`memory` 工具和提示词中的记忆索引，不删除磁盘上已有记忆。
 * 关闭后重新开启，之前保存的全局/项目记忆仍保留在原目录。
 */
@Singleton
class MemoryToggleRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _enabled = MutableStateFlow(true)
    val enabledFlow: StateFlow<Boolean> = _enabled.asStateFlow()

    init {
        scope.launch {
            context.memoryToggleDataStore.data
                .map { it[ENABLED_KEY] ?: true }
                .collect { _enabled.value = it }
        }
    }

    /** 提示词 Source 是非挂起读取路径，需要同步拿到当前缓存的开关值。 */
    val currentEnabled: Boolean get() = _enabled.value

    suspend fun isEnabled(): Boolean = enabledFlow.first()

    suspend fun setEnabled(enabled: Boolean) {
        _enabled.value = enabled
        context.memoryToggleDataStore.edit { it[ENABLED_KEY] = enabled }
    }

    private companion object {
        val ENABLED_KEY = booleanPreferencesKey("enabled")
    }
}
