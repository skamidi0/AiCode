package com.aicode.core.ui.overlay

import android.app.Service
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Color
import android.os.Build
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 手机控制（PhoneControl）的超高危险确认悬浮窗。
 *
 * 普通工具的授权由聊天输入框上方的授权面板（前台）与后台审批通知兜底；本服务专责
 * PhoneControl——无论应用在前台还是用户停留在其他页面，都以系统悬浮窗的形式弹出
 * 「拒绝 / 允许」确认，避免高风险指令在无人看管时被静默放行。
 *
 * 仅手机控制开启时由 AIEditorApp 拉起（总开关关闭时停掉，避免没开手机控制也常驻一条保活通知），
 * 有 PhoneControl 待决请求时才展示窗口，其余时间不占用屏幕资源。依赖悬浮窗权限；未授予时直接停止
 * （权限引擎会先于请求评估拒绝该调用并提示原因）；关闭总开关后该权限自然不再被用到。
 */
@AndroidEntryPoint
class OverlayApprovalService : Service() {

    @Inject
    lateinit var toolPermissionManager: ToolPermissionManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var windowManager: WindowManager? = null
    private var windowView: View? = null
    private var titleView: TextView? = null
    private var summaryView: TextView? = null
    private var currentRequest: PendingToolPermission? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundCompat()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        scope.launch {
            toolPermissionManager.pendingRequest.collect { request ->
                val isPhoneControl = request?.toolName == ToolPermissionPolicyEngine.PHONE_CONTROL_TOOL
                // 保活通知的文案跟随待决状态：没有请求时只是服务在运行，不应显示「待确认」（#535）
                updateNotification(isPhoneControl)
                if (isPhoneControl && request != null) showWindow(request) else hideWindow()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        // 总开关关闭会 stopService：挂着的确认请求跟着拒绝，避免悬浮窗消失后请求仍挂着、事后被放行
        currentRequest?.let { toolPermissionManager.resolve(it.id, PermissionChoice.REJECT) }
        hideWindow()
        scope.cancel()
        super.onDestroy()
    }

    private fun showWindow(request: PendingToolPermission) {
        if (windowView == null) {
            buildWindow()
        }
        currentRequest = request
        titleView?.text = request.title
        summaryView?.text = request.summary
        windowView?.let { view ->
            if (view.parent == null) {
                windowManager?.addView(view, buildParams())
            }
        }
    }

    private fun hideWindow() {
        currentRequest = null
        windowView?.let { view -> runCatching { windowManager?.removeView(view) } }
        windowView = null
        titleView = null
        summaryView = null
    }

    private fun buildWindow() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            elevation = dp(16).toFloat()
            background = GradientDrawable().apply {
                setColor(0xF2FFFFFF.toInt())
                cornerRadius = dp(20).toFloat()
            }
        }
        val title = TextView(this).apply {
            textSize = 16f
            setTextColor(0xFF111827.toInt())
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        val summary = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFF4B5563.toInt())
            maxLines = Int.MAX_VALUE
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        val summaryScroll = ScrollView(this).apply {
            addView(summary, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        buttons.addView(buildActionButton(getString(R.string.notification_approval_action_reject), 0xFFDC2626.toInt()) {
            resolve(PermissionChoice.REJECT)
        })
        buttons.addView(buildActionButton(getString(R.string.notification_approval_action_allow), 0xFF2563EB.toInt()) {
            resolve(PermissionChoice.ONCE)
        })

        root.addView(title)
        root.addView(
            summaryScroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply {
                    topMargin = dp(6)
                    height = (resources.displayMetrics.heightPixels * 0.5f).toInt()
                }
        )
        root.addView(buttons)

        titleView = title
        summaryView = summary
        windowView = root
    }

    private fun buildActionButton(text: String, color: Int, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            setTextColor(color)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { onClick() }
        }

    private fun resolve(choice: PermissionChoice) {
        val request = currentRequest ?: return
        toolPermissionManager.resolve(request.id, choice)
        hideWindow()
    }

    private fun buildParams(): WindowManager.LayoutParams {
        val params = WindowManager.LayoutParams(
            resources.displayMetrics.widthPixels - dp(32),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(24)
        }
        return params
    }

    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
            )
        }
        runCatching { startForeground(NOTIFICATION_ID, buildNotification(pending = false)) }
            .onFailure {
                FileLogger.w(TAG, "startForeground 失败", it)
                // 失败必须自己停，否则 5 秒内未成功 startForeground 会被系统杀进程并视为异常
                stopSelf()
            }
    }

    /** 前台服务的保活通知：待决时说明有待确认操作，否则只说明服务在运行。 */
    private fun buildNotification(pending: Boolean): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(
                getString(if (pending) R.string.overlay_approval_notification else R.string.overlay_service_running)
            )
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    private fun updateNotification(pending: Boolean) {
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(pending))
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "OverlayApprovalService"
        private const val CHANNEL_ID = "approval_overlay"
        private const val NOTIFICATION_ID = 11
    }
}
