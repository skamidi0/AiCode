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
import com.aicode.feature.reverse.ReverseReleaseInfo
import com.aicode.feature.reverse.ReverseToolsInstaller
import com.aicode.feature.unpack.UnpackToolCatalog
import com.aicode.feature.unpack.UnpackToolUpdater
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import javax.inject.Inject

data class UnpackToolsState(
    val config: ReverseDownloadConfig = ReverseDownloadConfig(),
    val latest: ReverseReleaseInfo? = null,
    val installedVersion: String = UnpackToolCatalog.EBPF_VERSION,
    val checking: Boolean = false,
    val testingMirrors: Boolean = false,
    val error: String? = null,
    val lastCheckMs: Long = 0L
)

@HiltViewModel
class UnpackToolsViewModel @Inject constructor(
    private val updater: UnpackToolUpdater,
    private val downloadSettings: ReverseDownloadSettingsRepository,
    private val mirrorTester: ReverseToolsInstaller
) : ViewModel() {
    var state by mutableStateOf(
        UnpackToolsState(
            config = downloadSettings.load(),
            installedVersion = updater.currentVersion()
        )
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

    fun setFilter(filter: MirrorFilter) = updateConfig { it.copy(filter = filter) }

    fun setFallbackToOfficial(enabled: Boolean) =
        updateConfig { it.copy(fallbackToOfficial = enabled) }

    fun selectMirror(id: String) = updateConfig { it.copy(selectedMirrorId = id) }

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
                val tested = mirrorTester.testMirrors(listOf(source)) { }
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
            val tested = mirrorTester.testMirrors(state.config.mirrors, onLog)
            val updated = downloadSettings.update { old -> old.copy(mirrors = tested) }
            state = state.copy(config = updated, testingMirrors = false)
            tested.forEach { onLog("${it.name}：${it.speedLabel}") }
        }
    }

    fun checkUpdates(force: Boolean = true) {
        if (state.checking) return
        val now = System.currentTimeMillis()
        if (!force && state.lastCheckMs > 0 && now - state.lastCheckMs < 10 * 60 * 1000L) return
        viewModelScope.launch {
            state = state.copy(checking = true, error = null)
            val result = runCatching { updater.check() }
            state = state.copy(
                latest = result.getOrNull(),
                installedVersion = updater.currentVersion(),
                checking = false,
                error = result.exceptionOrNull()?.message,
                lastCheckMs = System.currentTimeMillis()
            )
        }
    }

    fun update(onLog: (String) -> Unit, onDone: (Boolean) -> Unit) {
        val release = state.latest ?: return
        viewModelScope.launch {
            val ok = updater.update(release, onLog)
            state = state.copy(installedVersion = updater.currentVersion(), error = if (ok) null else "更新失败")
            onDone(ok)
            if (ok) checkUpdates(force = true)
        }
    }

    private fun updateConfig(transform: (ReverseDownloadConfig) -> ReverseDownloadConfig) {
        val next = downloadSettings.update(transform)
        state = state.copy(config = next)
    }
}
