package com.aicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.aicode.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.memoryToggleDataStore by preferencesDataStore(
    name = "memory_toggle",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 记忆能力开关：只控制设置页入口和 `memory` 工具是否可读写，不删除磁盘上已有记忆。
 * 关闭后重新开启，之前保存的全局/项目记忆仍保留在原目录。
 */
@Singleton
class MemoryToggleRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    val enabledFlow: Flow<Boolean> =
        context.memoryToggleDataStore.data.map { it[ENABLED_KEY] ?: true }

    suspend fun isEnabled(): Boolean = enabledFlow.first()

    suspend fun setEnabled(enabled: Boolean) {
        context.memoryToggleDataStore.edit { it[ENABLED_KEY] = enabled }
    }

    private companion object {
        val ENABLED_KEY = booleanPreferencesKey("enabled")
    }
}
