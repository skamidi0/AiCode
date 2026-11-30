package com.aicode.feature.virtualscreen.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.root.domain.RootSettingsRepository
import com.aicode.feature.root.domain.RootShell
import com.aicode.feature.virtualscreen.domain.VirtualScreenController
import com.aicode.feature.virtualscreen.domain.VirtualScreenSettings
import com.aicode.feature.virtualscreen.domain.VirtualScreenSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 虚拟屏设置页状态与操作。 */
@HiltViewModel
class VirtualScreenViewModel @Inject constructor(
    private val controller: VirtualScreenController,
    private val settingsRepository: VirtualScreenSettingsRepository,
    private val shizukuManager: ShizukuManager,
    private val rootSettingsRepository: RootSettingsRepository
) : ViewModel() {

    val settings: StateFlow<VirtualScreenSettings> = settingsRepository.settings

    private val _shizukuState = MutableStateFlow(shizukuManager.state.value)
    val shizukuState: StateFlow<ShizukuState> = _shizukuState.asStateFlow()

    private val _rootReady = MutableStateFlow(false)
    val rootReady: StateFlow<Boolean> = _rootReady.asStateFlow()

    init {
        viewModelScope.launch {
            RootShell.detect().let { status ->
                _rootReady.value = status.ready
                rootSettingsRepository.update { it.copy(suReady = status.ready) }
            }
        }
    }

    fun setEnabled(enabled: Boolean) = controller.setEnabled(enabled)

    fun setShizukuChannel(enabled: Boolean) = controller.setShizukuChannel(enabled)

    fun setRootChannel(enabled: Boolean) = controller.setRootChannel(enabled)

    fun setSize(widthDp: Int, heightDp: Int) = controller.setSize(widthDp, heightDp)

    fun showOverlay() = controller.showOverlay()

    fun hideOverlay() = controller.hideOverlay()

    fun refreshShizuku() {
        _shizukuState.value = shizukuManager.state.value
    }
}
