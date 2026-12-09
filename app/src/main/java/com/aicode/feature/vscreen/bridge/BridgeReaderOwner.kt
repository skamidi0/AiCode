package com.aicode.feature.vscreen.bridge

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import com.aicode.core.util.FileLogger
import com.aicode.feature.vscreen.backend.VScreenFrameSnapshot
import com.aicode.feature.vscreen.backend.VScreenSessionConfig
import com.aicode.feature.vscreen.domain.VScreenGeometry
import java.util.concurrent.atomic.AtomicLong

/**
 * Root 桥后端专用的 ImageReader 帧泵持有者（不创建 VirtualDisplay）。
 *
 * 与进程内 [com.aicode.feature.vscreen.backend.InProcessDisplayOwner] 的帧泵逻辑一致，但显示创建交给
 * 特权 [BridgeService]：本类只持有 Surface（交给桥进程挂到 VirtualDisplay）、持续排空 ImageReader
 * 队列并保留最新帧快照。displayId 在桥进程 CREATE 成功后回填。
 */
class BridgeReaderOwner {
    private val lock = Any()

    private var imageReader: ImageReader? = null
    private var pumpThread: HandlerThread? = null
    private var pumpHandler: Handler? = null

    private val frameVersion = AtomicLong(0L)
    @Volatile
    private var latestFrame: VScreenFrameSnapshot? = null
    @Volatile
    private var physicalWidth: Int = 0
    @Volatile
    private var physicalHeight: Int = 0
    @Volatile
    private var sessionRotation: Int = 0

    @Volatile
    var displayId: Int = Display.INVALID_DISPLAY
        private set

    @Volatile
    var active: Boolean = false
        private set

    /** ImageReader 的 Surface；CREATE 事务前交给桥进程。 */
    val surface: android.view.Surface?
        get() = imageReader?.surface

    /** 初始化帧泵与 ImageReader；重复调用前必须先 [release]。 */
    @SuppressLint("WrongConstant")
    fun prepare(config: VScreenSessionConfig) {
        synchronized(lock) {
            if (active) return
            val width = config.widthPx.coerceAtLeast(MIN_DIMENSION)
            val height = config.heightPx.coerceAtLeast(MIN_DIMENSION)
            sessionRotation = config.rotation
            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, MAX_IMAGES)
            imageReader = reader
            physicalWidth = width
            physicalHeight = height
            val thread = HandlerThread(PUMP_THREAD_NAME).apply { start() }
            pumpThread = thread
            pumpHandler = Handler(thread.looper)
            reader.setOnImageAvailableListener(::onImageAvailable, pumpHandler)
            active = true
            val (logicalW, logicalH) = VScreenGeometry.logicalSize(width, height, sessionRotation)
            latestFrame = VScreenFrameSnapshot(
                bitmap = null,
                frameVersion = 0L,
                capturedAtMs = 0L,
                rotation = sessionRotation,
                logicalWidth = logicalW,
                logicalHeight = logicalH
            )
            FileLogger.i(TAG, "bridge reader prepared ${width}x$height")
        }
    }

    /** 桥进程 CREATE 成功后回填显示 id。 */
    fun attachDisplay(displayId: Int) {
        this.displayId = displayId
    }

    fun release() = synchronized(lock) { releaseInternal() }

    fun captureFrame(): VScreenFrameSnapshot? = latestFrame

    val logicalWidthPx: Int
        get() = VScreenGeometry.logicalSize(physicalWidth, physicalHeight, sessionRotation).first

    val logicalHeightPx: Int
        get() = VScreenGeometry.logicalSize(physicalWidth, physicalHeight, sessionRotation).second

    private fun onImageAvailable(reader: ImageReader) {
        var image = reader.acquireLatestImage() ?: return
        try {
            val plane = image.planes.firstOrNull() ?: return
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * physicalWidth
            val bitmap = Bitmap.createBitmap(
                physicalWidth + rowPadding / pixelStride,
                physicalHeight,
                Bitmap.Config.ARGB_8888
            )
            buffer.rewind()
            bitmap.copyPixelsFromBuffer(buffer)

            val cropped = if (bitmap.width != physicalWidth) {
                Bitmap.createBitmap(bitmap, 0, 0, physicalWidth, physicalHeight).also { recycled ->
                    if (recycled != bitmap) bitmap.recycle()
                }
            } else {
                bitmap
            }

            val now = System.currentTimeMillis()
            val version = frameVersion.incrementAndGet()
            val (logicalW, logicalH) = VScreenGeometry.logicalSize(physicalWidth, physicalHeight, sessionRotation)
            latestFrame = VScreenFrameSnapshot(
                bitmap = cropped,
                frameVersion = version,
                capturedAtMs = now,
                rotation = sessionRotation,
                logicalWidth = logicalW,
                logicalHeight = logicalH
            )
        } catch (t: Throwable) {
            FileLogger.w(TAG, "bridge frame drain failed: ${t.message}")
        } finally {
            runCatching { image.close() }
        }
    }

    private fun releaseInternal() {
        active = false
        displayId = Display.INVALID_DISPLAY
        runCatching { imageReader?.close() }
        imageReader = null
        pumpHandler = null
        runCatching { pumpThread?.quitSafely() }
        pumpThread = null
        latestFrame = null
    }

    private companion object {
        const val TAG = "BridgeReaderOwner"
        const val PUMP_THREAD_NAME = "vscreen-bridge-pump"
        const val MAX_IMAGES = 2
        const val MIN_DIMENSION = 240
    }
}
