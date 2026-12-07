package com.aicode.feature.browser.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aicode.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

private val Context.browserFloatingWindowDataStore by preferencesDataStore(
    name = "browser_floating_window",
    corruptionHandler = preferencesCorruptionHandler
)

/** 浏览器悬浮窗最后一次位置与尺寸，单位为 dp。 */
data class BrowserFloatingWindowGeometry(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float
) {
    companion object {
        val Default = BrowserFloatingWindowGeometry(
            x = 16f,
            y = 80f,
            width = 320f,
            height = 460f
        )
    }
}

/** 持久化浏览器悬浮窗几何状态；图标位置与窗口尺寸重启后恢复。 */
@Singleton
class BrowserFloatingWindowRepository @Inject constructor(
    @ApplicationContext private val context: Context
) {
    suspend fun get(): BrowserFloatingWindowGeometry {
        val prefs = context.browserFloatingWindowDataStore.data.first()
        return BrowserFloatingWindowGeometry(
            x = prefs[KEY_X] ?: BrowserFloatingWindowGeometry.Default.x,
            y = prefs[KEY_Y] ?: BrowserFloatingWindowGeometry.Default.y,
            width = prefs[KEY_WIDTH] ?: BrowserFloatingWindowGeometry.Default.width,
            height = prefs[KEY_HEIGHT] ?: BrowserFloatingWindowGeometry.Default.height
        )
    }

    suspend fun save(geometry: BrowserFloatingWindowGeometry) {
        context.browserFloatingWindowDataStore.edit { prefs ->
            prefs[KEY_X] = geometry.x
            prefs[KEY_Y] = geometry.y
            prefs[KEY_WIDTH] = geometry.width
            prefs[KEY_HEIGHT] = geometry.height
        }
    }

    private companion object {
        val KEY_X = floatPreferencesKey("x")
        val KEY_Y = floatPreferencesKey("y")
        val KEY_WIDTH = floatPreferencesKey("width")
        val KEY_HEIGHT = floatPreferencesKey("height")
    }
}
