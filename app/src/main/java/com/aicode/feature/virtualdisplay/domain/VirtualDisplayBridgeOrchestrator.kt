package com.aicode.feature.virtualdisplay.domain

import android.content.Context
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.HandlerThread
import android.view.Display
import android.view.Surface
import com.aicode.core.util.FileLogger
import com.aicode.feature.virtualdisplay.bridge.PrivilegedDisplayBridge
import com.aicode.feature.virtualdisplay.bridge.VirtualDisplaySurfaceRegistry
import com.aicode.feature.virtualdisplay.display.VirtualDisplayFrameProducer
import com.aicode.feature.virtualdisplay.domain.VirtualDisplayRoutingPolicy
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 特权 Display 会话编排：把 ImageReader Surface 寄存、特权进程桥接、帧生产层和会话状态串成一条链路。
 *
 * 只接受 Root（uid 0）与 Shizuku（shell uid 2000）特权进程交付 Display；LSPosed 模块只在
 * system_server Hook 层放行任务查询与迁移，不单独创建 Display。普通应用进程内创建 VirtualDisplay
 * 的通道不在本编排器覆盖范围内。
 */
@Singleton
class VirtualDisplayBridgeOrchestrator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val router: VirtualDisplayLaunchRouter,
    private val session: VirtualDisplaySessionController,
    private val bridge: PrivilegedDisplayBridge,
) {
    data class Outcome(
        val ok: Boolean,
        val displayId: Int,
        val message: String,
        val code: String?,
    )

    @Volatile
    private var reader: ImageReader? = null
    @Volatile
    private var frameWorker: HandlerThread? = null
    @Volatile
    private var bridgedSession: PrivilegedDisplayBridge.BridgeSession? = null
    @Volatile
    private var producer: VirtualDisplayFrameProducer? = null
    @Volatile
    private var surfaceToken: String? = null
    private val stateLock = Any()

    /** 建立特权 Display 会话；失败时回收已分配的帧资源与注册表条目，不回退普通通道。 */
    fun prepare(channel: String, requestedDisplayId: Int = Display.INVALID_DISPLAY): Outcome {
        synchronized(stateLock) { releaseInternal() }

        val geometry = router.geometry(context)
        val width = geometry.width
        val height = geometry.height
        val densityDpi = geometry.densityDpi

        val manager = router.displayManager(context)
        if (manager == null) {
            return Outcome(false, INVALID_DISPLAY, "DisplayManager 不可用", "NO_DISPLAY_MANAGER")
        }

        if (requestedDisplayId > Display.DEFAULT_DISPLAY) {
            val existing = router.validDisplay(manager, requestedDisplayId)
            if (existing == null || !VirtualDisplayRoutingPolicy.hasExternalPrivilegeFlags(existing.flags)) {
                return Outcome(
                    ok = false,
                    displayId = requestedDisplayId,
                    message = "指定 Display $requestedDisplayId 不存在或缺少受信任标志",
                    code = "DISPLAY_NOT_TRUSTED",
                )
            }
            val existingWidth = existing.mode?.physicalWidth ?: width
            val existingHeight = existing.mode?.physicalHeight ?: height
            val missingFlags = VirtualDisplayRoutingPolicy.missingExternalPrivilegeFlagsDescription(existing.flags)
            val trustedFlagsPresent = VirtualDisplayRoutingPolicy.hasExternalPrivilegeFlags(existing.flags)
            val started = session.start(
                displayId = existing.displayId,
                width = existingWidth,
                height = existingHeight,
                backendBound = true,
            )
            if (!started) {
                return Outcome(false, existing.displayId, "复用现存 Display 的会话启动失败", "SESSION_START_FAILED")
            }
            session.reportDisplayFlags(trustedFlagsPresent, missingFlags)
            session.reportPrivilegeChannel(channel)
            session.reportBackendBound(true)
            FileLogger.i(TAG, "existing privileged display reused: displayId=${existing.displayId}")
            return Outcome(
                ok = true,
                displayId = existing.displayId,
                message = "已绑定现存特权 Display：displayId=${existing.displayId}",
                code = null,
            )
        }

        val worker = HandlerThread(FRAME_WORKER_THREAD)
        val imageReader = runCatching {
            worker.start()
            ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, MAX_PENDING_IMAGES)
        }.getOrElse {
            FileLogger.w(TAG, "create ImageReader failed: ${it.javaClass.simpleName}")
            worker.quitSafely()
            return Outcome(false, INVALID_DISPLAY, "帧 ImageReader 创建失败：${it.javaClass.simpleName}", "READER_CREATE_FAILED")
        }

        val surface: Surface? = runCatching { imageReader.surface }.getOrNull()
        if (surface == null) {
            imageReader.close()
            worker.quitSafely()
            return Outcome(false, INVALID_DISPLAY, "无法取得 ImageReader Surface", "SURFACE_UNAVAILABLE")
        }

        val token = VirtualDisplaySurfaceRegistry.register(surface)
        surfaceToken = token

        val bridgeSession = router.acquireBridge(channel, geometry, token)
        if (bridgeSession == null) {
            val failure = bridge.lastFailure()
            VirtualDisplaySurfaceRegistry.unregister(token)
            imageReader.close()
            worker.quitSafely()
            surfaceToken = null
            return Outcome(
                ok = false,
                displayId = INVALID_DISPLAY,
                message = failure?.detail ?: "特权 Display 桥接未就绪",
                code = failure?.code ?: "BRIDGE_NOT_READY",
            )
        }

        val frameProducer = VirtualDisplayFrameProducer(session)
        val prepared = frameProducer.prepareBridged(
            session = bridgeSession,
            manager = manager,
            externalReader = imageReader,
            externalWorker = worker,
            width = width,
            height = height,
            densityDpi = densityDpi,
            displayName = VirtualDisplayRoutingPolicy.VIRTUAL_DISPLAY_NAME,
        )
        if (prepared == null) {
            bridgeSession.release()
            VirtualDisplaySurfaceRegistry.unregister(token)
            imageReader.close()
            worker.quitSafely()
            surfaceToken = null
            return Outcome(false, bridgeSession.displayId, "帧生产层绑定失败：特权 Display 未交付可用帧面", "PRODUCER_BIND_FAILED")
        }

        val started = session.start(
            displayId = bridgeSession.displayId,
            width = width,
            height = height,
            backendBound = true,
        )
        if (!started) {
            bridgeSession.release()
            VirtualDisplaySurfaceRegistry.unregister(token)
            imageReader.close()
            worker.quitSafely()
            surfaceToken = null
            return Outcome(false, bridgeSession.displayId, "虚拟屏会话启动失败", "SESSION_START_FAILED")
        }

        session.reportPrivilegeChannel(channel)
        session.reportBackendBound(true)

        synchronized(stateLock) {
            reader = imageReader
            frameWorker = worker
            bridgedSession = bridgeSession
            producer = frameProducer
        }

        FileLogger.i(TAG, "privileged display bound: channel=$channel displayId=${bridgeSession.displayId}")
        return Outcome(
            ok = true,
            displayId = bridgeSession.displayId,
            message = "特权 Display 已绑定：$channel，displayId=${bridgeSession.displayId}",
            code = null,
        )
    }

    /** 释放桥接会话、帧资源与注册表条目。 */
    fun release() = synchronized(stateLock) { releaseInternal() }

    private fun releaseInternal() {
        bridgedSession?.release()
        bridgedSession = null
        producer?.release()
        producer = null
        reader?.close()
        reader = null
        frameWorker?.quitSafely()
        frameWorker = null
        surfaceToken?.let { VirtualDisplaySurfaceRegistry.unregister(it) }
        surfaceToken = null
    }

    companion object {
        private const val TAG = "VirtualDisplayOrchestrator"
        private const val FRAME_WORKER_THREAD = "aicode-vd-orchestrator-frame"
        private const val MAX_PENDING_IMAGES = 3
        private const val INVALID_DISPLAY = -1
    }
}
