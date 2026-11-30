package com.aicode.feature.vscreen.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.root.domain.RootDeviceStatus
import com.aicode.feature.root.domain.RootShell
import com.aicode.feature.vscreen.domain.VScreenChannel
import com.aicode.feature.vscreen.domain.VScreenSettings
import com.aicode.feature.vscreen.domain.VScreenSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 虚拟屏设置页状态：复用现有 Shizuku 与 Root 探测，不重复实现特权授权。 */
@HiltViewModel
class VScreenViewModel @Inject constructor(
    private val settingsRepository: VScreenSettingsRepository,
    private val shizukuManager: ShizukuManager
) : ViewModel() {

    private val _rootStatus = MutableStateFlow<RootDeviceStatus?>(RootShell.lastKnownStatus())
    val rootStatus: StateFlow<RootDeviceStatus?> = _rootStatus.asStateFlow()

    private val _rootDetecting = MutableStateFlow(false)
    val rootDetecting: StateFlow<Boolean> = _rootDetecting.asStateFlow()

    val uiState: StateFlow<SettingsState> = combine(
        settingsRepository.settings,
        shizukuManager.state,
        _rootStatus,
        _rootDetecting
    ) { settings, shizukuState, rootStatus, rootDetecting ->
        SettingsState(settings, shizukuState, rootStatus, rootDetecting)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = SettingsState(
            settings = settingsRepository.current(),
            shizukuState = shizukuManager.state.value,
            rootStatus = _rootStatus.value,
            rootDetecting = _rootDetecting.value
        )
    )

    init {
        detectRoot(force = false)
    }

    fun setEnabled(enabled: Boolean) {
        settingsRepository.update { it.copy(enabled = enabled) }
        if (enabled) detectRoot(force = true)
    }

    fun setChannel(channel: VScreenChannel) {
        settingsRepository.update { it.copy(channel = channel) }
        if (channel == VScreenChannel.ROOT) detectRoot(force = true)
    }

    fun detectRoot(force: Boolean = true) {
        viewModelScope.launch {
            _rootDetecting.value = true
            _rootStatus.value = RootShell.detect(force = force)
            _rootDetecting.value = false
        }
    }

    fun refreshShizuku() = shizukuManager.refreshState()

    fun requestShizukuPermission() = shizukuManager.requestPermission()

    fun openShizukuApp() = shizukuManager.openShizukuApp()

    data class SettingsState(
        val settings: VScreenSettings,
        val shizukuState: ShizukuState,
        val rootStatus: RootDeviceStatus?,
        val rootDetecting: Boolean
    )
}
