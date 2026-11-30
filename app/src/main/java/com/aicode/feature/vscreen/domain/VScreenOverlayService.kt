package com.aicode.feature.vscreen.domain

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.aicode.MainActivity
import com.aicode.R
import com.aicode.core.util.FileLogger
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import androidx.compose.runtime.collectAsState

/**
 * 虚拟屏悬浮窗服务。
 *
 * 窗口可拖动、可缩为侧边图标、可切换全屏；红色停止按钮只终止当前 AI 动作，不关闭后台屏。
 */
@AndroidEntryPoint
class VScreenOverlayService : Service() {

    @Inject
    lateinit var repository: VScreenRepository

    private var windowManager: WindowManager? = null
    private var overlayView: ComposeView? = null
    private var overlayOwner: OverlayOwner? = null
    private var minimized = false
    private var fullscreen = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        attachOverlay()
        startForegroundSafely()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CLOSE) {
            detachOverlay()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        detachOverlay()
        overlayOwner?.destroy()
        overlayOwner = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun attachOverlay() {
        if (overlayView != null) return
        val density = resources.displayMetrics.density
        val params = WindowManager.LayoutParams(
            if (fullscreen) WindowManager.LayoutParams.MATCH_PARENT else (320 * density).toInt(),
            if (fullscreen) WindowManager.LayoutParams.MATCH_PARENT else (280 * density).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            x = 24
            y = 120
        }

        val owner = OverlayOwner().also { overlayOwner = it }
        val view = ComposeView(this).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setContent {
                val state by repository.state.collectAsState()
                val frame = repository.frameBuffer().previewFrame
                var minimize by remember { mutableStateOf(false) }
                var full by remember { mutableStateOf(false) }

                if (minimize) {
                    MiniOverlay(
                        title = state.focusedText.ifBlank { state.message.ifBlank { "虚拟屏" } },
                        onExpand = { minimize = false }
                    )
                } else {
                    PanelOverlay(
                        state = state,
                        frame = frame,
                        fullscreen = full,
                        onFullscreenToggle = {
                            full = !full
                            fullscreen = full
                            updateWindowSize(params, density)
                        },
                        onMinimize = { minimize = true; minimized = true },
                        onStop = repository::stopActions
                    )
                }
            }
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (startX + (event.rawX - downX)).toInt()
                    params.y = (startY + (event.rawY - downY)).toInt()
                    windowManager?.updateViewLayout(view, params)
                }
            }
            true
        }
        overlayView = view
        windowManager?.addView(view, params)
    }

    private fun updateWindowSize(params: WindowManager.LayoutParams, density: Float) {
        params.width = if (fullscreen) WindowManager.LayoutParams.MATCH_PARENT else (320 * density).toInt()
        params.height = if (fullscreen) WindowManager.LayoutParams.MATCH_PARENT else (280 * density).toInt()
        windowManager?.updateViewLayout(overlayView, params)
    }

    private fun detachOverlay() {
        overlayView?.let { runCatching { windowManager?.removeView(it) } }
        overlayView = null
    }

    private fun startForegroundSafely(): Boolean {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )
        val close = PendingIntent.getService(
            this, 1,
            Intent(this, VScreenOverlayService::class.java).setAction(ACTION_CLOSE),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(getString(R.string.vscreen_overlay_title))
            .setContentText(getString(R.string.vscreen_overlay_text))
            .setContentIntent(openApp)
            .addAction(0, getString(R.string.vscreen_overlay_close), close)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        return runCatching { startForeground(NOTIFICATION_ID, notification) }
            .onFailure { FileLogger.e(TAG, "startForeground failed", it); stopSelf() }
            .isSuccess
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID, getString(R.string.vscreen_overlay_title), NotificationManager.IMPORTANCE_LOW
        ).apply { description = getString(R.string.vscreen_overlay_text); setShowBadge(false) }
        manager.createNotificationChannel(channel)
    }

    @Composable
    private fun PanelOverlay(
        state: VScreenUiState,
        frame: android.graphics.Bitmap?,
        fullscreen: Boolean,
        onFullscreenToggle: () -> Unit,
        onMinimize: () -> Unit,
        onStop: () -> Unit
    ) {
        Column(
            modifier = Modifier
                .background(MaterialTheme.colorScheme.surface)
                .padding(12.dp)
                .let { if (fullscreen) it.fillMaxSize() else it.width(320.dp) },
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "AI 虚拟屏",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Row {
                    TextButton(onClick = onFullscreenToggle) { Text(if (fullscreen) "缩小" else "全屏") }
                    TextButton(onClick = onMinimize) { Text("图标") }
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            ) {
                if (frame != null) {
                    Image(
                        bitmap = frame.asImageBitmap(),
                        contentDescription = "虚拟屏镜像",
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Text(
                        text = state.message.ifBlank { "等待镜像帧" },
                        modifier = Modifier.align(Alignment.Center),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = state.focusedText.ifBlank { "未检测到焦点应用" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = onStop) {
                    Text("停止", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }

    @Composable
    private fun MiniOverlay(title: String, onExpand: () -> Unit) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .background(MaterialTheme.colorScheme.primary)
                .clickable { onExpand() },
            contentAlignment = Alignment.Center
        ) {
            Text(title.take(4), color = MaterialTheme.colorScheme.onPrimary)
        }
    }

    private class OverlayOwner : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
        private val registry = LifecycleRegistry(this)
        private val savedStateController = SavedStateRegistryController.create(this)
        private val store = ViewModelStore()

        init {
            savedStateController.performRestore(null)
            registry.currentState = Lifecycle.State.RESUMED
        }

        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
        override val viewModelStore: ViewModelStore get() = store

        fun destroy() {
            registry.currentState = Lifecycle.State.DESTROYED
            store.clear()
        }
    }

    private companion object {
        const val TAG = "VScreenOverlayService"
        const val CHANNEL_ID = "vscreen_overlay"
        const val NOTIFICATION_ID = 47
        const val ACTION_CLOSE = "com.aicode.action.CLOSE_VSCREEN_OVERLAY"
    }
}
