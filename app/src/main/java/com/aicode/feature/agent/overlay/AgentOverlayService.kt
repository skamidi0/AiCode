package com.aicode.feature.agent.overlay

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.aicode.MainActivity
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.presentation.notification.AgentApprovalActionReceiver
import com.aicode.feature.phonecontrol.data.PhoneControlSettings
import com.aicode.feature.phonecontrol.data.PhoneControlSettingsRepository
import com.aicode.feature.phonecontrol.domain.PhoneControlStatus
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Agent 进度/审批悬浮窗。
 *
 * 只展示现有 Agent 运行状态和待审批摘要；审批操作仍回到主 App 的 Compose 面板完成，
 * 提问类事项需要输入内容，不适合在原生浮窗里重复实现。
 */
@AndroidEntryPoint
class AgentOverlayService : Service() {

    @Inject
    lateinit var settingsRepository: PhoneControlSettingsRepository

    @Inject
    lateinit var agentStatus: AgentOverlayStatus

    @Inject
    lateinit var phoneStatus: PhoneControlStatus

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private val windowManager: WindowManager by lazy { getSystemService(WINDOW_SERVICE) as WindowManager }

    private var ballView: TextView? = null
    private var panelView: LinearLayout? = null
    private var panelTitle: TextView? = null
    private var panelSubtitle: TextView? = null
    private var panelStatus: TextView? = null
    private var panelStatusContainer: LinearLayout? = null
    private val expandedEntryIds = mutableSetOf<String>()
    private var panelPending: TextView? = null
    private var panelPhone: TextView? = null
    private var panelApprovalRow: LinearLayout? = null
    private var panelAllowButton: TextView? = null
    private var panelRejectButton: TextView? = null
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var initialX = 0
    private var initialY = 0
    private var dragging = false
    private var panelTouchStartX = 0f
    private var panelTouchStartY = 0f
    private var panelInitialX = 0
    private var panelInitialY = 0
    private var panelDragging = false
    private var lastDragUpTime = 0L
    private var expanded = false
    private var foreground = true
    private var settingsLoaded = false
    private var currentSettings = PhoneControlSettings()
    private var topInsetPx = 0

    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            foreground = true
            applyVisibility()
        }

        override fun onStop(owner: LifecycleOwner) {
            foreground = false
            applyVisibility()
        }
    }

    override fun onCreate() {
        super.onCreate()
        topInsetPx = statusBarHeightPx()
        createChannel()
        currentSettings = settingsRepository.snapshot
        settingsLoaded = currentSettings != PhoneControlSettings()
        refreshForegroundState()
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
        if (!startForegroundSafely()) return

        scope.launch {
            settingsRepository.settingsFlow.collectLatest { settings ->
                currentSettings = settings
                settingsLoaded = true
                applyVisibility()
            }
        }
        scope.launch {
            agentStatus.state.collectLatest { renderAgent(it) }
        }
        scope.launch {
            phoneStatus.state.collectLatest { renderPhone(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HIDE) {
            stopSelf()
            return START_NOT_STICKY
        }
        refreshForegroundState()
        currentSettings = settingsRepository.snapshot
        settingsLoaded = settingsLoaded || currentSettings != PhoneControlSettings()
        if (!Settings.canDrawOverlays(this)) {
            FileLogger.w(TAG, "Agent 悬浮窗未获得 SYSTEM_ALERT_WINDOW 权限，服务退出")
            stopSelf()
            return START_NOT_STICKY
        }
        applyVisibility()
        return START_STICKY
    }

    override fun onDestroy() {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        handler.removeCallbacksAndMessages(null)
        removeViews()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Agent 审批/进度悬浮窗需要在任务被划掉后继续保活，退到桌面时仍可展示。
        super.onTaskRemoved(rootIntent)
    }

    private fun refreshForegroundState() {
        foreground = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }

    private fun applyVisibility() {
        val overlayPermitted = Settings.canDrawOverlays(this)
        if (!currentSettings.overlayEnabled || !overlayPermitted) {
            FileLogger.i(
                TAG,
                "悬浮窗停止显示：enabled=${currentSettings.overlayEnabled}, overlayPermission=$overlayPermitted"
            )
            handler.removeCallbacksAndMessages(null)
            removeViews()
            if (settingsLoaded) {
                handler.postDelayed({ if (!hasViews()) stopSelf() }, EMPTY_STOP_DELAY_MS)
            }
            return
        }
        handler.removeCallbacksAndMessages(null)
        val shouldShow = !currentSettings.backgroundOnly || !foreground
        if (!shouldShow) {
            FileLogger.i(
                TAG,
                "悬浮窗在主应用前台隐藏：backgroundOnly=${currentSettings.backgroundOnly}, foreground=$foreground"
            )
            removeViews()
            return
        }
        reclampExistingViews()
        if (ballView == null && panelView == null) showBall()
        renderAgent(agentStatus.state.value)
        renderPhone(phoneStatus.state.value)
    }

    private fun showBall() {
        removeViews()
        val size = dp(currentSettings.ballSizeDp)
        val ball = TextView(this).apply {
            text = "AI"
            textSize = 15f
            gravity = android.view.Gravity.CENTER
            setTextColor(0xFF93C5FD.toInt())
            elevation = dp(8).toFloat()
            background = GradientDrawable().apply {
                cornerRadius = size / 2f
                setColor(0xF21B1D22.toInt())
                setStroke(dp(1), 0x22FFFFFF.toInt())
            }
            alpha = currentSettings.opacity
            setOnClickListener {
                if (System.currentTimeMillis() - lastDragUpTime > DRAG_CLICK_THRESHOLD_MS) toggle()
            }
            setOnLongClickListener { closeOverlay(); true }
            setOnTouchListener { _, event -> handleBallTouch(event); false }
            contentDescription = "Agent 悬浮窗，拖动移动位置，点击展开或收起，长按关闭"
        }
        val minTop = topInsetPx + dp(12)
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = currentSettings.overlayX.coerceAtLeast(0).takeIf { currentSettings.overlayX >= 0 } ?: dp(12)
            y = currentSettings.overlayY.coerceAtLeast(minTop).takeIf { currentSettings.overlayY >= 0 } ?: minTop
        }
        runCatching { windowManager.addView(ball, params) }
            .onFailure { FileLogger.w(TAG, "添加悬浮球失败", it); stopSelf() }
        ballView = ball
        ball.setOnApplyWindowInsetsListener { _, insets ->
            updateTopInset(insets)
            insets
        }
        clampOverlayPosition(params, ball, minTop)
        runCatching { windowManager.updateViewLayout(ball, params) }
        expanded = false
    }

    private fun handleBallTouch(event: MotionEvent) {
        val ball = ballView ?: return
        val params = ball.layoutParams as? WindowManager.LayoutParams ?: return
        val minTop = topInsetPx + dp(12)
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                touchStartX = event.rawX
                touchStartY = event.rawY
                initialX = params.x
                initialY = params.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - touchStartX).toInt()
                val dy = (event.rawY - touchStartY).toInt()
                if (!dragging && (Math.abs(dx) + Math.abs(dy)) > dp(8)) dragging = true
                if (dragging) {
                    params.x = initialX + dx
                    params.y = initialY + dy
                    clampOverlayPosition(params, ball, minTop)
                    runCatching { windowManager.updateViewLayout(ball, params) }
                }
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    lastDragUpTime = System.currentTimeMillis()
                    scope.launch { settingsRepository.setOverlayPosition(params.x, params.y) }
                }
            }
        }
    }

    private fun handlePanelTouch(event: MotionEvent) {
        val panel = panelView ?: return
        val params = panel.layoutParams as? WindowManager.LayoutParams ?: return
        val minTop = topInsetPx + dp(12)
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                panelTouchStartX = event.rawX
                panelTouchStartY = event.rawY
                panelInitialX = params.x
                panelInitialY = params.y
                panelDragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - panelTouchStartX).toInt()
                val dy = (event.rawY - panelTouchStartY).toInt()
                if (!panelDragging && (Math.abs(dx) + Math.abs(dy)) > dp(8)) panelDragging = true
                if (panelDragging) {
                    params.x = panelInitialX + dx
                    params.y = panelInitialY + dy
                    clampOverlayPosition(params, panel, minTop)
                    runCatching { windowManager.updateViewLayout(panel, params) }
                }
            }
            MotionEvent.ACTION_UP -> {
                if (panelDragging) {
                    lastDragUpTime = System.currentTimeMillis()
                    scope.launch { settingsRepository.setOverlayPosition(params.x, params.y) }
                }
            }
        }
    }

    private fun toggle() {
        if (expanded) {
            showBall()
        } else {
            showPanel()
        }
    }

    private fun closeOverlay() {
        scope.launch { settingsRepository.setOverlayEnabled(false) }
        removeViews()
        stopSelf()
    }

    private fun showPanel() {
        removeViews()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            alpha = currentSettings.opacity
            elevation = dp(12).toFloat()
            background = GradientDrawable().apply {
                setColor(0xF21B1D22.toInt())
                cornerRadius = dp(24).toFloat()
            }
        }
        val badge = TextView(this).apply {
            text = "✓"
            gravity = android.view.Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xFF2563EB.toInt())
            }
        }
        val title = TextView(this).apply {
            text = "后台审批"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
            maxLines = 1
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val subtitle = TextView(this).apply {
            text = "暂无待审批"
            setTextColor(0xFF9CA3AF.toInt())
            textSize = 12f
            maxLines = 1
            setPadding(0, dp(2), 0, 0)
        }
        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
        }
        titleColumn.addView(title)
        titleColumn.addView(subtitle)
        val minimizeButton = TextView(this).apply {
            text = "−"
            setTextColor(0xFF9CA3AF.toInt())
            textSize = 20f
            gravity = android.view.Gravity.CENTER
            setPadding(dp(10), dp(0), dp(4), dp(0))
            setOnClickListener { showBall() }
        }
        val closeButton = TextView(this).apply {
            text = "×"
            setTextColor(0xFF9CA3AF.toInt())
            textSize = 18f
            gravity = android.view.Gravity.CENTER
            setPadding(dp(4), dp(0), dp(10), dp(0))
            setOnClickListener { closeOverlay() }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(badge, LinearLayout.LayoutParams(dp(28), dp(28)))
        header.addView(titleColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(minimizeButton)
        header.addView(closeButton)
        header.setOnTouchListener { _, event ->
            handlePanelTouch(event)
            false
        }

        val statusContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val status = TextView(this).apply {
            setTextColor(0xFFD1D5DB.toInt())
            textSize = 13f
            maxLines = Int.MAX_VALUE
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        statusContainer.addView(status)
        val pending = TextView(this).apply {
            setTextColor(0xFFFCA5A5.toInt())
            textSize = 13f
            setPadding(0, dp(6), 0, 0)
        }
        val phone = TextView(this).apply {
            setTextColor(0xFFBFDBFE.toInt())
            textSize = 13f
            setPadding(0, dp(6), 0, 0)
        }
        val approvalRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val allowButton = pillButton("允许一次", true)
        val rejectButton = pillButton("拒绝", false)
        approvalRow.addView(allowButton, rowWeightParams())
        approvalRow.addView(rejectButton, rowWeightParams())

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(statusContainer)
        body.addView(pending)
        body.addView(phone)
        body.addView(approvalRow)
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        }
        val maxPanelHeight = (resources.displayMetrics.heightPixels * 0.42f).toInt()

        val openApp = pillButton("打开应用处理", true).apply {
            setOnClickListener { openMainApp() }
        }
        panel.addView(header)
        panel.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxPanelHeight))
        panel.addView(openApp, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(38)
        ).apply { topMargin = dp(10) })

        val minTop = topInsetPx + dp(12)
        val panelWidth = resources.displayMetrics.widthPixels - dp(32)
        val params = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = currentSettings.overlayX.coerceAtLeast(0).takeIf { currentSettings.overlayX >= 0 } ?: dp(16)
            y = currentSettings.overlayY.coerceAtLeast(minTop).takeIf { currentSettings.overlayY >= 0 } ?: minTop
        }
        runCatching { windowManager.addView(panel, params) }
            .onFailure { FileLogger.w(TAG, "添加悬浮面板失败", it); stopSelf() }
        panelView = panel
        panel.setOnApplyWindowInsetsListener { _, insets ->
            updateTopInset(insets)
            insets
        }
        clampOverlayPosition(params, panel, minTop)
        runCatching { windowManager.updateViewLayout(panel, params) }
        panelTitle = title
        panelSubtitle = subtitle
        panelStatus = status
        panelStatusContainer = statusContainer
        panelPending = pending
        panelPhone = phone
        panelApprovalRow = approvalRow
        panelAllowButton = allowButton
        panelRejectButton = rejectButton
        expanded = true
        renderAgent(agentStatus.state.value)
        renderPhone(phoneStatus.state.value)
    }

    private fun renderAgent(state: AgentOverlayStatus.State) {
        val ball = ballView
        if (ball != null) {
            val pendingCount = state.pending.size
            ball.text = when {
                pendingCount > 0 -> "!"
                state.active -> "AI"
                else -> "·"
            }
            ball.setTextColor(when {
                pendingCount > 0 -> 0xFFFCA5A5.toInt()
                state.active -> 0xFF93C5FD.toInt()
                else -> 0xFF9CA3AF.toInt()
            })
            return
        }
        panelSubtitle?.text = when {
            state.pending.isNotEmpty() -> "${state.pending.size} 个待审批"
            state.active -> "${state.running.size} 个会话运行中"
            else -> "暂无待审批"
        }
        val container = panelStatusContainer ?: return
        container.removeAllViews()
        val statusView = panelStatus
        if (state.running.isEmpty() && state.pending.isEmpty()) {
            statusView?.visibility = View.VISIBLE
            statusView?.text = "暂无待审批请求\n有新的授权请求时会自动展开。"
            if (statusView != null) container.addView(statusView)
        } else {
            statusView?.visibility = View.GONE
            state.running.forEach { running ->
                val sessionHeader = TextView(this).apply {
                    text = "${running.title}：${running.label}"
                    setTextColor(0xFFFFFFFF.toInt())
                    textSize = 13f
                    maxLines = 1
                    setPadding(0, dp(4), 0, dp(2))
                }
                container.addView(sessionHeader)
                running.entries.take(8).forEach { entry -> addDetailRow(container, entry) }
            }
        }
        panelPending?.text = if (state.pending.isEmpty()) {
            ""
        } else {
            "等待审批：\n" + state.pending.joinToString("\n") { "${it.title} · ${it.label}" }
        }
        renderApproval(state.pending.firstOrNull())
    }

    private fun addDetailRow(container: LinearLayout, entry: AgentOverlayStatus.DetailEntry) {
        val isExpanded = entry.id in expandedEntryIds
        val header = TextView(this).apply {
            text = (if (isExpanded) "▾ " else "▸ ") + entry.title
            setTextColor(if (entry.kind == "THINKING") 0xFFBFDBFE.toInt() else 0xFFD1D5DB.toInt())
            textSize = 13f
            maxLines = 1
            setPadding(0, dp(6), 0, dp(2))
            setOnClickListener {
                if (!expandedEntryIds.add(entry.id)) expandedEntryIds.remove(entry.id)
                renderAgent(agentStatus.state.value)
            }
        }
        container.addView(header)
        val body = TextView(this).apply {
            text = if (isExpanded) entry.detail else entry.detail.take(160)
            setTextColor(0xFF9CA3AF.toInt())
            textSize = 12f
            maxLines = if (isExpanded) Int.MAX_VALUE else 3
            setPadding(dp(12), 0, 0, dp(6))
        }
        container.addView(body)
    }

    private fun renderApproval(pending: AgentOverlayStatus.PendingView?) {
        val row = panelApprovalRow ?: return
        if (pending == null || pending.kind == "QUESTION" || pending.requestId == null) {
            row.visibility = View.GONE
            return
        }
        row.visibility = View.VISIBLE
        val allowChoice: String
        val rejectChoice: String
        when (pending.kind) {
            "PLAN" -> {
                panelAllowButton?.text = "批准计划"
                panelRejectButton?.text = "继续完善"
                allowChoice = "APPROVE"
                rejectChoice = "REFINE"
            }
            else -> {
                panelAllowButton?.text = "允许一次"
                panelRejectButton?.text = "拒绝"
                allowChoice = "ONCE"
                rejectChoice = "REJECT"
            }
        }
        panelAllowButton?.setOnClickListener { sendApproval(pending, allowChoice) }
        panelRejectButton?.setOnClickListener { sendApproval(pending, rejectChoice) }
    }

    private fun sendApproval(pending: AgentOverlayStatus.PendingView, choice: String) {
        val requestId = pending.requestId ?: return
        val intent = Intent(this, AgentApprovalActionReceiver::class.java).apply {
            action = AgentApprovalActionReceiver.ACTION
            putExtra(AgentApprovalActionReceiver.EXTRA_REQUEST_ID, requestId)
            putExtra(AgentApprovalActionReceiver.EXTRA_KIND, pending.kind)
            putExtra(AgentApprovalActionReceiver.EXTRA_CHOICE, choice)
        }
        runCatching { sendBroadcast(intent) }
            .onFailure { FileLogger.w(TAG, "悬浮窗审批广播发送失败", it) }
    }

    private fun renderPhone(state: PhoneControlStatus.State) {
        if (!state.active && !state.finished) {
            panelPhone?.text = ""
            return
        }
        panelPhone?.text = buildList {
            state.currentAction?.let { add(it) }
            state.resultSummary?.let { add("结果：$it") }
            addAll(state.recentSteps.drop(1).take(5))
        }.distinct().joinToString("\n").ifBlank { "手机控制已结束" }
    }

    private fun openMainApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        runCatching { startActivity(intent) }
    }

    private fun reclampExistingViews() {
        val minTop = topInsetPx + dp(12)
        ballView?.let { view ->
            (view.layoutParams as? WindowManager.LayoutParams)?.let { params ->
                clampOverlayPosition(params, view, minTop)
                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }
        panelView?.let { view ->
            (view.layoutParams as? WindowManager.LayoutParams)?.let { params ->
                clampOverlayPosition(params, view, minTop)
                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }
    }

    private fun removeViews() {
        ballView?.let { runCatching { windowManager.removeView(it) } }
        panelView?.let { runCatching { windowManager.removeView(it) } }
        ballView = null
        panelView = null
        panelTitle = null
        panelSubtitle = null
        panelStatus = null
        panelStatusContainer = null
        panelPending = null
        panelPhone = null
        panelApprovalRow = null
        panelAllowButton = null
        panelRejectButton = null
    }

    private fun hasViews(): Boolean = ballView != null || panelView != null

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
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Agent 悬浮窗运行中")
            .setContentIntent(openApp)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        return runCatching { startForeground(NOTIFICATION_ID, notification) }
            .onFailure { FileLogger.w(TAG, "Agent 悬浮窗前台服务启动失败", it); stopSelf() }
            .isSuccess
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Agent 悬浮窗",
            NotificationManager.IMPORTANCE_LOW
        ).apply { description = "展示 AI 运行进度和待审批事项" }
        manager.createNotificationChannel(channel)
    }

    private fun pillButton(text: String, filled: Boolean): TextView = TextView(this).apply {
        this.text = text
        gravity = android.view.Gravity.CENTER
        textSize = 12f
        setTextColor(if (filled) 0xFFFFFFFF.toInt() else 0xFFD1D5DB.toInt())
        background = GradientDrawable().apply {
            cornerRadius = dp(19).toFloat()
            setColor(if (filled) 0xFF2563EB.toInt() else 0xFF2A2D33.toInt())
        }
        setPadding(dp(10), dp(8), dp(10), dp(8))
    }

    private fun rowWeightParams() = LinearLayout.LayoutParams(0, dp(38), 1f).apply {
        leftMargin = dp(6)
        rightMargin = dp(6)
    }

    private fun statusBarHeightPx(): Int {
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId != 0) resources.getDimensionPixelSize(resId) else 0
    }

    private fun updateTopInset(insets: WindowInsets) {
        var insetTop = insets.systemWindowInsetTop
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            insetTop = maxOf(insetTop, insets.displayCutout?.safeInsetTop ?: 0)
        }
        if (insetTop > topInsetPx) topInsetPx = insetTop
        reclampExistingViews()
    }

    private fun clampOverlayPosition(params: WindowManager.LayoutParams, view: View, minTop: Int) {
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val viewWidth = if (view.width > 0) view.width else params.width
        params.x = params.x.coerceIn(0, (screenWidth - viewWidth).coerceAtLeast(0))
        params.y = if (view.height > 0) {
            params.y.coerceIn(minTop, (screenHeight - view.height).coerceAtLeast(minTop))
        } else {
            params.y.coerceAtLeast(minTop)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "AgentOverlayService"
        private const val CHANNEL_ID = "agent_overlay"
        private const val NOTIFICATION_ID = 1010
        private const val EMPTY_STOP_DELAY_MS = 1_500L
        private const val DRAG_CLICK_THRESHOLD_MS = 250L
        const val ACTION_HIDE = "com.aicode.action.HIDE_AGENT_OVERLAY"

        fun show(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            runCatching {
                context.startForegroundService(Intent(context, AgentOverlayService::class.java))
            }
        }

        fun hide(context: Context) {
            runCatching {
                context.startService(Intent(context, AgentOverlayService::class.java).setAction(ACTION_HIDE))
            }
        }
    }
}
