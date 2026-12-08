package com.aicode.feature.vscreen.domain

import com.aicode.core.util.FileLogger
import com.aicode.feature.vscreen.backend.NoneVScreenBackend
import com.aicode.feature.vscreen.backend.VScreenBackend
import com.aicode.feature.vscreen.backend.VScreenFrameSnapshot
import com.aicode.feature.vscreen.data.VScreenSettingsRepository
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 虚拟屏会话状态机实现；桥接 [VScreenSessionController] 契约，供后续悬浮窗服务与控制工具接入。
 *
 * 并发约定：
 * - 所有状态变更在 [mutex] 临界区内完成，StateFlow 只对外暴露不可变 [VScreenSessionRecord]；
 * - 每个会话携带 [VScreenSessionRecord.sessionId] 与单调递增的 [VScreenSessionRecord.generation]（epoch），
 *   动作执行前先校验代际，旧会话迟到请求拒绝；
 * - 租约规则：Agent 持有时可被用户接管；用户持有期间 Agent 输入不得下发；交还后观察快照标记过期，强制重新读屏。
 *
 * 黑白名单与保护名单直接复用 [VScreenSettingsRepository] / [VScreenProtectedPackages]，本类不重复规则。
 */
@Singleton
class VScreenSessionManager @Inject constructor(
    private val repository: VScreenSettingsRepository,
    private val audit: VScreenAuditRecorder,
    private val fallbackBackend: NoneVScreenBackend
) : VScreenSessionController {

    private val mutex = ReentrantLock()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var record: VScreenSessionRecord = VScreenSessionRecord()
    private var generationEpoch: Long = 0L
    private var backend: VScreenBackend = fallbackBackend

    private val _sessionState = MutableStateFlow(record.state)
    override val sessionState: StateFlow<VScreenSessionState> = _sessionState.asStateFlow()

    private val _overlayState = MutableStateFlow(buildOverlay(record))
    override val overlayState: StateFlow<VScreenOverlayState> = _overlayState.asStateFlow()

    init {
        scope.launch { watchdogLoop() }
    }

    /** 挂载真实后端；未挂载时使用 [NoneVScreenBackend]，所有特权能力返回不可用。 */
    fun attachBackend(backend: VScreenBackend) {
        mutex.lock()
        try {
            this.backend = backend
            val capabilities = backend.probe()
            record = record.copy(
                backendType = capabilities.type,
                capabilities = capabilities.supported
            )
            FileLogger.i(TAG, "backend attached type=${capabilities.type} available=${capabilities.available}")
            emit()
        } finally {
            mutex.unlock()
        }
    }

    /** 当前后端引用（后续服务/工具接线使用）。 */
    fun currentBackend(): VScreenBackend = backend

    // region VScreenSessionController

    override fun start() {
        startSession(DEFAULT_WIDTH_PX, DEFAULT_HEIGHT_PX, DEFAULT_DENSITY_DPI, DEFAULT_ROTATION)
    }

    override fun stop() {
        mutex.lock()
        try {
            if (record.state == VScreenSessionState.INACTIVE) return
            record = record.copy(state = VScreenSessionState.STOPPING)
            emit()

            runCatching { backend.closeSession(record.sessionId) }
            runCatching { backend.release() }

            audit.record(
                sessionId = record.sessionId,
                backendType = record.backendType.name,
                packageName = null,
                action = VScreenAuditAction.SESSION_STOP,
                channel = CHANNEL_LOCAL,
                result = VScreenAuditResult.SUCCEEDED
            )
            record = record.copy(
                state = VScreenSessionState.INACTIVE,
                lease = VScreenControlLease.NONE,
                topPackage = null,
                topActivity = null,
                hostedTaskIds = emptyList(),
                frameAvailable = false,
                observationStale = true,
                errorCode = null,
                errorDetail = null
            )
            emit()
        } finally {
            mutex.unlock()
        }
    }

    override fun takeover() {
        mutex.lock()
        try {
            if (record.state != VScreenSessionState.RUNNING) return
            record = record.copy(state = VScreenSessionState.TAKEOVER, lease = VScreenControlLease.USER)
            audit.record(
                sessionId = record.sessionId,
                backendType = record.backendType.name,
                packageName = null,
                action = VScreenAuditAction.TAKEOVER,
                channel = CHANNEL_LOCAL,
                result = VScreenAuditResult.SUCCEEDED
            )
            emit()
        } finally {
            mutex.unlock()
        }
    }

    override fun releaseTakeover() {
        mutex.lock()
        try {
            if (record.lease != VScreenControlLease.USER) return
            // 交还 Agent 后观察快照过期：Agent 必须重新读屏，不得沿用旧节点/旧坐标。
            record = record.copy(
                state = VScreenSessionState.RUNNING,
                lease = VScreenControlLease.AGENT,
                observationStale = true
            )
            audit.record(
                sessionId = record.sessionId,
                backendType = record.backendType.name,
                packageName = null,
                action = VScreenAuditAction.RELEASE_TAKEOVER,
                channel = CHANNEL_LOCAL,
                result = VScreenAuditResult.SUCCEEDED
            )
            emit()
        } finally {
            mutex.unlock()
        }
    }

    override fun setExpanded(expanded: Boolean) {
        mutex.lock()
        try {
            record = record.copy(expanded = expanded)
            emit()
        } finally {
            mutex.unlock()
        }
    }

    override fun resize(widthDp: Int, heightDp: Int) {
        mutex.lock()
        try {
            if (record.state != VScreenSessionState.RUNNING) return
            val width = widthDp.coerceIn(
                VScreenOverlayAppearance.MIN_PREVIEW_WIDTH_DP,
                VScreenOverlayAppearance.MAX_PREVIEW_WIDTH_DP
            )
            val height = heightDp.coerceIn(
                VScreenOverlayAppearance.MIN_PREVIEW_HEIGHT_DP,
                VScreenOverlayAppearance.MAX_PREVIEW_HEIGHT_DP
            )
            record = record.copy(widthDp = width, heightDp = height)
            emit()
        } finally {
            mutex.unlock()
        }
    }

    override fun move(x: Int, y: Int) {
        mutex.lock()
        try {
            record = record.copy(overlayX = x, overlayY = y)
            emit()
        } finally {
            mutex.unlock()
        }
    }

    // endregion

    /**
     * 带显式参数的会话创建；返回 null 表示成功，否则为失败错误码。
     * 每次调用生成新的 sessionId 并推进 generation epoch，旧会话状态与帧信息一并重置。
     */
    fun startSession(widthPx: Int, heightPx: Int, densityDpi: Int, rotation: Int): VScreenErrorCode? {
        mutex.lock()
        try {
            generationEpoch += 1
            val sessionId = UUID.randomUUID().toString()

            record = record.copy(
                state = VScreenSessionState.PROBING,
                sessionId = sessionId,
                generation = generationEpoch,
                lease = VScreenControlLease.NONE,
                topPackage = null,
                topActivity = null,
                hostedTaskIds = emptyList(),
                frameAvailable = false,
                observationStale = false,
                lastActiveAtMs = System.currentTimeMillis(),
                errorCode = null,
                errorDetail = null
            )
            emit()

            val capabilities = backend.probe()
            record = record.copy(
                backendType = capabilities.type,
                capabilities = capabilities.supported,
                state = VScreenSessionState.STARTING
            )
            emit()

            val sessionConfig = com.aicode.feature.vscreen.backend.VScreenSessionConfig(
                widthPx = widthPx,
                heightPx = heightPx,
                densityDpi = densityDpi,
                rotation = rotation
            )
            val result = backend.createSession(sessionConfig)
            if (!result.ok) {
                val code = VScreenResultMapper.map(result.code)
                record = record.copy(state = VScreenSessionState.ERROR, errorCode = code, errorDetail = result.message)
                audit.record(
                    sessionId = sessionId,
                    backendType = record.backendType.name,
                    packageName = null,
                    action = VScreenAuditAction.SESSION_ERROR,
                    channel = CHANNEL_LOCAL,
                    result = VScreenAuditResult.FAILED,
                    errorCode = code,
                    detail = result.message
                )
                emit()
                return code
            }

            val session = result.session
            record = record.copy(
                state = VScreenSessionState.RUNNING,
                lease = VScreenControlLease.AGENT,
                displayId = session?.displayId ?: -1,
                logicalWidth = session?.logicalWidth ?: 0,
                logicalHeight = session?.logicalHeight ?: 0,
                rotation = rotation
            )
            audit.record(
                sessionId = sessionId,
                backendType = record.backendType.name,
                packageName = null,
                action = VScreenAuditAction.SESSION_START,
                channel = CHANNEL_LOCAL,
                result = VScreenAuditResult.SUCCEEDED
            )
            emit()
            return null
        } finally {
            mutex.unlock()
        }
    }

    /**
     * 代际校验：会话未建立返回 [VScreenErrorCode.SESSION_INACTIVE]；代际不一致返回
     * [VScreenErrorCode.GENERATION_EXPIRED]；一致返回 null。
     */
    fun checkGeneration(expectedGeneration: Long): VScreenErrorCode? {
        mutex.lock()
        try {
            return when {
                record.state == VScreenSessionState.INACTIVE -> VScreenErrorCode.SESSION_INACTIVE
                expectedGeneration != record.generation -> VScreenErrorCode.GENERATION_EXPIRED
                else -> null
            }
        } finally {
            mutex.unlock()
        }
    }

    /** Agent 输入是否允许下发；用户持有租约或非运行态一律拒绝。 */
    fun canAgentInput(): Boolean {
        mutex.lock()
        try {
            return record.state == VScreenSessionState.RUNNING && record.lease != VScreenControlLease.USER
        } finally {
            mutex.unlock()
        }
    }

    /** 刷新最新帧元信息；帧本体由后端/DisplayOwner 持有，这里只记录版本号与几何信息。 */
    fun applyFrame(snapshot: VScreenFrameSnapshot?) {
        mutex.lock()
        try {
            if (snapshot == null) {
                record = record.copy(frameAvailable = false)
            } else {
                record = record.copy(
                    frameVersion = snapshot.frameVersion,
                    lastFrameAtMs = snapshot.capturedAtMs,
                    lastActiveAtMs = System.currentTimeMillis(),
                    rotation = snapshot.rotation,
                    logicalWidth = snapshot.logicalWidth,
                    logicalHeight = snapshot.logicalHeight,
                    frameAvailable = snapshot.bitmap != null
                )
            }
            emit()
        } finally {
            mutex.unlock()
        }
    }

    /** 更新顶层应用信息。 */
    fun updateForeground(topPackage: String?, topActivity: String?) {
        mutex.lock()
        try {
            record = record.copy(
                topPackage = topPackage,
                topActivity = topActivity,
                lastActiveAtMs = System.currentTimeMillis()
            )
            emit()
        } finally {
            mutex.unlock()
        }
    }

    /** 记录 Agent 最近活动；输入、启动应用等动作调用，避免空闲看门狗误判。 */
    fun touchActivity() {
        mutex.lock()
        try {
            record = record.copy(lastActiveAtMs = System.currentTimeMillis())
            emit()
        } finally {
            mutex.unlock()
        }
    }

    /** 更新当前会话虚拟显示上的任务 id 集合。 */
    fun setHostedTaskIds(taskIds: List<Int>) {
        mutex.lock()
        try {
            record = record.copy(hostedTaskIds = taskIds)
            emit()
        } finally {
            mutex.unlock()
        }
    }

    /** 记录运行期错误（Display 移除、Binder 死亡、空闲超时等路径调用）。 */
    fun reportError(code: VScreenErrorCode, detail: String) {
        mutex.lock()
        try {
            record = record.copy(state = VScreenSessionState.ERROR, errorCode = code, errorDetail = detail)
            audit.record(
                sessionId = record.sessionId,
                backendType = record.backendType.name,
                packageName = null,
                action = VScreenAuditAction.SESSION_ERROR,
                channel = CHANNEL_LOCAL,
                result = VScreenAuditResult.FAILED,
                errorCode = code,
                detail = detail
            )
            emit()
        } finally {
            mutex.unlock()
        }
    }

    /** 当前会话快照的只读副本。 */
    fun currentRecord(): VScreenSessionRecord {
        mutex.lock()
        try {
            return record
        } finally {
            mutex.unlock()
        }
    }

    /** 审计记录副本（按时间先后）。 */
    fun auditEntries(): List<VScreenAuditEntry> = audit.snapshot()

    /** 包名是否被禁止；规则复用仓库黑白名单与保护名单。 */
    fun isPackageDenied(packageName: String?): Boolean = repository.isPackageDenied(packageName)

    private fun emit() {
        _sessionState.value = record.state
        _overlayState.value = buildOverlay(record)
    }

    private suspend fun watchdogLoop() {
        while (true) {
            delay(WATCHDOG_CHECK_INTERVAL_MS)
            val shouldStop = mutex.let {
                it.lock()
                try {
                    record.state == VScreenSessionState.RUNNING &&
                        record.lease != VScreenControlLease.USER &&
                        System.currentTimeMillis() - record.lastActiveAtMs > IDLE_TIMEOUT_MS
                } finally {
                    it.unlock()
                }
            }
            if (shouldStop) {
                reportError(VScreenErrorCode.IDLE_TIMEOUT, "会话长时间无帧或前台活动，已自动释放虚拟屏。")
                stop()
            }
        }
    }

    private companion object {
        const val TAG = "VScreenSessionManager"
        const val CHANNEL_LOCAL = "IN_PROCESS"
        const val DEFAULT_WIDTH_PX = 720
        const val DEFAULT_HEIGHT_PX = 1280
        const val DEFAULT_DENSITY_DPI = 320
        const val DEFAULT_ROTATION = 0
        const val WATCHDOG_CHECK_INTERVAL_MS = 10_000L
        const val IDLE_TIMEOUT_MS = 5 * 60 * 1_000L

        private fun buildOverlay(r: VScreenSessionRecord): VScreenOverlayState = VScreenOverlayState(
            visible = r.state != VScreenSessionState.INACTIVE,
            expanded = r.expanded,
            widthDp = r.widthDp,
            heightDp = r.heightDp,
            opacity = VScreenOverlayAppearance.DEFAULT_OPACITY,
            overlayX = r.overlayX,
            overlayY = r.overlayY,
            lease = r.lease,
            sessionState = r.state,
            frameAvailable = r.frameAvailable,
            canTakeover = r.state == VScreenSessionState.RUNNING,
            canStop = r.state != VScreenSessionState.INACTIVE && r.state != VScreenSessionState.STOPPING,
            canResize = r.state == VScreenSessionState.RUNNING
        )
    }
}
