package com.aicode.feature.vscreen.backend

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import com.aicode.core.util.FileLogger
import com.aicode.feature.vscreen.domain.VScreenGeometry
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** 虚拟显示创建结果；失败时 [displayId] 为 -1，诊断信息见 [diagnostics]。 */
data class DisplayCreateResult(
    val ok: Boolean,
    val displayId: Int,
    val physicalWidth: Int,
    val physicalHeight: Int,
    val diagnostics: Map<String, String>,
    val code: String,
    val message: String
)

/**
 * 进程内虚拟显示与帧泵骨架（Phase 1）。
 *
 * 职责：
 * - 基于 [DisplayManager] 创建 [VirtualDisplay]：API 28+ 使用 [VirtualDisplayConfig]，
 *   低于 28 回退旧版 `createVirtualDisplay` 重载；
 * - Surface 来自常驻 [ImageReader]；专用 [HandlerThread] 持续排空帧队列，
 *   预览降帧只降低 UI 分发节奏，绝不停止帧泵，避免 Producer 队列堵塞导致 Display 休眠；
 * - 只保留最新 Bitmap 与帧元信息（frameVersion / capturedAtMs / rotation / 逻辑宽高），
 *   不堆积历史帧；frameVersion 与 capturedAtMs 仅在快照实际派发时更新；
 * - 旋转与 Letterbox 坐标映射委托给纯函数 [VScreenGeometry]。
 *
 * 本类不具备 Root / Shizuku 特权：进程内 Display 在普通权限设备上可能被系统限制，
 * 失败路径记录错误码与诊断信息并释放资源，不向上层伪造成功。
 */
@Singleton
class InProcessDisplayOwner @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val lock = Any()

    private var display: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var pumpThread: HandlerThread? = null
    private var pumpHandler: Handler? = null

    private val frameVersion = AtomicLong(0L)
    @Volatile private var latestFrame: VScreenFrameSnapshot? = null
    @Volatile private var physicalWidth: Int = 0
    @Volatile private var physicalHeight: Int = 0
    @Volatile private var sessionRotation: Int = 0

    @Volatile var displayId: Int = Display.INVALID_DISPLAY
        private set
    @Volatile var lastErrorCode: String? = null
        private set
    @Volatile var diagnostics: Map<String, String> = emptyMap()
        private set
    @Volatile var active: Boolean = false
        private set

    /** 预览帧率剖面：true 展开态高帧率；false 收起态低帧率。帧泵在两种剖面下都持续运行。 */
    @Volatile private var expanded: Boolean = true
    @Volatile private var lastDispatchAtMs: Long = 0L

    private val frameCallback = object : VirtualDisplay.Callback() {
        override fun onStopped() {
            FileLogger.w(TAG, "virtual display stopped displayId=$displayId")
            lastErrorCode = BackendResult.CODE_DISPLAY_REJECTED
            releaseInternal()
        }

        override fun onPaused() {
            FileLogger.d(TAG, "virtual display paused displayId=$displayId")
        }

        override fun onResumed() {
            FileLogger.d(TAG, "virtual display resumed displayId=$displayId")
        }
    }

    /** 创建虚拟显示与 ImageReader；重复调用前必须先 [release]。 */
    @SuppressLint("WrongConstant")
    fun create(config: VScreenSessionConfig): DisplayCreateResult {
        synchronized(lock) {
            if (active) {
                return DisplayCreateResult(
                    ok = false,
                    displayId = displayId,
                    physicalWidth = physicalWidth,
                    physicalHeight = physicalHeight,
                    diagnostics = diagnostics,
                    code = BackendResult.CODE_DISPLAY_REJECTED,
                    message = "已有会话虚拟显示处于活动状态，请先释放。"
                )
            }

            val width = config.widthPx.coerceAtLeast(MIN_DIMENSION)
            val height = config.heightPx.coerceAtLeast(MIN_DIMENSION)
            val density = config.densityDpi.coerceAtLeast(MIN_DENSITY)
            sessionRotation = config.rotation

            val diag = mutableMapOf<String, String>()
            diag["apiLevel"] = Build.VERSION.SDK_INT.toString()
            diag["device"] = Build.DEVICE ?: "unknown"
            diag["frameFormat"] = "RGBA_8888"

            return try {
                val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, MAX_IMAGES)
                imageReader = reader
                physicalWidth = width
                physicalHeight = height

                val thread = HandlerThread(PUMP_THREAD_NAME).apply { start() }
                pumpThread = thread
                pumpHandler = Handler(thread.looper)
                reader.setOnImageAvailableListener(::onImageAvailable, pumpHandler)

                val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                val flags = composeFlags(diag)

                val created = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val displayConfig = android.hardware.display.VirtualDisplayConfig.Builder(
                        DISPLAY_NAME, width, height, density
                    )
                        .setFlags(flags)
                        .setSurface(reader.surface)
                        .build()
                    dm.createVirtualDisplay(displayConfig)
                } else {
                    @Suppress("DEPRECATION")
                    dm.createVirtualDisplay(
                        DISPLAY_NAME,
                        width,
                        height,
                        density,
                        reader.surface,
                        flags,
                        frameCallback,
                        pumpHandler
                    )
                }

                if (created == null) {
                    lastErrorCode = BackendResult.CODE_DISPLAY_REJECTED
                    releaseInternal()
                    DisplayCreateResult(
                        ok = false, displayId = Display.INVALID_DISPLAY,
                        physicalWidth = width, physicalHeight = height,
                        diagnostics = diag,
                        code = BackendResult.CODE_DISPLAY_REJECTED,
                        message = "系统未返回虚拟显示实例。"
                    )
                } else {
                    display = created
                    displayId = created.display.displayId
                    active = true
                    diagnostics = diag + ("displayId" to displayId.toString())
                    lastErrorCode = null
                    val (logicalW, logicalH) = VScreenGeometry.logicalSize(width, height, sessionRotation)
                    FileLogger.i(TAG, "virtual display created id=$displayId ${width}x$height density=$density")
                    DisplayCreateResult(
                        ok = true,
                        displayId = displayId,
                        physicalWidth = width,
                        physicalHeight = height,
                        diagnostics = diagnostics,
                        code = BackendResult.CODE_OK,
                        message = "虚拟显示已创建。"
                    ).also {
                        latestFrame = VScreenFrameSnapshot(
                            bitmap = null,
                            frameVersion = 0L,
                            capturedAtMs = 0L,
                            rotation = sessionRotation,
                            logicalWidth = logicalW,
                            logicalHeight = logicalH
                        )
                    }
                }
            } catch (t: Throwable) {
                FileLogger.e(TAG, "create virtual display failed", t)
                val trustedDenied = t is SecurityException ||
                    t.message?.contains("ADD_TRUSTED_DISPLAY", ignoreCase = true) == true
                val errorCode = if (trustedDenied) {
                    BackendResult.CODE_TRUSTED_DISPLAY_DENIED
                } else {
                    BackendResult.CODE_UNAVAILABLE
                }
                diag["trustedDisplayDenied"] = trustedDenied.toString()
                diag["deniedPermission"] = "ADD_TRUSTED_DISPLAY"
                lastErrorCode = errorCode
                releaseInternal()
                DisplayCreateResult(
                    ok = false,
                    displayId = Display.INVALID_DISPLAY,
                    physicalWidth = width,
                    physicalHeight = height,
                    diagnostics = diag,
                    code = errorCode,
                    message = if (trustedDenied) {
                        "普通应用进程缺少 ADD_TRUSTED_DISPLAY，系统拒绝创建受信任虚拟显示；需由 Root/Shell 特权常驻桥创建。"
                    } else {
                        t.message ?: "虚拟显示创建异常。"
                    }
                )
            }
        }
    }

    /** 释放虚拟显示、ImageReader 与帧线程；可重复调用。 */
    fun release() = synchronized(lock) { releaseInternal() }

    /** 取最新帧快照；无帧时返回 null（会话未建立或尚未收到第一帧）。 */
    fun captureFrame(): VScreenFrameSnapshot? = latestFrame

    /** 设置预览帧率剖面；不停止帧泵。 */
    fun setFrameProfile(isExpanded: Boolean) {
        expanded = isExpanded
    }

    /** 当前虚拟显示的逻辑宽度（px，输入坐标系）；旋转互换由 [VScreenGeometry.logicalSize] 计算。 */
    val logicalWidthPx: Int
        get() = VScreenGeometry.logicalSize(physicalWidth, physicalHeight, sessionRotation).first

    /** 当前虚拟显示的逻辑高度（px，输入坐标系）。 */
    val logicalHeightPx: Int
        get() = VScreenGeometry.logicalSize(physicalWidth, physicalHeight, sessionRotation).second

    /** 物理帧坐标 → 输入逻辑坐标（委托纯函数映射）。 */
    fun frameToInput(x: Float, y: Float, viewWidth: Int, viewHeight: Int) =
        VScreenGeometry.frameToInput(
            x, y, physicalWidth, physicalHeight, viewWidth, viewHeight, sessionRotation
        )

    /** 输入逻辑坐标 → 物理帧坐标（委托纯函数映射）。 */
    fun inputToFrame(x: Float, y: Float, viewWidth: Int, viewHeight: Int) =
        VScreenGeometry.inputToFrame(
            x, y, physicalWidth, physicalHeight, viewWidth, viewHeight, sessionRotation
        )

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

            // 节流只降低快照分发节奏；ImageReader 回调与 acquireLatestImage 仍在每帧执行，
            // 帧泵不会被收起态间隔停住。首帧（latestFrame.bitmap == null）无条件派发；
            // 被节流跳过的新帧不进入历史队列，下一次派发时只替换当前最新快照。frameVersion
            // 与 capturedAtMs 只随实际派发更新，跳过帧沿用已有快照版本与时间戳。
            val now = System.currentTimeMillis()
            val minIntervalMs = if (expanded) FRAME_INTERVAL_EXPANDED_MS else FRAME_INTERVAL_COLLAPSED_MS
            val shouldDispatch = now - lastDispatchAtMs >= minIntervalMs || latestFrame?.bitmap == null
            if (shouldDispatch) {
                lastDispatchAtMs = now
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
            } else {
                cropped.recycle()
            }
        } catch (t: Throwable) {
            FileLogger.w(TAG, "frame drain failed: ${t.message}")
        } finally {
            runCatching { image.close() }
        }
    }

    private fun composeFlags(diag: MutableMap<String, String>): Int {
        var flags = 0
        flags = flags or DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
        diag["flagPublic"] = "true"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags = flags or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            diag["flagOwnContentOnly"] = "true"
        }
        // 下列标志在普通应用进程内通常不会被系统授予可信触摸/焦点；保留声明仅用于诊断与特权后端复用。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            flags = flags or 0x00000040 // VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
            flags = flags or 0x00000400 // VIRTUAL_DISPLAY_FLAG_TRUSTED
            flags = flags or 0x00000800 // VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP
            flags = flags or 0x00001000 // VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED
            flags = flags or 0x00002000 // VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED
            flags = flags or 0x00004000 // VIRTUAL_DISPLAY_FLAG_OWN_FOCUS
            flags = flags or 0x00010000 // VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED
            diag["flagPrivilegedRequested"] = "true"
        }
        diag["flagTotal"] = flags.toString()
        return flags
    }

    private fun releaseInternal() {
        active = false
        runCatching { display?.release() }
        display = null
        displayId = Display.INVALID_DISPLAY
        runCatching { imageReader?.close() }
        imageReader = null
        pumpHandler = null
        runCatching { pumpThread?.quitSafely() }
        pumpThread = null
        latestFrame = null
    }

    private companion object {
        const val TAG = "VScreenDisplayOwner"
        const val DISPLAY_NAME = "aicode-vscreen"
        const val PUMP_THREAD_NAME = "vscreen-frame-pump"
        const val MAX_IMAGES = 2
        const val MIN_DIMENSION = 240
        const val MIN_DENSITY = 120
        const val FRAME_INTERVAL_EXPANDED_MS = 16L
        const val FRAME_INTERVAL_COLLAPSED_MS = 60L
    }
}
