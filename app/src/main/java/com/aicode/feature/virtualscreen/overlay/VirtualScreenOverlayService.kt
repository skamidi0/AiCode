package com.aicode.feature.virtualscreen.overlay

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.aicode.MainActivity
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.virtualscreen.domain.VirtualScreenController
import com.aicode.feature.virtualscreen.domain.VirtualScreenSettingsRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

/** AI 虚拟屏悬浮窗前台服务。 */
@AndroidEntryPoint
class VirtualScreenOverlayService : Service() {

    @Inject
    lateinit var controller: VirtualScreenController

    @Inject
    lateinit var settingsRepository: VirtualScreenSettingsRepository

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var window: VirtualScreenOverlayWindow? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        if (!startForegroundSafely()) return
        window = VirtualScreenOverlayWindow(controller).also { window ->
            window.attach()
        }
        scope.launch {
            settingsRepository.settings.collectLatest { settings ->
                window?.render(settings)
            }
        }
        scope.launch {
            controller.mirrorBitmap.collectLatest { bitmap ->
                window?.renderMirror(bitmap)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == VirtualScreenController.ACTION_STOP_SERVICE) {
            window?.detach()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        window?.detach()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        scope.cancel()
        window?.detach()
        window = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun windowManager() = getSystemService(WINDOW_SERVICE) as android.view.WindowManager

    private fun startForegroundSafely(): Boolean {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(getString(R.string.virtual_screen_notification_title))
            .setContentText(getString(R.string.virtual_screen_notification_text))
            .setContentIntent(openApp)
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
            CHANNEL_ID,
            getString(R.string.virtual_screen_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.virtual_screen_notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val TAG = "VirtualScreenOverlayService"
        const val CHANNEL_ID = "virtual_screen_overlay"
        const val NOTIFICATION_ID = 43

        fun newIntent(context: android.content.Context): Intent =
            Intent(context, VirtualScreenOverlayService::class.java)
    }
}
