package com.aicode.feature.virtualdisplay.display

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.compose.ui.graphics.asImageBitmap
import com.aicode.core.util.FileLogger
import com.aicode.feature.virtualdisplay.bridge.PrivilegedDisplayBridge
import com.aicode.feature.virtualdisplay.domain.VirtualDisplayRoutingPolicy
import com.aicode.feature.virtualdisplay.domain.VirtualDisplaySessionController
import com.aicode.feature.virtualdisplay.domain.VirtualFrameThrottlePolicy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 帧生产层：创建 HandlerThread 与 ImageReader，把特权后端返回的系统帧转成会话快照；节流仍交给
 * [VirtualFrameThrottlePolicy]。
 *
 * 本类不提供普通应用进程内 VirtualDisplay 创建；Display 必须来自 [PrivilegedDisplayBridge] 交付的
 * Root / Shizuku 特权会话，LSPosed 仅在 system_server Hook 层放行任务查询与迁移。
 */
class VirtualDisplayFrameProducer(
    private val session: VirtualDisplaySessionController,
    private val collapsedIntervalMs: Long = VirtualFrameThrottlePolicy.COLLAPSED_INTERVAL_MS,
    private val expandedIntervalMs: Long = VirtualFrameThrottlePolicy.EXPANDED_INTERVAL_MS,
) {
    @Volatile
    private var reader: ImageReader? = null
    @Volatile
    private var frameWorker: HandlerThread? = null
    @Volatile
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile
    private var displayListener: DisplayManager.DisplayListener? = null
    @Volatile
    private var closed = AtomicBoolean(false)
    private val lock = Any()

    data class Prepared(
        val resources: VirtualDisplayResources,
        val width: Int,
        val height: Int,
    )

    /**
     * 兼容旧入口：普通应用进程内创建 VirtualDisplay 的通道已禁用，直接返回 null。
     * 受信任 Display 只能由 [prepareBridged] 绑定的特权会话提供。
     */
    fun prepare(
        manager: DisplayManager,
        surface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int,
        displayName: String,
    ): Prepared? {
        FileLogger.w(TAG, "plain in-process VirtualDisplay channel disabled; use prepareBridged")
        return null
    }

    /**
     * 绑定特权桥接会话交付的 Display。ImageReader 消费桥接 Surface 上的帧；Display 实例由特权子进程
     * 持有，本进程只记录 displayId 与运行时标志。返回 null 表示特权会话未交付 Display，调用方不得
     * 回退普通 Display 冒充虚拟屏。
     */
    fun prepareBridged(
        session: PrivilegedDisplayBridge.BridgeSession,
        manager: DisplayManager,
        surface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int,
        displayName: String,
    ): Prepared? {
        if (closed.get()) return null
        val safeWidth = width.coerceAtLeast(1)
        val safeHeight = height.coerceAtLeast(1)
        val worker = HandlerThread(FRAME_WORKER_THREAD)
        val imageReader = runCatching {
            ImageReader.newInstance(safeWidth, safeHeight, PixelFormat.RGBA_8888, MAX_PENDING_IMAGES)
        }.getOrElse {
            FileLogger.w(TAG, "create ImageReader failed: ${it.javaClass.simpleName}")
            worker.quitSafely()
            return null
        }
        worker.start()
        val handler = Handler(worker.looper)
        imageReader.setOnImageAvailableListener(::onImageAvailable, handler)

        val display = runCatching { manager.getDisplay(session.displayId) }.getOrNull()
        if (display == null || !display.isValid) {
            FileLogger.w(TAG, "bridged display unavailable: displayId=${session.displayId}")
            imageReader.close()
            worker.quitSafely()
            return null
        }

        val missingFlags = VirtualDisplayRoutingPolicy.missingDisplayFlagsDescription(display.flags)
        val trustedFlagsPresent = VirtualDisplayRoutingPolicy.hasRequiredDisplayFlags(display.flags)
        if (missingFlags.isNotEmpty()) {
            FileLogger.w(TAG, "virtual display missing trusted flags: $missingFlags")
        }
        this.session.reportDisplayFlags(trustedFlagsPresent, missingFlags)

        synchronized(lock) {
            reader = imageReader
            frameWorker = worker
            virtualDisplay = null
        }

        val resources = VirtualDisplayResources(
            displayId = display.displayId,
            reader = imageReader,
            frameWorker = worker,
            virtualDisplay = null,
            displayListener = displayListener,
            displayManager = manager,
            trustedFlagsPresent = trustedFlagsPresent,
            missingFlags = missingFlags,
        )
        return Prepared(resources = resources, width = safeWidth, height = safeHeight)
    }

    fun release() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            reader?.setOnImageAvailableListener(null, null)
            reader?.close()
            reader = null
            virtualDisplay?.release()
            virtualDisplay = null
            frameWorker?.quitSafely()
            frameWorker = null
            displayListener = null
        }
    }

    private fun onImageAvailable(imageReader: ImageReader) {
        val image: Image = runCatching { imageReader.acquireLatestImage() }.getOrNull() ?: return
        try {
            if (closed.get()) return
            val now = android.os.SystemClock.uptimeMillis()
            val current = session.snapshot.value
            if (!current.active) return
            val policy = VirtualFrameThrottlePolicy(
                collapsedIntervalMs = collapsedIntervalMs,
                expandedIntervalMs = expandedIntervalMs,
                nowMs = now,
                lastFrameAtMs = current.frameSequence.takeIf { it > 0L } ?: 0L,
                controlling = current.userControlling,
                expanded = current.userControlling,
            )
            val shouldPublish = policy.shouldPublish()
            if (!shouldPublish) return
            val bitmap = imageToBitmap(image) ?: return
            session.publishFrame(bitmap.asImageBitmap())
        } catch (exception: Exception) {
            FileLogger.w(TAG, "frame conversion failed: ${exception.javaClass.simpleName}")
        } finally {
            runCatching { image.close() }
        }
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val bitmapWidth = image.width + rowPadding / pixelStride
        return runCatching {
            Bitmap.createBitmap(bitmapWidth, image.height, Bitmap.Config.ARGB_8888).also { target ->
                buffer.rewind()
                target.copyPixelsFromBuffer(buffer)
            }
        }.getOrNull()
    }

    companion object {
        private const val TAG = "VirtualDisplayFrame"
        private const val FRAME_WORKER_THREAD = "aicode-vd-frame"
        private const val MAX_PENDING_IMAGES = 3
    }
}
