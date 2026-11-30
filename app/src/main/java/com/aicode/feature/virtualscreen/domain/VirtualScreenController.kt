package com.aicode.feature.virtualscreen.domain

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import com.aicode.core.util.FileLogger
import com.aicode.feature.virtualscreen.overlay.VirtualScreenOverlayService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/** 虚拟屏生命周期、镜像帧与悬浮窗状态控制器。 */
@Singleton
class VirtualScreenController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsRepository: VirtualScreenSettingsRepository
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val _mirrorBitmap = MutableStateFlow<Bitmap?>(null)
    val mirrorBitmap: StateFlow<Bitmap?> = _mirrorBitmap.asStateFlow()

    val state: VirtualScreenSettings get() = settingsRepository.current()

    fun overlayContext(): Context = context

    fun setEnabled(enabled: Boolean) {
        settingsRepository.update { it.copy(enabled = enabled, stopRequested = false) }
        if (enabled) {
            ensureDisplay()
            startOverlayService()
        } else {
            releaseDisplay()
            stopOverlayService()
        }
    }

    fun showOverlay() {
        settingsRepository.update { it.copy(minimized = false, edgeHidden = false) }
        startOverlayService()
    }

    fun hideOverlay() {
        settingsRepository.update { it.copy(minimized = true, edgeHidden = false) }
    }

    fun setShizukuChannel(enabled: Boolean) = settingsRepository.update { it.copy(shizukuChannel = enabled) }

    fun setRootChannel(enabled: Boolean) = settingsRepository.update { it.copy(rootChannel = enabled) }

    fun setSize(widthDp: Int, heightDp: Int) {
        settingsRepository.update { current ->
            current.copy(
                widthDp = widthDp.coerceIn(VirtualScreenSettingsRepository.MIN_WIDTH_DP, VirtualScreenSettingsRepository.MAX_WIDTH_DP),
                heightDp = heightDp.coerceIn(VirtualScreenSettingsRepository.MIN_HEIGHT_DP, VirtualScreenSettingsRepository.MAX_HEIGHT_DP)
            )
        }
        if (state.enabled) {
            releaseDisplay()
            ensureDisplay()
        }
    }

    fun setPosition(x: Int, y: Int) = settingsRepository.update { it.copy(overlayX = x, overlayY = y) }

    fun setMinimized(minimized: Boolean) = settingsRepository.update { it.copy(minimized = minimized, edgeHidden = false) }

    fun setEdgeHidden(hidden: Boolean) = settingsRepository.update { it.copy(edgeHidden = hidden, minimized = hidden) }

    fun reportAction(label: String, detail: String) = settingsRepository.update {
        it.copy(lastAction = label, lastDetail = detail.take(MAX_DETAIL_LENGTH))
    }

    fun requestStop() = settingsRepository.update { it.copy(stopRequested = true) }

    fun clearStop() = settingsRepository.update { it.copy(stopRequested = false) }

    fun saveMirrorSnapshot(fileName: String): String? {
        val bitmap = _mirrorBitmap.value ?: return null
        val dir = File(context.filesDir, "virtualscreen").apply { mkdirs() }
        val safeName = fileName.substringAfterLast('/').ifBlank {
            "snapshot-${System.currentTimeMillis()}.png"
        }
        val file = File(dir, safeName)
        file.outputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        }
        return file.absolutePath
    }

    fun ensureDisplay() {
        if (virtualDisplay != null) return
        val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val metrics = context.resources.displayMetrics
        val width = px(state.widthDp)
        val height = px(state.heightDp)
        createMirror(width, height)

        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
        virtualDisplay = manager.createVirtualDisplay(
            "AiCode-VirtualScreen",
            width,
            height,
            metrics.densityDpi,
            imageReader?.surface,
            flags,
            null,
            mainHandler
        )
        virtualDisplay?.let { display ->
            val logicalDisplay = display.display
            settingsRepository.update { it.copy(displayId = logicalDisplay.displayId) }
            FileLogger.i(TAG, "virtual display created: ${logicalDisplay.displayId} ${width}x${height}")
        } ?: FileLogger.e(TAG, "virtual display creation returned null")
    }

    fun releaseDisplay() {
        virtualDisplay?.release()
        virtualDisplay = null
        releaseMirror()
        settingsRepository.update { it.copy(displayId = -1) }
    }

    private fun px(dp: Int): Int = (dp * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)

    private fun createMirror(width: Int, height: Int) {
        releaseMirror()
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, MIRROR_BUFFER_COUNT)
        reader.setOnImageAvailableListener({ available ->
            val image = available.acquireLatestImage() ?: return@setOnImageAvailableListener
            val bitmap = imageToBitmap(image, width, height)
            image.close()
            if (bitmap != null) _mirrorBitmap.value = bitmap
        }, mainHandler)
        imageReader = reader
    }

    private fun releaseMirror() {
        imageReader?.close()
        imageReader = null
        _mirrorBitmap.value = null
    }

    private fun imageToBitmap(image: android.media.Image, requestedWidth: Int, requestedHeight: Int): Bitmap? {
        return runCatching {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * requestedWidth
            val paddedWidth = requestedWidth + rowPadding / pixelStride
            val raw = Bitmap.createBitmap(paddedWidth, requestedHeight, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            raw.copyPixelsFromBuffer(buffer)
            if (raw.width == requestedWidth) raw else Bitmap.createBitmap(raw, 0, 0, requestedWidth, requestedHeight)
        }.getOrElse {
            FileLogger.e(TAG, "mirror frame conversion failed", it)
            null
        }
    }

    private fun startOverlayService() {
        val intent = VirtualScreenOverlayService.newIntent(context)
        context.startForegroundService(intent)
    }

    private fun stopOverlayService() {
        context.stopService(VirtualScreenOverlayService.newIntent(context))
    }

    companion object {
        const val ACTION_STOP_SERVICE = "com.aicode.virtualscreen.action.STOP"
        private const val TAG = "VirtualScreenController"
        private const val MAX_DETAIL_LENGTH = 400
        private const val MIRROR_BUFFER_COUNT = 2
    }
}
