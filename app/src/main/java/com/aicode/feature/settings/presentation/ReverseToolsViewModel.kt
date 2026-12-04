package com.aicode.feature.settings.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.reverse.MirrorChannel
import com.aicode.feature.reverse.MirrorFilter
import com.aicode.feature.reverse.ReverseDownloadConfig
import com.aicode.feature.reverse.ReverseDownloadMode
import com.aicode.feature.reverse.ReverseDownloadSettingsRepository
import com.aicode.feature.reverse.ReverseReleaseChecker
import com.aicode.feature.reverse.ReverseReleaseInfo
import com.aicode.feature.reverse.ReverseToolsInstaller
import com.aicode.feature.reverse.ReverseUpdateResult
import com.aicode.feature.unpack.RuntimeTraceSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ReverseSettingsState(
    val config: ReverseDownloadConfig = ReverseDownloadConfig(),
    val updates: Map<String, ReverseReleaseInfo> = emptyMap(),
    val updateErrors: List<String> = emptyList(),
    val checkingUpdates: Boolean = false,
    val testingMirrors: Boolean = false,
    val lastCheckMs: Long = 0L,
    val binderTraceEnabled: Boolean = false,
    val networkRecorderEnabled: Boolean = false,
    val dexModelEnabled: Boolean = false
)

@HiltViewModel
class ReverseToolsViewModel @Inject constructor(
    val installer: ReverseToolsInstaller,
    private val downloadSettings: ReverseDownloadSettingsRepository,
    private val releaseChecker: ReverseReleaseChecker,
    private val runtimeSettings: RuntimeTraceSettingsRepository
) : ViewModel() {
    var state by mutableStateOf(
        runtimeSettings.current().let { current ->
            ReverseSettingsState(
                config = downloadSettings.load(),
                binderTraceEnabled = current.binderTraceEnabled,
                networkRecorderEnabled = current.networkRecorderEnabled,
                dexModelEnabled = current.dexModelEnabled
            )
        }
    )
        private set

    init {
        checkUpdates(force = false)
    }

    fun setMode(mode: ReverseDownloadMode) {
        updateConfig { old ->
            val selected = old.activeMirror()?.id ?: old.selectedMirrorId
            old.copy(mode = mode, selectedMirrorId = selected)
        }
    }

    fun setFilter(filter: MirrorFilter) {
        updateConfig { it.copy(filter = filter) }
    }

    fun setFallbackToOfficial(enabled: Boolean) {
        updateConfig { it.copy(fallbackToOfficial = enabled) }
    }

    fun selectMirror(id: String) {
        updateConfig { it.copy(selectedMirrorId = id) }
    }

    fun setMirrorEnabled(id: String, enabled: Boolean) {
        updateConfig { old ->
            val next = old.mirrors.map { if (it.id == id) it.copy(enabled = enabled) else it }
            old.copy(
                mirrors = next,
                selectedMirrorId = old.selectedMirrorId?.takeIf { selected ->
                    next.any { it.id == selected && it.enabled }
                } ?: next.firstOrNull { it.enabled }?.id
            )
        }
    }

    fun addMirror(name: String, template: String, channel: MirrorChannel): String? {
        val nameTrimmed = name.trim()
        val templateTrimmed = template.trim()
        if (nameTrimmed.isBlank()) return "镜像名称不能为空"
        if (!templateTrimmed.startsWith("http://") && !templateTrimmed.startsWith("https://")) {
            return "镜像地址必须以 http:// 或 https:// 开头"
        }
        val mirror = ReverseDownloadConfig.newMirror(nameTrimmed, templateTrimmed, channel)
        updateConfig { old ->
            old.copy(
                mirrors = old.mirrors + mirror,
                selectedMirrorId = old.selectedMirrorId ?: mirror.id
            )
        }
        return null
    }

    fun deleteMirror(id: String) {
        updateConfig { old ->
            val next = old.mirrors.filterNot { it.id == id }
            old.copy(
                mirrors = next,
                selectedMirrorId = old.selectedMirrorId?.takeIf { sel -> next.any { it.id == sel } }
                    ?: next.firstOrNull()?.id
            )
        }
    }

    fun testMirror(id: String, onLog: (String) -> Unit) {
        if (state.testingMirrors) return
        viewModelScope.launch {
            state = state.copy(testingMirrors = true)
            val source = state.config.mirrors.firstOrNull { it.id == id }
            if (source != null) {
                onLog("测速：${source.name}…")
                val tested = installer.testMirrors(listOf(source)) { }
                val updated = downloadSettings.update { old ->
                    old.copy(mirrors = old.mirrors.map { if (it.id == id) tested.first() else it })
                }
                state = state.copy(config = updated, testingMirrors = false)
                onLog("${source.name}：${tested.first().speedLabel}")
            } else {
                state = state.copy(testingMirrors = false)
            }
        }
    }

    fun testAllMirrors(onLog: (String) -> Unit) {
        if (state.testingMirrors) return
        viewModelScope.launch {
            state = state.copy(testingMirrors = true)
            val tested = installer.testMirrors(state.config.mirrors, onLog)
            val updated = downloadSettings.update { old -> old.copy(mirrors = tested) }
            state = state.copy(config = updated, testingMirrors = false)
            tested.forEach { onLog("${it.name}：${it.speedLabel}") }
        }
    }

    fun setBinderTraceEnabled(enabled: Boolean) {
        runtimeSettings.update { it.copy(binderTraceEnabled = enabled) }
        state = state.copy(binderTraceEnabled = enabled)
    }

    fun setNetworkRecorderEnabled(enabled: Boolean) {
        runtimeSettings.update { it.copy(networkRecorderEnabled = enabled) }
        state = state.copy(networkRecorderEnabled = enabled)
    }

    fun setDexModelEnabled(enabled: Boolean) {
        runtimeSettings.update { it.copy(dexModelEnabled = enabled) }
        state = state.copy(dexModelEnabled = enabled)
    }

    fun checkUpdates(force: Boolean = true) {
        if (state.checkingUpdates) return
        val now = System.currentTimeMillis()
        if (!force && state.lastCheckMs > 0 && now - state.lastCheckMs < 10 * 60 * 1000L) return
        viewModelScope.launch {
            state = state.copy(checkingUpdates = true)
            val result: ReverseUpdateResult = releaseChecker.checkAll()
            state = state.copy(
                updates = result.releases.associateBy { it.toolId },
                updateErrors = result.errors,
                checkingUpdates = false,
                lastCheckMs = System.currentTimeMillis()
            )
        }
    }

    private fun updateConfig(transform: (ReverseDownloadConfig) -> ReverseDownloadConfig) {
        val next = downloadSettings.update(transform)
        state = state.copy(config = next)
    }
}
