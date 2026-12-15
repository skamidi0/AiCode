package com.aicode.feature.virtualdisplay.domain

import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.root.domain.RootShell
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 虚拟屏特权后端状态：RootShell（uid 0）、Shizuku（shell uid 2000）与 LSPosed 模块可用性探测。
 *
 * 本类只做状态判定和命令桥接前置检查；真正的 system_server Hook、受信任 Display 和
 * ActivityTaskManager 迁移仍需 Root/Shizuku/LSPosed 在设备上生效。普通应用通道不在本类判定范围内。
 */
@Singleton
class VirtualDisplayPrivilegeStatus @Inject constructor(
    private val shizukuManager: ShizukuManager,
) {
    @Volatile
    private var lastRootStatus: com.aicode.feature.root.domain.RootDeviceStatus? = null
    private val _summary = MutableStateFlow(PrivilegeSummary(
        rootReady = false,
        rootDetail = "",
        shizukuReady = false,
        shizukuDetail = ShizukuState.NOT_INSTALLED.name,
        lsposedModuleLoaded = lsposedModuleLoaded(),
        backendReady = false,
    ))
    val summary: StateFlow<PrivilegeSummary> = _summary.asStateFlow()

    /** 同步读取最近 Root 探测结果；未探测过返回 null。 */
    fun lastRootStatus(): com.aicode.feature.root.domain.RootDeviceStatus? = lastRootStatus

    /** 刷新 Root 探测；RootShell 内部带缓存，避免每次工具调用都拉起 su。 */
    suspend fun refreshRoot(): com.aicode.feature.root.domain.RootDeviceStatus {
        val status = RootShell.detect()
        lastRootStatus = status
        return status
    }

    /** Root 是否真正拿到 uid 0。 */
    suspend fun rootReady(): Boolean = refreshRoot().ready

    /**
     * LSPosed 模块是否已在目标进程加载。
     *
     * 普通应用进程无法直接枚举 LSPosed 作用域；这里通过 Xposed API 类是否由非桩类加载判断。
     * 未安装 LSPosed、模块未启用或未勾选 system_server 时返回 false。
     */
    fun lsposedModuleLoaded(): Boolean = runCatching {
        val clazz = Class.forName("de.robv.android.xposed.IXposedHookLoadPackage")
        clazz.classLoader != null && !clazz.name.startsWith("com.aicode.feature.lsp")
    }.getOrDefault(false)

    /** 汇总给 Agent/页面展示的后端能力摘要，并刷新本地状态流。 */
    suspend fun describe(): PrivilegeSummary {
        val root = refreshRoot()
        return publishSummary(
            rootReady = root.ready,
            rootDetail = root.detail,
            shizukuState = shizukuManager.state.value,
        )
    }

    /** 不拉起 su 的同步快照；工具在非挂起分支用它读取最近状态。 */
    fun currentSummary(): PrivilegeSummary = _summary.value

    private fun publishSummary(
        rootReady: Boolean,
        rootDetail: String,
        shizukuState: ShizukuState,
    ): PrivilegeSummary {
        val shizukuReady = shizukuState == ShizukuState.READY
        val summary = PrivilegeSummary(
            rootReady = rootReady,
            rootDetail = rootDetail,
            shizukuReady = shizukuReady,
            shizukuDetail = shizukuState.name,
            lsposedModuleLoaded = lsposedModuleLoaded(),
            backendReady = rootReady || shizukuReady || lsposedModuleLoaded(),
        )
        _summary.value = summary
        return summary
    }

    data class PrivilegeSummary(
        val rootReady: Boolean,
        val rootDetail: String,
        val shizukuReady: Boolean,
        val shizukuDetail: String,
        val lsposedModuleLoaded: Boolean,
        val backendReady: Boolean,
    )
}
