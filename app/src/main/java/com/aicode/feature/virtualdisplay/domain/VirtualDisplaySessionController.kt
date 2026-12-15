package com.aicode.feature.virtualdisplay.domain

import android.os.SystemClock
import android.view.Display
import androidx.compose.ui.graphics.ImageBitmap
import com.aicode.core.util.FileLogger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 第一阶段虚拟屏会话控制器：只管理会话身份、快照、预览帧和触控效果。
 *
 * 系统 VirtualDisplay、ImageReader 与 Root 桥接在后续阶段接入；本类不创建 Display，也不启动应用，
 * 因此未获得系统能力时不会误报“后台隔离虚拟屏已运行”。
 */
@Singleton
class VirtualDisplaySessionController @Inject constructor() {
    private val tag = TAG

    private val state = VirtualDisplaySessionState()
    private val lock = Any()
    private val frameSequence = AtomicLong(0L)
    private val touchSequence = AtomicLong(0L)
    @Volatile
    var trustedFlagsPresent: Boolean = false
        private set
    @Volatile
    var missingDisplayFlags: String = ""
        private set
    @Volatile
    var privilegeChannel: String = ""
        private set
    private var reportedTrustedFlagsPresent: Boolean = false
    private var reportedMissingDisplayFlags: String = ""
    private var reportedPrivilegeChannel: String = ""
    private val _snapshot = MutableStateFlow(VirtualDisplaySnapshot.Inactive)
    val snapshot: StateFlow<VirtualDisplaySnapshot> = _snapshot.asStateFlow()

    /** 开始会话并绑定 displayId；返回是否成功。旧会话需先释放。 */
    fun start(
        displayId: Int,
        width: Int,
        height: Int,
        packageName: String = "",
        appName: String = "",
        backendBound: Boolean = false,
    ): Boolean {
        val token = synchronized(lock) { state.begin() }
        val activated = state.activate(token, displayId)
        if (!activated) {
            state.invalidate(token)
            return false
        }
        val normalizedPackage = packageName.trim()
        val normalizedApp = appName.trim().ifBlank { normalizedPackage }
        reportedTrustedFlagsPresent = true
        reportedMissingDisplayFlags = ""
        trustedFlagsPresent = true
        missingDisplayFlags = ""
        synchronized(lock) {
            _snapshot.value = VirtualDisplaySnapshot(
                active = true,
                displayId = displayId,
                width = width.coerceAtLeast(1),
                height = height.coerceAtLeast(1),
                packageName = normalizedPackage,
                appName = normalizedApp,
                backendBound = backendBound,
                trustedFlagsPresent = reportedTrustedFlagsPresent,
                missingDisplayFlags = reportedMissingDisplayFlags,
            )
        }
        FileLogger.i(TAG, "virtual display session started: displayId=$displayId backendBound=$backendBound")
        return true
    }

    /** 更新预览帧；空会话直接丢弃帧。 */
    fun publishFrame(frame: ImageBitmap?) {
        val active = synchronized(lock) { state.active != null }
        if (!active || frame == null) return
        val sequence = frameSequence.incrementAndGet()
        synchronized(lock) {
            val current = _snapshot.value
            if (!current.active) return
            _snapshot.value = current.copy(frame = frame, frameSequence = sequence)
        }
    }

    /** 标记用户接管或交还控制权。 */
    fun setUserControlling(controlling: Boolean) {
        synchronized(lock) {
            val current = _snapshot.value
            if (!current.active) return
            _snapshot.value = current.copy(userControlling = controlling)
        }
    }

    /** 标记任务正在移交或已结束移交；只更新 UI 状态，不执行系统反射。 */
    fun setMaterializingToMain(materializing: Boolean) {
        synchronized(lock) {
            val current = _snapshot.value
            if (!current.active) return
            _snapshot.value = current.copy(materializingToMain = materializing)
        }
    }

    fun emitTapEffect(normalizedX: Float, normalizedY: Float, longPress: Boolean = false) {
        val effect = VirtualTouchEffect.Tap(
            sequence = touchSequence.incrementAndGet(),
            createdAtMs = SystemClock.uptimeMillis(),
            normalizedX = normalizedX.coerceIn(0f, 1f),
            normalizedY = normalizedY.coerceIn(0f, 1f),
            longPress = longPress,
        )
        applyTouchEffect(effect)
    }

    fun emitSwipeEffect(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Int = 320,
    ) {
        val effect = VirtualTouchEffect.Swipe(
            sequence = touchSequence.incrementAndGet(),
            createdAtMs = SystemClock.uptimeMillis(),
            startX = startX.coerceIn(0f, 1f),
            startY = startY.coerceIn(0f, 1f),
            endX = endX.coerceIn(0f, 1f),
            endY = endY.coerceIn(0f, 1f),
            durationMs = durationMs.coerceIn(140, 1_000),
        )
        applyTouchEffect(effect)
    }

    /** 记录系统 Display 标志缺口；只用于状态展示和降级判断，不改变会话是否激活。 */
    fun reportDisplayFlags(trustedFlagsPresent: Boolean, missingFlags: String) {
        reportedTrustedFlagsPresent = trustedFlagsPresent
        reportedMissingDisplayFlags = missingFlags.trim()
        this.trustedFlagsPresent = reportedTrustedFlagsPresent
        this.missingDisplayFlags = reportedMissingDisplayFlags
        synchronized(lock) {
            val current = _snapshot.value
            if (!current.active) return
            _snapshot.value = current.copy(
                trustedFlagsPresent = trustedFlagsPresent,
                missingDisplayFlags = missingDisplayFlags.trim(),
            )
        }
    }

    /** 记录当前授权通道；仅用于快照展示和工具诊断，不代表 Display 已受信任。 */
    fun reportPrivilegeChannel(channel: String) {
        reportedPrivilegeChannel = channel.trim()
        privilegeChannel = reportedPrivilegeChannel
        synchronized(lock) {
            val current = _snapshot.value
            if (!current.active) return
            _snapshot.value = current.copy(privilegeChannel = reportedPrivilegeChannel)
        }
    }

    /** 记录特权后端是否已交付真实系统 Display；只更新快照绑定标志，不改变会话激活状态。 */
    fun reportBackendBound(bound: Boolean) {
        synchronized(lock) {
            val current = _snapshot.value
            if (!current.active) return
            _snapshot.value = current.copy(backendBound = bound)
        }
    }

    /** 记录不可用原因；会话仍处于未激活状态。 */
    fun reportUnavailable(reason: String?) {
        val normalized = reason?.trim().orEmpty()
        synchronized(lock) {
            val current = _snapshot.value
            if (current.active) return
            _snapshot.value = current.copy(unavailableReason = normalized.ifBlank { null })
        }
    }

    /** 释放会话并清空快照。 */
    fun release() {
        val detached = synchronized(lock) {
            state.invalidate()
            _snapshot.value
        }
        if (detached.active) {
            FileLogger.i(TAG, "virtual display session released: displayId=${detached.displayId}")
        }
        reportedTrustedFlagsPresent = false
        reportedMissingDisplayFlags = ""
        reportedPrivilegeChannel = ""
        trustedFlagsPresent = false
        missingDisplayFlags = ""
        privilegeChannel = ""
        synchronized(lock) { _snapshot.value = VirtualDisplaySnapshot.Inactive }
    }

    private fun applyTouchEffect(effect: VirtualTouchEffect) {
        synchronized(lock) {
            val current = _snapshot.value
            if (!current.active) return
            _snapshot.value = current.copy(touchEffect = effect)
        }
    }

    companion object {
        private const val TAG = "VirtualDisplaySession"

        /** 判断 displayId 是否属于非主屏 Display；默认主屏不按虚拟屏处理。 */
        fun isVirtualDisplay(displayId: Int): Boolean =
            displayId > Display.DEFAULT_DISPLAY
    }
}
