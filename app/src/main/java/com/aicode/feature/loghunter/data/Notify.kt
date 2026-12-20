package com.aicode.feature.loghunter.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.aicode.R
import org.json.JSONObject

/** 状态通知：让使用者不用进 App 也能看到「正在记录哪些应用、多少条、写到哪」。 */
object Notify {

    private const val CHANNEL = "loghunter_status"
    private const val ID = 9001
    private var lastAt = 0L

    private fun manager(ctx: Context): NotificationManager? =
        ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private fun ensure(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL, "日志猎手运行状态", NotificationManager.IMPORTANCE_LOW)
            manager(ctx)?.createNotificationChannel(ch)
        }
    }

    fun update(ctx: Context, title: String, text: String) {
        if (!notifyWanted()) return
        try {
            ensure(ctx)
            // 不绑定特定 Activity 意图：通知仅作状态展示，点击由宿主主界面统一接管；
            // 图标复用宿主应用 launcher 图标，避免依赖日志猎手自身的工作台 Activity。
            val n = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(ctx, CHANNEL)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(ctx)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setPriority(Notification.PRIORITY_LOW)
                    .build()
            }
            manager(ctx)?.notify(ID, n)
        } catch (t: Throwable) {
            // 未授予通知权限时静默失败
        }
    }

    fun cancel(ctx: Context) {
        try {
            manager(ctx)?.cancel(ID)
        } catch (_: Throwable) {
        }
    }

    private fun notifyWanted(): Boolean {
        val cfg = ConfigStore.get()
        return cfg.enabled && (cfg.defaultProfile.notifyEnabled || cfg.scopes.values.any { it.notifyEnabled })
    }

    /** Hook 进程上报状态时调用（内部做节流） */
    fun onStatus(ctx: Context, pkg: String, obj: JSONObject) {
        val now = System.currentTimeMillis()
        if (now - lastAt < 4000) return
        lastAt = now
        val alive = StatusStore.all(ctx).filter { StatusStore.alive(it.second) }
        if (alive.isEmpty()) {
            cancel(ctx)
            return
        }
        val total = alive.sumOf { it.second.optLong("total") }
        val recording = alive.count { !it.second.optBoolean("paused", false) }
        val target = alive.firstOrNull()
        val file = target?.second?.optString("file", "") ?: ""
        update(
            ctx,
            "日志猎手：${alive.size} 个应用 · $recording 个正在记录",
            "共 $total 条 · 最新文件：${file.substringAfterLast('/').ifBlank { "无" }}"
        )
    }
}
