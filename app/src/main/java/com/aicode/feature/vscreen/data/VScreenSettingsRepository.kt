package com.aicode.feature.vscreen.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aicode.core.datastore.preferencesCorruptionHandler
import com.aicode.feature.vscreen.domain.VScreenBackendPreference
import com.aicode.feature.vscreen.domain.VScreenOverlayAppearance
import com.aicode.feature.vscreen.domain.VScreenProtectedPackages
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private val Context.vscreenDataStore by preferencesDataStore(
    name = "vscreen_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/** 虚拟屏功能的本地偏好：开关、后端选择、悬浮窗外观、应用黑白名单。 */
data class VScreenSettings(
    val enabled: Boolean = false,
    val backend: VScreenBackendPreference = VScreenBackendPreference.AUTO,
    val overlay: VScreenOverlayAppearance = VScreenOverlayAppearance(),
    val allowPackages: Set<String> = emptySet(),
    val denyPackages: Set<String> = emptySet()
)

@Singleton
class VScreenSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var snapshot: VScreenSettings = VScreenSettings()
        private set

    val settingsFlow: Flow<VScreenSettings> = context.vscreenDataStore.data.map { prefs ->
        val appearance = VScreenOverlayAppearance(
            widthDp = (prefs[PREVIEW_WIDTH_DP] ?: VScreenOverlayAppearance.DEFAULT_PREVIEW_WIDTH_DP)
                .coerceIn(VScreenOverlayAppearance.MIN_PREVIEW_WIDTH_DP, VScreenOverlayAppearance.MAX_PREVIEW_WIDTH_DP),
            heightDp = (prefs[PREVIEW_HEIGHT_DP] ?: VScreenOverlayAppearance.DEFAULT_PREVIEW_HEIGHT_DP)
                .coerceIn(VScreenOverlayAppearance.MIN_PREVIEW_HEIGHT_DP, VScreenOverlayAppearance.MAX_PREVIEW_HEIGHT_DP),
            opacity = (prefs[PREVIEW_OPACITY] ?: VScreenOverlayAppearance.DEFAULT_OPACITY)
                .coerceIn(VScreenOverlayAppearance.MIN_OPACITY, VScreenOverlayAppearance.MAX_OPACITY),
            autoCollapse = prefs[AUTO_COLLAPSE] ?: true,
            backgroundOnly = prefs[BACKGROUND_ONLY] ?: false,
            overlayX = prefs[OVERLAY_X] ?: -1,
            overlayY = prefs[OVERLAY_Y] ?: -1
        )
        VScreenSettings(
            enabled = prefs[ENABLED] ?: false,
            backend = VScreenBackendPreference.fromName(prefs[BACKEND]),
            overlay = appearance,
            allowPackages = prefs[ALLOW_PACKAGES] ?: emptySet(),
            denyPackages = prefs[DENY_PACKAGES] ?: emptySet()
        )
    }

    init {
        scope.launch {
            settingsFlow.collect { snapshot = it }
        }
    }

    suspend fun current(): VScreenSettings = settingsFlow.first()

    suspend fun setEnabled(enabled: Boolean) {
        context.vscreenDataStore.edit { it[ENABLED] = enabled }
    }

    suspend fun setBackend(backend: VScreenBackendPreference) {
        context.vscreenDataStore.edit { it[BACKEND] = backend.name }
    }

    suspend fun setOverlayAppearance(appearance: VScreenOverlayAppearance) {
        context.vscreenDataStore.edit { prefs ->
            prefs[PREVIEW_WIDTH_DP] = appearance.widthDp.coerceIn(
                VScreenOverlayAppearance.MIN_PREVIEW_WIDTH_DP,
                VScreenOverlayAppearance.MAX_PREVIEW_WIDTH_DP
            )
            prefs[PREVIEW_HEIGHT_DP] = appearance.heightDp.coerceIn(
                VScreenOverlayAppearance.MIN_PREVIEW_HEIGHT_DP,
                VScreenOverlayAppearance.MAX_PREVIEW_HEIGHT_DP
            )
            prefs[PREVIEW_OPACITY] = appearance.opacity.coerceIn(
                VScreenOverlayAppearance.MIN_OPACITY,
                VScreenOverlayAppearance.MAX_OPACITY
            )
            prefs[AUTO_COLLAPSE] = appearance.autoCollapse
            prefs[BACKGROUND_ONLY] = appearance.backgroundOnly
            prefs[OVERLAY_X] = appearance.overlayX
            prefs[OVERLAY_Y] = appearance.overlayY
        }
    }

    suspend fun addAllowPackage(packageName: String) {
        val pkg = normalizePackage(packageName) ?: return
        context.vscreenDataStore.edit { prefs ->
            prefs[ALLOW_PACKAGES] = (prefs[ALLOW_PACKAGES].orEmpty() + pkg).toSet()
            prefs[DENY_PACKAGES] = prefs[DENY_PACKAGES].orEmpty() - pkg
        }
    }

    suspend fun removeAllowPackage(packageName: String) {
        val pkg = normalizePackage(packageName) ?: return
        context.vscreenDataStore.edit { prefs ->
            prefs[ALLOW_PACKAGES] = prefs[ALLOW_PACKAGES].orEmpty() - pkg
        }
    }

    suspend fun addDenyPackage(packageName: String) {
        val pkg = normalizePackage(packageName) ?: return
        context.vscreenDataStore.edit { prefs ->
            prefs[DENY_PACKAGES] = (prefs[DENY_PACKAGES].orEmpty() + pkg).toSet()
            prefs[ALLOW_PACKAGES] = prefs[ALLOW_PACKAGES].orEmpty() - pkg
        }
    }

    suspend fun removeDenyPackage(packageName: String) {
        val pkg = normalizePackage(packageName) ?: return
        context.vscreenDataStore.edit { prefs ->
            prefs[DENY_PACKAGES] = prefs[DENY_PACKAGES].orEmpty() - pkg
        }
    }

    /** 受保护包不允许被禁止操作名单覆盖。 */
    fun isPackageDenied(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return true
        if (VScreenProtectedPackages.isProtected(packageName)) return true
        val pkg = packageName.lowercase()
        if (pkg in snapshot.allowPackages) return false
        return pkg in snapshot.denyPackages
    }

    /** 受保护包不能加入白名单；白名单只能覆盖用户自定义禁止项。 */
    fun canAllowPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return !VScreenProtectedPackages.isProtected(packageName)
    }

    private fun normalizePackage(packageName: String): String? {
        val pkg = packageName.trim().lowercase()
        if (pkg.isBlank() || !PACKAGE_NAME_REGEX.matches(pkg)) return null
        return pkg
    }

    private companion object {
        val ENABLED = booleanPreferencesKey("vscreen_enabled")
        val BACKEND = stringPreferencesKey("vscreen_backend")
        val PREVIEW_WIDTH_DP = intPreferencesKey("vscreen_preview_width_dp")
        val PREVIEW_HEIGHT_DP = intPreferencesKey("vscreen_preview_height_dp")
        val PREVIEW_OPACITY = floatPreferencesKey("vscreen_preview_opacity")
        val AUTO_COLLAPSE = booleanPreferencesKey("vscreen_auto_collapse")
        val BACKGROUND_ONLY = booleanPreferencesKey("vscreen_background_only")
        val OVERLAY_X = intPreferencesKey("vscreen_overlay_x")
        val OVERLAY_Y = intPreferencesKey("vscreen_overlay_y")
        val ALLOW_PACKAGES = stringSetPreferencesKey("vscreen_allow_packages")
        val DENY_PACKAGES = stringSetPreferencesKey("vscreen_deny_packages")

        val PACKAGE_NAME_REGEX = Regex("[a-zA-Z0-9._]+")
    }
}
