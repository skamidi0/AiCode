package com.aicode.feature.vscreen.domain

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.root.domain.RootShell
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** 虚拟屏操作结果。 */
sealed class VScreenResult {
    data class Ok(val text: String, val image: Bitmap? = null) : VScreenResult()
    data class Fail(val message: String, val code: String) : VScreenResult()
}

/**
 * 虚拟屏生命周期与镜像帧管理。
 *
 * 第一版在 App 进程持有 ImageReader Surface 与 VirtualDisplay；特权通道只负责执行 am/input 命令。
 * 帧泵常驻运行，避免 Surface 无消费者导致副屏黑屏。
 */
@Singleton
class VScreenRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsRepository: VScreenSettingsRepository,
    private val shizukuManager: ShizukuManager
) {
    private val _state = MutableStateFlow(VScreenUiState())
    val state: StateFlow<VScreenUiState> = _state.asStateFlow()

    private val frames = VScreenFrameBuffer()
    private var imageReader: android.media.ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var pumpThread: HandlerThread? = null
    private var pumpHandler: Handler? = null

    @Volatile
    private var actionCancelled = false

    private val displayManager: DisplayManager?
        get() = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager

    fun frameBuffer(): VScreenFrameBuffer = frames

    fun stopActions() {
        actionCancelled = true
        _state.value = _state.value.copy(stopped = true)
    }

    private fun resetCancel() {
        actionCancelled = false
        _state.value = _state.value.copy(stopped = false)
    }

    suspend fun start(): VScreenResult {
        resetCancel()
        val settings = settingsRepository.current()
        if (!settings.enabled) {
            return VScreenResult.Fail("虚拟屏未开启：请先在设置页打开虚拟屏开关", "VSCREEN_DISABLED")
        }
        val channelError = channelReadyError()
        if (channelError != null) return VScreenResult.Fail(channelError, "CHANNEL_NOT_READY")

        val reader = ensureReader() ?: return VScreenResult.Fail("无法创建 ImageReader 镜像帧缓冲", "READER_FAILED")
        val display = ensureDisplay(reader.surface)
            ?: return VScreenResult.Fail("无法创建后台 VirtualDisplay", "DISPLAY_FAILED")

        _state.value = VScreenUiState(
            active = true,
            displayId = display.display.displayId,
            width = state.value.width,
            height = state.value.height,
            channel = settings.channel.name,
            message = "虚拟屏已创建，等待启动应用"
        )
        FileLogger.i(TAG, "virtual display started id=${display.display.displayId}")
        return VScreenResult.Ok("虚拟屏已创建，displayId=${display.display.displayId}")
    }

    suspend fun launchApp(packageName: String, activity: String?): VScreenResult {
        val ready = ensureReady()
        if (ready is VScreenResult.Fail) return ready
        resetCancel()

        val component = activity?.takeIf { it.isNotBlank() }?.let { "$packageName/$it" } ?: packageName
        val command = buildString {
            append("am start -W --display ").append(_state.value.displayId)
            append(" -f 0x18000000 -n ").append(component)
        }
        val (output, exitCode) = exec(command, 15_000L)
        val focus = execFocus()
        _state.value = _state.value.copy(
            packageName = packageName,
            activity = activity.orEmpty(),
            focusedText = focus,
            message = if (exitCode == 0) "应用已启动到虚拟屏" else "启动返回码 $exitCode"
        )
        return if (exitCode == 0) {
            VScreenResult.Ok("已启动 $component\n$output")
        } else {
            VScreenResult.Fail("启动失败：$output", "LAUNCH_FAILED")
        }
    }

    suspend fun tap(x: Int, y: Int): VScreenResult {
        val ready = ensureReady(); if (ready is VScreenResult.Fail) return ready
        resetCancel()
        val (output, code) = exec("input -d ${displayId()} tap $x $y", 8_000L)
        return if (code == 0) VScreenResult.Ok("点击 ($x, $y)") else VScreenResult.Fail("点击失败：$output", "INPUT_FAILED")
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): VScreenResult {
        val ready = ensureReady(); if (ready is VScreenResult.Fail) return ready
        resetCancel()
        val duration = durationMs.coerceIn(1, 10_000)
        val (output, code) = exec("input -d ${displayId()} swipe $x1 $y1 $x2 $y2 $duration", 8_000L)
        return if (code == 0) VScreenResult.Ok("滑动 ($x1,$y1) → ($x2,$y2)") else VScreenResult.Fail("滑动失败：$output", "INPUT_FAILED")
    }

    suspend fun pressKey(keyCode: Int): VScreenResult {
        val ready = ensureReady(); if (ready is VScreenResult.Fail) return ready
        resetCancel()
        val (output, code) = exec("input -d ${displayId()} keyevent $keyCode", 8_000L)
        return if (code == 0) VScreenResult.Ok("按键 $keyCode") else VScreenResult.Fail("按键失败：$output", "INPUT_FAILED")
    }

    suspend fun inputText(text: String): VScreenResult {
        val ready = ensureReady(); if (ready is VScreenResult.Fail) return ready
        resetCancel()
        val escaped = text.replace("\"", "\\\"").replace("\n", "\\n")
        val (output, code) = exec("input -d ${displayId()} text \"$escaped\"", 8_000L)
        return if (code == 0) VScreenResult.Ok("输入文本") else VScreenResult.Fail("文本输入失败：$output", "INPUT_FAILED")
    }

    suspend fun screenshot(): VScreenResult {
        val ready = ensureReady(); if (ready is VScreenResult.Fail) return ready
        val bitmap = frames.fullFrame ?: frames.previewFrame
            ?: return VScreenResult.Fail("镜像帧尚未就绪，暂不能截图", "FRAME_NOT_READY")
        return VScreenResult.Ok("已截取虚拟屏画面", bitmap)
    }

    suspend fun release() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        frames.clear()
        pumpThread?.quitSafely()
        pumpThread = null
        pumpHandler = null
        _state.value = VScreenUiState(message = "虚拟屏已释放")
    }

    fun openOverlay() {
        val intent = Intent(context, VScreenOverlayService::class.java)
        context.startForegroundService(intent)
    }

    private fun ensureReader(): android.media.ImageReader? {
        imageReader?.let { return it }
        val reader = android.media.ImageReader.newInstance(
            _state.value.width,
            _state.value.height,
            PixelFormat.RGBA_8888,
            3
        )
        pumpThread = HandlerThread("vscreen-pump").also { it.start() }
        pumpHandler = Handler(pumpThread!!.looper)
        reader.setOnImageAvailableListener({ readerInner ->
            runCatching {
                val image = readerInner.acquireLatestImage() ?: return@runCatching
                val plane = image.planes[0]
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride.coerceAtLeast(1)
                val rowPixels = rowStride / pixelStride
                val scratch = Bitmap.createBitmap(
                    rowPixels,
                    _state.value.height,
                    Bitmap.Config.ARGB_8888
                )
                val buffer = plane.buffer
                buffer.rewind()
                scratch.copyPixelsFromBuffer(buffer)
                val bitmap = Bitmap.createBitmap(
                    scratch, 0, 0, _state.value.width, _state.value.height
                )
                scratch.recycle()
                image.close()
                val preview = Bitmap.createScaledBitmap(bitmap, 270, 480, true)
                frames.setFrames(bitmap, preview)
                _state.value = _state.value.copy(frameAvailable = true)
            }.onFailure { FileLogger.w(TAG, "frame pump failed", it) }
        }, pumpHandler)
        imageReader = reader
        return reader
    }

    private fun ensureDisplay(surface: Surface): VirtualDisplay? {
        virtualDisplay?.let { return it }
        val flags = (DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
        virtualDisplay = displayManager?.createVirtualDisplay(
            "AiCode-VScreen",
            _state.value.width,
            _state.value.height,
            320,
            surface,
            flags
        )
        return virtualDisplay
    }

    private suspend fun ensureReady(): VScreenResult? {
        if (!settingsRepository.current().enabled) {
            return VScreenResult.Fail("虚拟屏未开启", "VSCREEN_DISABLED")
        }
        val channelError = channelReadyError()
        if (channelError != null) return VScreenResult.Fail(channelError, "CHANNEL_NOT_READY")
        if (!_state.value.isReady) return VScreenResult.Fail("虚拟屏尚未启动，请先执行 start", "NOT_STARTED")
        return null
    }

    private fun displayId(): Int = _state.value.displayId

    private suspend fun exec(command: String, timeoutMs: Long): Pair<String, Int> {
        return when (settingsRepository.current().channel) {
            VScreenChannel.SHIZUKU -> {
                val result = shizukuManager.runCommand(command, timeoutMs)
                result.output to result.exitCode
            }
            VScreenChannel.ROOT -> {
                val result = RootShell.run(command, timeoutMs)
                result.output to result.exitCode
            }
        }
    }

    private suspend fun channelReadyError(): String? {
        return when (settingsRepository.current().channel) {
            VScreenChannel.SHIZUKU -> if (shizukuManager.state.value == ShizukuState.READY) null else "Shizuku 未就绪，请先在应用权限页授权"
            VScreenChannel.ROOT -> {
                val status = RootShell.lastKnownStatus() ?: RootShell.detect()
                if (status.ready) null else "Root 未就绪：${status.detail.ifBlank { "设备未获得 uid 0" }}"
            }
        }
    }

    private suspend fun execFocus(): String {
        val (output, _) = exec("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", 5_000L)
        return output.trim().lines().firstOrNull { it.isNotBlank() }.orEmpty()
    }

    private companion object {
        const val TAG = "VScreenRepository"
    }
}
