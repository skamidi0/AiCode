package com.aicode.feature.phonecontrol.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aicode.core.datastore.preferencesCorruptionHandler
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

private val Context.phoneControlDataStore by preferencesDataStore(
    name = "phone_control_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * Agent 悬浮窗与手机控制设置。
 *
 * [overlayEnabled] 只控制进度/审批悬浮球；[phoneControlEnabled] 才允许注册无障碍手机控制工具。
 * 两者分开，避免用户只想看进度时模型获得点击、滑动、输入能力。
 */
data class PhoneControlSettings(
    val overlayEnabled: Boolean = false,
    val phoneControlEnabled: Boolean = false,
    val ballSizeDp: Int = DEFAULT_BALL_SIZE_DP,
    val opacity: Float = DEFAULT_OPACITY,
    val autoCollapse: Boolean = true,
    val backgroundOnly: Boolean = false
) {
    companion object {
        const val MIN_BALL_SIZE_DP = 40
        const val MAX_BALL_SIZE_DP = 72
        const val DEFAULT_BALL_SIZE_DP = 52
        const val MIN_OPACITY = 0.35f
        const val MAX_OPACITY = 1.0f
        const val DEFAULT_OPACITY = 0.85f

        /** 默认禁止读取和操作的支付、银行、券商应用。 */
        val DEFAULT_DENY_PACKAGES: Set<String> = setOf(
            "com.eg.android.AlipayGphone", "com.unionpay", "com.chinatelecom.bestpayclient",
            "com.jd.jrapp", "cn.gov.pbc.dcep", "com.paypal.android.p2pmobile",
            "com.mybank.android.phone", "com.webank.wemoney",
            "com.icbc", "com.chinamworld.main", "com.android.bankabc", "com.chinamworld.bocmbci",
            "com.bankcomm.Bankcomm", "cmb.pb", "com.cmbchina.ccd.pluto.cmbActivity",
            "com.yitong.mbank.psbc", "cn.com.spdb.mobilebank.per", "com.cmbc.newmbank",
            "com.ecitic.bank.mobile", "com.cebbank.mobile.cemb", "com.pingan.paces.ccms",
            "com.cgbchina.xpt", "com.bankofbeijing.mobilebanking",
            "com.hexin.plat.android", "com.eastmoney.android.berlin", "com.lphtsccft",
            "com.xueqiu.android", "cn.futu.trader", "com.tigerbrokers.stock"
        )
    }
}

@Singleton
class PhoneControlSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 供同步读取的当前快照；工具 [isAvailable] 不能挂起。 */
    @Volatile
    var snapshot: PhoneControlSettings = PhoneControlSettings()
        private set

    val settingsFlow: Flow<PhoneControlSettings> = context.phoneControlDataStore.data.map { prefs ->
        PhoneControlSettings(
            overlayEnabled = prefs[OVERLAY_ENABLED] ?: false,
            phoneControlEnabled = prefs[PHONE_CONTROL_ENABLED] ?: false,
            ballSizeDp = (prefs[BALL_SIZE_DP] ?: PhoneControlSettings.DEFAULT_BALL_SIZE_DP)
                .coerceIn(PhoneControlSettings.MIN_BALL_SIZE_DP, PhoneControlSettings.MAX_BALL_SIZE_DP),
            opacity = (prefs[OPACITY] ?: PhoneControlSettings.DEFAULT_OPACITY)
                .coerceIn(PhoneControlSettings.MIN_OPACITY, PhoneControlSettings.MAX_OPACITY),
            autoCollapse = prefs[AUTO_COLLAPSE] ?: true,
            backgroundOnly = prefs[BACKGROUND_ONLY] ?: false
        )
    }

    init {
        scope.launch {
            settingsFlow.collect { snapshot = it }
        }
    }

    suspend fun current(): PhoneControlSettings = settingsFlow.first()

    suspend fun setOverlayEnabled(enabled: Boolean) {
        context.phoneControlDataStore.edit { it[OVERLAY_ENABLED] = enabled }
    }

    suspend fun setPhoneControlEnabled(enabled: Boolean) {
        context.phoneControlDataStore.edit { it[PHONE_CONTROL_ENABLED] = enabled }
    }

    suspend fun setBallSizeDp(sizeDp: Int) {
        context.phoneControlDataStore.edit {
            it[BALL_SIZE_DP] = sizeDp.coerceIn(
                PhoneControlSettings.MIN_BALL_SIZE_DP,
                PhoneControlSettings.MAX_BALL_SIZE_DP
            )
        }
    }

    suspend fun setOpacity(opacity: Float) {
        context.phoneControlDataStore.edit {
            it[OPACITY] = opacity.coerceIn(PhoneControlSettings.MIN_OPACITY, PhoneControlSettings.MAX_OPACITY)
        }
    }

    suspend fun setAutoCollapse(enabled: Boolean) {
        context.phoneControlDataStore.edit { it[AUTO_COLLAPSE] = enabled }
    }

    suspend fun setBackgroundOnly(enabled: Boolean) {
        context.phoneControlDataStore.edit { it[BACKGROUND_ONLY] = enabled }
    }

    private companion object {
        val OVERLAY_ENABLED = booleanPreferencesKey("agent_overlay_enabled")
        val PHONE_CONTROL_ENABLED = booleanPreferencesKey("phone_control_enabled")
        val BALL_SIZE_DP = intPreferencesKey("phone_ball_size_dp")
        val OPACITY = floatPreferencesKey("phone_overlay_opacity")
        val AUTO_COLLAPSE = booleanPreferencesKey("phone_overlay_auto_collapse")
        val BACKGROUND_ONLY = booleanPreferencesKey("phone_overlay_background_only")
    }
}
