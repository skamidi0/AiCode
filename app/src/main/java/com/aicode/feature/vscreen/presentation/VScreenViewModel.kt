package com.aicode.feature.vscreen.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.vscreen.data.VScreenSettings
import com.aicode.feature.vscreen.data.VScreenSettingsRepository
import com.aicode.feature.vscreen.domain.VScreenBackendPreference
import com.aicode.feature.vscreen.domain.VScreenOverlayAppearance
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class VScreenViewModel @Inject constructor(
    private val repository: VScreenSettingsRepository
) : ViewModel() {
    val settings: StateFlow<VScreenSettings> = repository.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, VScreenSettings())

    fun setEnabled(enabled: Boolean) {
        viewModelScope.launch { repository.setEnabled(enabled) }
    }

    fun setBackend(backend: VScreenBackendPreference) {
        viewModelScope.launch { repository.setBackend(backend) }
    }

    fun updateOverlay(appearance: VScreenOverlayAppearance) {
        viewModelScope.launch { repository.setOverlayAppearance(appearance) }
    }

    fun addAllowPackage(packageName: String) {
        viewModelScope.launch { repository.addAllowPackage(packageName) }
    }

    fun removeAllowPackage(packageName: String) {
        viewModelScope.launch { repository.removeAllowPackage(packageName) }
    }

    fun addDenyPackage(packageName: String) {
        viewModelScope.launch { repository.addDenyPackage(packageName) }
    }

    fun removeDenyPackage(packageName: String) {
        viewModelScope.launch { repository.removeDenyPackage(packageName) }
    }
}
