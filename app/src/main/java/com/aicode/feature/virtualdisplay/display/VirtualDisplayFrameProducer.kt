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
import com.aicode.feature.virtualdisplay.domain.VirtualDisplayRoutingPolicy
import com.aicode.feature.virtualdisplay.domain.VirtualDisplaySessionController
import com.aicode.feature.virtualdisplay.domain.VirtualFrameThrottlePolicy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 帧生产层：创建 HandlerThread 与 ImageReader，把特权后端返回的系统帧转成会话快照；节流仍交给 [VirtualFrameThrottlePolicy]。
 *
 * 本类不再提供普通应用进程内 VirtualDisplay 创建；Display 必须来自 RootShell、Shizuku 或 LSPosed 特权桥接。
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
     * 绑定特权后端提供的 Surface 与 Display。普通应用创建 VirtualDisplay 的路径已移除；
     * 返回 null 表示特权后端未交付 Display，调用方不得回退普通 Display 冒充虚拟屏。
     */
    fun prepare(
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

        val display = runCatching {
            manager.createVirtualDisplay(
                displayName,
                safeWidth,
                safeHeight,
                densityDpi,
                surface,
                VirtualDisplayRoutingPolicy.TRUSTED_INTERACTIVE_FLAGS,
            )
        }.getOrElse {
            FileLogger.w(TAG, "create VirtualDisplay failed: ${it.javaClass.simpleName}")
            imageReader.close()
            worker.quitSafely()
            return null
        }

        val missingFlags = VirtualDisplayRoutingPolicy.missingDisplayFlagsDescription(display.display.flags)
        val trustedFlagsPresent = VirtualDisplayRoutingPolicy.hasRequiredDisplayFlags(display.display.flags)
        if (missingFlags.isNotEmpty()) {
            FileLogger.w(TAG, "virtual display missing trusted flags: $missingFlags")
        }
        session.reportDisplayFlags(trustedFlagsPresent, missingFlags)

        synchronized(lock) {
            reader = imageReader
            frameWorker = worker
            virtualDisplay = display
        }

        val resources = VirtualDisplayResources(
            displayId = display.display.displayId,
            reader = imageReader,
            frameWorker = worker,
            virtualDisplay = display,
            displayListener = displayListener,
            displayManager = manager,
            trustedFlagsPresent = VirtualDisplayRoutingPolicy.hasRequiredDisplayFlags(display.display.flags),
            missingFlags = missingFlags,
        )
        return Prepared(resources = resources, width = safeWidth, height = safeHeight)
    }

    fun release() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            displayListener?.let { listener ->
                runCatching { /* listener registration removed by resources.close() in next step */ }
            }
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
        private const val FRAME_WORKER_THREAD = "aicode-virtual-display-frame"
        private const val MAX_PENDING_IMAGES = 3
    }
}
