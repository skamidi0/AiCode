package com.aicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.root.domain.RootDeviceStatus
import com.aicode.feature.root.domain.RootSettings
import com.aicode.feature.root.domain.RootSettingsRepository
import com.aicode.feature.root.domain.RootShell
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 设置页「Root 权限」分区的状态与操作。 */
@HiltViewModel
class RootViewModel @Inject constructor(
    private val settingsRepository: RootSettingsRepository
) : ViewModel() {

    val settings: StateFlow<RootSettings> = settingsRepository.settings

    private val _status = MutableStateFlow<RootDeviceStatus?>(RootShell.lastKnownStatus())
    val status: StateFlow<RootDeviceStatus?> = _status.asStateFlow()

    private val _detecting = MutableStateFlow(false)
    val detecting: StateFlow<Boolean> = _detecting.asStateFlow()

    init {
        detect(force = false)
    }

    /** 重新探测设备 su / uid 0；首次进页或点「重新检测」时调用。 */
    fun detect(force: Boolean = true) {
        viewModelScope.launch {
            _detecting.value = true
            val result = RootShell.detect(force = force)
            _status.value = result
            _detecting.value = false
            settingsRepository.update { it.copy(suReady = result.ready) }

            // 探测失败时自动收回总开关：避免用户以为已开启、实际上 AI 拿不到 uid 0。
            if (!result.ready && settingsRepository.current().enabled) {
                settingsRepository.update { it.copy(enabled = false) }
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        settingsRepository.update { it.copy(enabled = enabled) }
        if (enabled) detect(force = true)
    }

    fun setAllowOtherAppData(allow: Boolean) {
        settingsRepository.update { it.copy(allowOtherAppData = allow) }
    }

    fun setSkipConfirm(skip: Boolean) {
        settingsRepository.update { it.copy(skipConfirm = skip) }
    }
}
