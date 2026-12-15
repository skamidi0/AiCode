package com.aicode.feature.agent.overlay

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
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
import android.widget.EditText
import android.widget.FrameLayout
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
import com.aicode.feature.agent.domain.tool.question.PendingUserQuestion
import com.aicode.feature.agent.domain.tool.question.QuestionItem
import com.aicode.feature.agent.domain.tool.question.SingleAnswer
import com.aicode.feature.agent.domain.tool.question.UserQuestionAnswer
import com.aicode.feature.agent.domain.tool.question.AskUserQuestionManager
import com.aicode.feature.agent.presentation.notification.AgentApprovalActionReceiver
import com.aicode.feature.phonecontrol.data.OverlayPrefs
import com.aicode.feature.phonecontrol.data.PhoneControlSettings
import com.aicode.feature.phonecontrol.data.PhoneControlSettingsRepository
import com.aicode.feature.phonecontrol.domain.PhoneControlStatus
import com.aicode.feature.virtualdisplay.domain.VirtualDisplaySessionController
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
 * 展示 Agent 运行状态、授权审批和结构化提问；浮窗内可直接选择授权、计划确认或提问选项。
 */
@AndroidEntryPoint
class AgentOverlayService : Service() {

    @Inject
    lateinit var settingsRepository: PhoneControlSettingsRepository

    @Inject
    lateinit var agentStatus: AgentOverlayStatus

    @Inject
    lateinit var phoneStatus: PhoneControlStatus

    @Inject
    lateinit var virtualDisplay: VirtualDisplaySessionController

    @Inject
    lateinit var overlayChatBus: OverlayChatBus

    @Inject
    lateinit var askUserQuestionManager: AskUserQuestionManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private val windowManager: WindowManager by lazy { getSystemService(WINDOW_SERVICE) as WindowManager }

    private var ballView: TextView? = null
    private var panelView: LinearLayout? = null
    private var panelTitle: TextView? = null
    private var panelSubtitle: TextView? = null
    private var panelStatus: TextView? = null
    private var panelStatusContainer: LinearLayout? = null
    private val collapsedEntryIds = mutableSetOf<String>()
    private val collapsedSectionIds = mutableSetOf<String>()
    private val overlayCollapsePrefs by lazy {
        getSharedPreferences("agent_overlay_section_collapse", MODE_PRIVATE)
    }
    private var panelPending: TextView? = null
    private var panelPhone: TextView? = null
    private var phoneCluster: LinearLayout? = null
    private var phoneDot: TextView? = null
    private var phoneLabel: TextView? = null
    private var phoneActionsRow: LinearLayout? = null
    private var phoneTakeoverButton: TextView? = null
    private var phoneStopButton: TextView? = null
    private var virtualCluster: LinearLayout? = null
    private var virtualLabel: TextView? = null
    private var virtualDot: TextView? = null
    private var phoneExpanded = false
    private var phoneTouchStartX = 0f
    private var phoneTouchStartY = 0f
    private var phoneInitialX = 0
    private var phoneInitialY = 0
    private var phoneDragging = false
    private var panelApprovalRow: LinearLayout? = null
    private var panelAllowButton: TextView? = null
    private var panelRejectButton: TextView? = null
    private var questionContainer: LinearLayout? = null
    private var pendingQuestion: PendingUserQuestion? = null
    private var lastQuestionId: String? = null
    private val selectedByQuestion = mutableMapOf<Int, MutableList<String>>()
    private val customByQuestion = mutableMapOf<Int, String>()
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
    private var idleDockRunnable: Runnable? = null
    private var expanded = false
    private var foreground = true
    private var settingsLoaded = false
    private var currentSettings = PhoneControlSettings()
    private var topInsetPx = 0

    // 对话 / 审批双标签面板
    private var chatScroll: ScrollView? = null
    private var chatColumn: LinearLayout? = null
    private var chatEmptyState: LinearLayout? = null
    private var approvalBody: LinearLayout? = null
    private var approvalScroll: ScrollView? = null
    private var tabChat: TextView? = null
    private var tabApproval: TextView? = null
    private var activeTab: Int = TAB_CHAT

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
        listOf(
            OverlayChatBus.KIND_TOOL,
            OverlayChatBus.KIND_MESSAGE,
            OverlayChatBus.KIND_THINKING
        ).forEach { kind ->
            if (overlayCollapsePrefs.getBoolean(kind, false)) collapsedSectionIds.add(kind)
        }
        createChannel()
        refreshForegroundState()
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
        if (!startForegroundSafely()) return

        currentSettings = settingsRepository.snapshot
        settingsLoaded = currentSettings != PhoneControlSettings()
        scope.launch {
            settingsRepository.settingsFlow.collectLatest { settings ->
                currentSettings = settings
                settingsLoaded = true
                ballView?.alpha = settings.overlay.idleOpacity
                panelView?.alpha = settings.overlay.idleOpacity
                applyBallSize()
                resetIdleDockTimer()
                applyVisibility()
            }
        }
        scope.launch {
            askUserQuestionManager.pendingQuestion.collectLatest { question ->
                pendingQuestion = question
                if (question == null) {
                    lastQuestionId = null
                    selectedByQuestion.clear()
                    customByQuestion.clear()
                } else if (question.id != lastQuestionId) {
                    lastQuestionId = question.id
                    selectedByQuestion.clear()
                    customByQuestion.clear()
                }
                renderAgent(agentStatus.state.value)
            }
        }
        scope.launch {
            agentStatus.state.collectLatest { renderAgent(it) }
        }
        scope.launch {
            phoneStatus.state.collectLatest { renderPhone(it) }
        }
        scope.launch {
            virtualDisplay.snapshot.collectLatest { renderVirtualDisplay(it) }
        }
        scope.launch {
            overlayChatBus.state.collectLatest {
                renderChat()
                if (activeTab == TAB_APPROVAL) renderAgent(agentStatus.state.value)
            }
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
        // 后台独占：前台隐藏视图，但不停止服务与审批/进度链路；退到后台后由生命周期回调恢复。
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
        renderVirtualDisplay(virtualDisplay.snapshot.value)
    }

    private fun showBall() {
        removeViews()
        val sizeDp = currentSettings.overlay.ballSizeDp
            .coerceIn(OverlayPrefs.MIN_BALL_SIZE_DP, OverlayPrefs.MAX_BALL_SIZE_DP)
        val size = dp(sizeDp)
        val ball = TextView(this).apply {
            text = "AI"
            textSize = 15f * (sizeDp / OverlayPrefs.DEFAULT_BALL_SIZE_DP.toFloat())
            gravity = android.view.Gravity.CENTER
            setTextColor(0xFF93C5FD.toInt())
            elevation = dp(8).toFloat()
            background = GradientDrawable().apply {
                cornerRadius = size / 2f
                setColor(0xF21B1D22.toInt())
                setStroke(dp(1), 0x22FFFFFF.toInt())
            }
            alpha = currentSettings.overlay.idleOpacity
            setOnClickListener {
                if (System.currentTimeMillis() - lastDragUpTime > DRAG_CLICK_THRESHOLD_MS) toggle()
            }
            setOnTouchListener { _, event ->
                handleBallTouch(event)
                // 返回 false，把 UP 事件交还给 View 的点击处理；返回 true 会吞掉 OnClickListener。
                false
            }
            contentDescription = "Agent 悬浮窗，拖动移动位置，点击展开或收起"
        }
        val minTop = topInsetPx
        val persistedOverlayX = currentSettings.overlayX.takeIf { it >= 0 }
        val persistedOverlayY = currentSettings.overlayY.takeIf { it >= 0 }
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = persistedOverlayX ?: dp(12)
            y = persistedOverlayY ?: minTop
        }
        ball.setOnApplyWindowInsetsListener { _, insets ->
            updateTopInset(insets)
            placeMainOverlayIfDefault(ball, params, persistedOverlayY == null)
            insets
        }
        runCatching { windowManager.addView(ball, params) }
            .onFailure { FileLogger.w(TAG, "添加悬浮球失败", it); stopSelf() }
        ballView = ball
        ball.post { placeMainOverlayIfDefault(ball, params, persistedOverlayY == null) }
        clampOverlayPosition(params, ball, minTop)
        runCatching { windowManager.updateViewLayout(ball, params) }
        expanded = false
        resetIdleDockTimer()
    }

    private fun handleBallTouch(event: MotionEvent) {
        val ball = ballView ?: return
        val params = ball.layoutParams as? WindowManager.LayoutParams ?: return
        val minTop = topInsetPx
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                touchStartX = event.rawX
                touchStartY = event.rawY
                initialX = params.x
                initialY = params.y
                dragging = false
                resetIdleDockTimer()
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
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    lastDragUpTime = System.currentTimeMillis()
                    scope.launch { settingsRepository.setOverlayPosition(params.x, params.y) }
                }
                dragging = false
                resetIdleDockTimer()
            }
        }
    }

    private fun handlePanelTouch(event: MotionEvent) {
        val panel = panelView ?: return
        val params = panel.layoutParams as? WindowManager.LayoutParams ?: return
        val minTop = topInsetPx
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
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (panelDragging) {
                    lastDragUpTime = System.currentTimeMillis()
                    scope.launch { settingsRepository.setOverlayPosition(params.x, params.y) }
                }
                panelDragging = false
            }
        }
    }

    private fun resetIdleDockTimer() {
        idleDockRunnable?.let { handler.removeCallbacks(it) }
        idleDockRunnable = null
        if (ballView == null || panelView != null || expanded) return
        val runnable = Runnable { dockBallToEdge() }
        idleDockRunnable = runnable
        handler.postDelayed(runnable, IDLE_DOCK_DELAY_MS)
    }

    private fun dockBallToEdge() {
        val ball = ballView ?: return
        if (panelView != null || expanded) return
        val params = ball.layoutParams as? WindowManager.LayoutParams ?: return
        val screenWidth = resources.displayMetrics.widthPixels
        val viewWidth = if (ball.width > 0) ball.width else params.width
        val centerX = params.x + viewWidth / 2
        val hiddenOffset = viewWidth / 3
        params.x = if (centerX >= screenWidth / 2) {
            screenWidth - viewWidth + hiddenOffset
        } else {
            -hiddenOffset
        }
        val minTop = topInsetPx
        val screenHeight = resources.displayMetrics.heightPixels
        params.y = params.y.coerceIn(minTop, (screenHeight - viewWidth).coerceAtLeast(minTop))
        runCatching { windowManager.updateViewLayout(ball, params) }
        scope.launch { settingsRepository.setOverlayPosition(params.x, params.y) }
    }

    private fun applyBallSize() {
        val ball = ballView ?: return
        val params = ball.layoutParams as? WindowManager.LayoutParams ?: return
        val sizeDp = currentSettings.overlay.ballSizeDp
            .coerceIn(OverlayPrefs.MIN_BALL_SIZE_DP, OverlayPrefs.MAX_BALL_SIZE_DP)
        val size = dp(sizeDp)
        params.width = size
        params.height = size
        ball.textSize = 15f * (sizeDp / OverlayPrefs.DEFAULT_BALL_SIZE_DP.toFloat())
        (ball.background as? GradientDrawable)?.cornerRadius = size / 2f
        val minTop = topInsetPx
        clampOverlayPosition(params, ball, minTop)
        runCatching { windowManager.updateViewLayout(ball, params) }
    }

    private fun toggle() {
        if (expanded) {
            showBall()
        } else {
            showPanel()
        }
    }

    private fun closeOverlay() {
        removeViews()
        stopSelf()
    }

    private fun pillTab(label: String, selected: Boolean): TextView {
        return TextView(this).apply {
            text = label
            gravity = android.view.Gravity.CENTER
            textSize = 13f
            setTextColor(if (selected) 0xFFFFFFFF.toInt() else 0xFF9CA3AF.toInt())
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(if (selected) 0xFF2563EB.toInt() else 0xFF2A2D33.toInt())
            }
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
    }

    private fun switchTab(tab: Int) {
        activeTab = tab
        val chatSelected = tab == TAB_CHAT
        chatScroll?.visibility = if (chatSelected) View.VISIBLE else View.GONE
        approvalScroll?.visibility = if (chatSelected) View.GONE else View.VISIBLE
        styleTab(tabChat, chatSelected)
        styleTab(tabApproval, !chatSelected)
        panelTitle?.text = if (chatSelected) "当前对话" else "后台审批"
        if (chatSelected) {
            panelSubtitle?.text = "上下滑动查看对话，点对…"
            renderChat()
        } else {
            renderAgent(agentStatus.state.value)
        }
    }

    private fun styleTab(tab: TextView?, selected: Boolean) {
        tab ?: return
        tab.setTextColor(if (selected) 0xFFFFFFFF.toInt() else 0xFF9CA3AF.toInt())
        (tab.background as? GradientDrawable)?.setColor(
            if (selected) 0xFF2563EB.toInt() else 0xFF2A2D33.toInt()
        )
    }

    private fun renderChat() {
        if (panelView == null) return
        val column = chatColumn ?: return
        val lines = overlayChatBus.state.value
        column.removeAllViews()
        lines.forEach { line ->
            column.addView(buildCollapsibleChatRow(line))
        }
        chatEmptyState?.visibility = if (lines.isEmpty()) View.VISIBLE else View.GONE
        chatScroll?.post { chatScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun buildCollapsibleChatRow(line: OverlayChatBus.OverlayChatLine): LinearLayout {
        val expanded = line.kind !in collapsedSectionIds
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val caret = TextView(this).apply {
            text = if (expanded) "▾" else "▸"
            textSize = 13f
            setTextColor(0xFF9CA3AF.toInt())
            setPadding(0, 0, dp(6), 0)
        }
        val badge = chatBadge(line)
        val title = TextView(this).apply {
            text = line.title ?: line.role
            textSize = 13f
            setTextColor(0xFFD1D5DB.toInt())
            maxLines = 1
        }
        header.addView(caret)
        header.addView(
            badge,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
        )
        header.addView(
            title,
            LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        )
        header.setOnClickListener {
            if (!collapsedSectionIds.add(line.kind)) collapsedSectionIds.remove(line.kind)
            overlayCollapsePrefs.edit()
                .putBoolean(line.kind, line.kind in collapsedSectionIds)
                .apply()
            renderChat()
        }
        outer.addView(header)
        if (line.text.isNotEmpty()) {
            val body = TextView(this).apply {
                text = line.text
                textSize = 12f
                setTextColor(0xFF9CA3AF.toInt())
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(dp(18), dp(4), 0, 0)
                visibility = if (expanded) View.VISIBLE else View.GONE
            }
            outer.addView(body)
        }
        return outer
    }

    private fun chatBadge(line: OverlayChatBus.OverlayChatLine): TextView = TextView(this).apply {
        text = when (line.kind) {
            OverlayChatBus.KIND_TOOL -> "工具"
            OverlayChatBus.KIND_MESSAGE -> "会话"
            OverlayChatBus.KIND_THINKING -> "思考"
            else -> line.role
        }
        textSize = 11f
        setTextColor(chatBadgeColor(line.kind))
        setPadding(dp(8), dp(2), dp(8), dp(2))
        background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(0xFF2A2D33.toInt())
        }
    }

    private fun chatBadgeColor(kind: String): Int = when (kind) {
        OverlayChatBus.KIND_THINKING -> 0xFFDDD6FE.toInt()
        OverlayChatBus.KIND_TOOL -> 0xFFFCD34D.toInt()
        else -> 0xFF9CA3AF.toInt()
    }

    private fun showPanel() {
        removeViews()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            alpha = currentSettings.overlay.idleOpacity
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
            text = "当前对话"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
            maxLines = 1
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val subtitle = TextView(this).apply {
            text = "上下滑动查看对话，点对…"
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

        tabChat = pillTab("对话", true)
        tabApproval = pillTab("审批", false)
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(tabChat)
            addView(tabApproval, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) })
        }
        tabChat?.setOnClickListener { switchTab(TAB_CHAT) }
        tabApproval?.setOnClickListener { switchTab(TAB_APPROVAL) }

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
        header.addView(tabRow)
        header.addView(minimizeButton)
        header.addView(closeButton)
        header.setOnTouchListener { _, event ->
            handlePanelTouch(event)
            true
        }

        val approvalBodyLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        approvalBody = approvalBodyLayout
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
        val allowButton = pillButton("同意", true)
        val rejectButton = pillButton("拒绝", false)
        approvalRow.addView(allowButton, rowWeightParams())
        approvalRow.addView(rejectButton, rowWeightParams())
        val questionContainerLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        approvalBodyLayout.addView(statusContainer)
        approvalBodyLayout.addView(pending)
        approvalBodyLayout.addView(phone)
        approvalBodyLayout.addView(approvalRow)
        approvalBodyLayout.addView(questionContainerLayout)
        approvalScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(approvalBody)
            visibility = View.GONE
        }

        chatColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        chatScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(chatColumn)
        }
        chatEmptyState = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val emptyTitle = TextView(this@AgentOverlayService).apply {
                text = "暂无对话内容"
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 16f
                gravity = Gravity.CENTER
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val emptySub = TextView(this@AgentOverlayService).apply {
                text = "在 AiCode 里发一条消息后，这里会实时显示。"
                setTextColor(0xFF9CA3AF.toInt())
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, 0)
            }
            addView(emptyTitle)
            addView(emptySub)
        }

        val body = FrameLayout(this)
        body.addView(
            approvalScroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        body.addView(
            chatScroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        body.addView(
            chatEmptyState,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply { gravity = Gravity.CENTER }
        )
        val maxPanelHeight = (resources.displayMetrics.heightPixels * 0.42f).toInt()

        val openApp = pillButton("打开应用处理", true).apply {
            setOnClickListener { openMainApp() }
        }
        panel.addView(header)
        panel.addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxPanelHeight))
        panel.addView(openApp, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(38)
        ).apply { topMargin = dp(10) })

        val minTop = topInsetPx
        val panelWidth = resources.displayMetrics.widthPixels - dp(32)
        val persistedOverlayX = currentSettings.overlayX.takeIf { it >= 0 }
        val persistedOverlayY = currentSettings.overlayY.takeIf { it >= 0 }
        val params = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = persistedOverlayX ?: dp(16)
            y = persistedOverlayY ?: minTop
        }
        panel.setOnApplyWindowInsetsListener { _, insets ->
            updateTopInset(insets)
            placeMainOverlayIfDefault(panel, params, persistedOverlayY == null)
            insets
        }
        runCatching { windowManager.addView(panel, params) }
            .onFailure { FileLogger.w(TAG, "添加悬浮面板失败", it); stopSelf() }
        panelView = panel
        panel.post { placeMainOverlayIfDefault(panel, params, persistedOverlayY == null) }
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
        questionContainer = questionContainerLayout
        idleDockRunnable?.let { handler.removeCallbacks(it) }
        idleDockRunnable = null
        expanded = true
        panel.setOnTouchListener { _, event ->
            handlePanelTouch(event)
            true
        }
        switchTab(TAB_CHAT)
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
            if (pendingCount == 0) return
            showPanel()
            switchTab(TAB_APPROVAL)
        }
        if (activeTab == TAB_APPROVAL) {
            panelSubtitle?.text = when {
                state.pending.isNotEmpty() -> "${state.pending.size} 个待审批"
                state.active -> "${state.running.size} 个会话运行中"
                else -> "暂无待审批"
            }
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
            if (state.running.isEmpty()) {
                overlayChatBus.state.value.lastOrNull { line ->
                    line.kind == OverlayChatBus.KIND_MESSAGE && line.role == OverlayChatBus.ROLE_ASSISTANT
                }?.let { assistantLine ->
                    addDetailRow(
                        container,
                        AgentOverlayStatus.DetailEntry(
                            id = assistantLine.id,
                            kind = assistantLine.kind,
                            title = assistantLine.title ?: "会话消息",
                            detail = assistantLine.text
                        )
                    )
                }
            }
        }
        panelPending?.text = if (state.pending.isEmpty()) {
            ""
        } else {
            "等待审批：\n" + state.pending.joinToString("\n") { "${it.title} · ${it.label}" }
        }
        renderApproval(state.pending.firstOrNull())
        if (state.pending.isNotEmpty() && activeTab != TAB_APPROVAL) {
            switchTab(TAB_APPROVAL)
        }
    }

    private fun addDetailRow(container: LinearLayout, entry: AgentOverlayStatus.DetailEntry) {
        val isThinking = entry.kind == "THINKING"
        val isExpanded = entry.id !in collapsedEntryIds
        val header = TextView(this).apply {
            text = (if (isExpanded) "▾ " else "▸ ") + entry.title
            setTextColor(if (isThinking) 0xFFBFDBFE.toInt() else 0xFFD1D5DB.toInt())
            textSize = 13f
            maxLines = 1
            setPadding(0, dp(6), 0, dp(2))
            setOnClickListener {
                if (!collapsedEntryIds.add(entry.id)) collapsedEntryIds.remove(entry.id)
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
        row.visibility = View.GONE
        questionContainer?.visibility = View.GONE
        if (pending == null) return
        if (pending.kind.equals("QUESTION", ignoreCase = true)) {
            val question = pendingQuestion ?: askUserQuestionManager.pendingQuestion.value
            if (question != null) {
                renderQuestion(question)
            } else {
                questionContainer?.removeAllViews()
                questionContainer?.visibility = View.VISIBLE
                val placeholder = TextView(this).apply {
                    text = "正在加载问题选项…"
                    textSize = 13f
                    setTextColor(0xFFE5E7EB.toInt())
                    setPadding(0, dp(8), 0, dp(8))
                }
                questionContainer?.addView(placeholder)
            }
            return
        }
        if (pending.requestId == null) return
        row.visibility = View.VISIBLE
        val allowChoice: String
        val rejectChoice: String
        if (pending.kind == "PLAN") {
            allowChoice = "APPROVE"
            rejectChoice = "REFINE"
        } else {
            allowChoice = "ONCE"
            rejectChoice = "REJECT"
        }
        panelAllowButton?.text = "同意"
        panelRejectButton?.text = "拒绝"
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

    private fun renderQuestion(question: PendingUserQuestion) {
        val container = questionContainer ?: return
        container.removeAllViews()
        container.visibility = View.VISIBLE

        question.questions.forEachIndexed { idx, item ->
            selectedByQuestion.putIfAbsent(idx, mutableListOf())
            customByQuestion.putIfAbsent(idx, "")

            val block = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }
            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (item.header.isNotBlank()) {
                val chip = TextView(this).apply {
                    text = item.header
                    textSize = 11f
                    setTextColor(0xFFBFDBFE.toInt())
                    background = GradientDrawable().apply {
                        cornerRadius = dp(8).toFloat()
                        setColor(0xFF1E3A5F.toInt())
                    }
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                }
                headerRow.addView(chip, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) })
            }
            val title = TextView(this).apply {
                text = item.question
                textSize = 13f
                setTextColor(0xFFE5E7EB.toInt())
            }
            headerRow.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            block.addView(headerRow)

            val options = item.options.map { it.label } + OTHER_SENTINEL
            options.forEachIndexed { optionIndex, label ->
                val selected = selectedByQuestion[idx]?.contains(label) == true
                val optionRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    background = questionOptionBackground(selected)
                }
                val marker = TextView(this).apply {
                    text = if (item.multiSelect) {
                        if (selected) "☑" else "☐"
                    } else {
                        if (selected) "◉" else "○"
                    }
                    textSize = 15f
                    setTextColor(0xFFBFDBFE.toInt())
                    setPadding(0, 0, dp(8), 0)
                }
                val textColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                val optionLabel = TextView(this).apply {
                    text = if (label == OTHER_SENTINEL) "其他" else label
                    textSize = 13f
                    setTextColor(0xFFE5E7EB.toInt())
                }
                val description = TextView(this).apply {
                    text = if (label == OTHER_SENTINEL) "输入自定义答案" else item.options.getOrNull(optionIndex)?.description.orEmpty()
                    textSize = 11f
                    setTextColor(0xFF9CA3AF.toInt())
                    setPadding(0, dp(2), 0, 0)
                }
                textColumn.addView(optionLabel)
                textColumn.addView(description)
                optionRow.addView(marker)
                optionRow.addView(textColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                optionRow.setOnClickListener {
                    val next = selectedByQuestion[idx]?.toMutableList() ?: mutableListOf()
                    if (item.multiSelect) {
                        if (selected) next.remove(label) else next.add(label)
                    } else {
                        next.clear()
                        next.add(label)
                    }
                    selectedByQuestion[idx] = next
                    renderQuestion(question)
                }
                block.addView(optionRow)

                if (label == OTHER_SENTINEL && selected) {
                    val input = EditText(this).apply {
                        setText(customByQuestion[idx].orEmpty())
                        hint = "输入自定义答案"
                        textSize = 12f
                        setTextColor(0xFFE5E7EB.toInt())
                        setHintTextColor(0xFF9CA3AF.toInt())
                        background = GradientDrawable().apply {
                            cornerRadius = dp(10).toFloat()
                            setColor(0xFF2A2D33.toInt())
                        }
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        setSingleLine(true)
                        addTextChangedListener(object : TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                            override fun afterTextChanged(s: Editable?) {
                                customByQuestion[idx] = s?.toString().orEmpty()
                            }
                        })
                    }
                    block.addView(input, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) })
                }
            }
            container.addView(block)
        }

        val needsInputFocus = question.questions.indices.any { idx ->
            selectedByQuestion[idx]?.contains(OTHER_SENTINEL) == true
        }
        updatePanelFocusable(needsInputFocus)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val skipButton = pillButton("补充", false)
        val confirmButton = pillButton("确认", true)
        skipButton.setOnClickListener {
            askUserQuestionManager.resolve(question.id, UserQuestionAnswer(emptyList()))
        }
        confirmButton.setOnClickListener { confirmQuestion(question) }
        actions.addView(skipButton, rowWeightParams())
        actions.addView(confirmButton, rowWeightParams())
        container.addView(actions)
    }

    private fun confirmQuestion(question: PendingUserQuestion) {
        val answers = question.questions.mapIndexed { idx, item ->
            val selected = selectedByQuestion[idx].orEmpty()
            val customText = customByQuestion[idx]
                ?.takeIf { it.isNotBlank() && OTHER_SENTINEL in selected }
            SingleAnswer(
                question = item.question,
                selected = selected.filter { it != OTHER_SENTINEL },
                customText = customText
            )
        }
        askUserQuestionManager.resolve(question.id, UserQuestionAnswer(answers))
    }

    private fun questionOptionBackground(selected: Boolean): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(10).toFloat()
        setColor(if (selected) 0x332563EB else 0xFF2A2D33.toInt())
    }

    private fun updatePhoneCluster(state: PhoneControlStatus.State) {
        val overlayPermitted = Settings.canDrawOverlays(this)
        val mainOverlayVisible = currentSettings.overlayEnabled && overlayPermitted &&
            (!currentSettings.backgroundOnly || !foreground)
        val visible = mainOverlayVisible && (state.active || state.takeover)
        if (!visible) {
            phoneCluster?.let { cluster -> runCatching { windowManager.removeView(cluster) } }
            phoneCluster = null
            phoneDot = null
            phoneLabel = null
            phoneActionsRow = null
            phoneTakeoverButton = null
            phoneStopButton = null
            phoneExpanded = false
            return
        }

        val cluster = phoneCluster ?: run {
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val dotSize = dp(34)
            val dot = TextView(this).apply {
                text = "AI"
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(0xFFFFFFFF.toInt())
                background = GradientDrawable().apply {
                    cornerRadius = dotSize / 2f
                    setColor(0xFF2563EB.toInt())
                }
                layoutParams = LinearLayout.LayoutParams(dotSize, dotSize)
            }
            val label = TextView(this).apply {
                text = "AI 操控中"
                textSize = 10f
                setTextColor(0xFFE5E7EB.toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            val takeoverButton = pillButton("接管", true).apply {
                setOnClickListener {
                    if (phoneStatus.isTakeover()) phoneStatus.returnControlToAi() else phoneStatus.takeOver()
                }
                setOnTouchListener { _, event ->
                    handlePhoneClusterTouch(event)
                    false
                }
            }
            val stopButton = pillButton("停止", false).apply {
                setOnClickListener { phoneStatus.stopControl() }
                setOnTouchListener { _, event ->
                    handlePhoneClusterTouch(event)
                    false
                }
            }
            actions.addView(
                takeoverButton,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
            )
            actions.addView(stopButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            root.addView(dot)
            root.addView(label)
            root.addView(actions)
            root.setOnTouchListener { _, event ->
                handlePhoneClusterTouch(event)
                false
            }
            root.setOnClickListener {
                if (System.currentTimeMillis() - lastDragUpTime > DRAG_CLICK_THRESHOLD_MS) {
                    phoneExpanded = !phoneExpanded
                    applyPhoneClusterLayout()
                }
            }

            val persistedPhoneX = currentSettings.phoneDotX.takeIf { it >= 0 }
            val persistedPhoneY = currentSettings.phoneDotY.takeIf { it >= 0 }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = persistedPhoneX ?: 0
                y = persistedPhoneY ?: topInsetPx
            }
            root.setOnApplyWindowInsetsListener { _, insets ->
                updateTopInset(insets)
                placePhoneClusterIfDefault(persistedPhoneX == null, persistedPhoneY == null)
                insets
            }
            runCatching { windowManager.addView(root, params) }
            root.post { placePhoneClusterIfDefault(persistedPhoneX == null, persistedPhoneY == null) }
            phoneCluster = root
            phoneDot = dot
            phoneLabel = label
            phoneActionsRow = actions
            phoneTakeoverButton = takeoverButton
            phoneStopButton = stopButton
            root
        }

        phoneLabel?.text = if (state.takeover) "用户接管中" else "AI 操控中"
        phoneTakeoverButton?.text = if (state.takeover) "交还 AI" else "接管"
        (phoneTakeoverButton?.background as? GradientDrawable)?.setColor(
            if (state.takeover) 0xFF16A34A.toInt() else 0xFF2563EB.toInt()
        )
        applyPhoneClusterLayout()
    }

    private fun applyPhoneClusterLayout() {
        val root = phoneCluster ?: return
        phoneActionsRow?.visibility = if (phoneExpanded) View.VISIBLE else View.GONE
        val background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(0xE61F2937.toInt())
        }
        root.background = if (phoneExpanded) background else null
        val padding = if (phoneExpanded) dp(10) else 0
        root.setPadding(padding, padding, padding, padding)
        root.post {
            placePhoneClusterIfDefault(
                currentSettings.phoneDotX < 0,
                currentSettings.phoneDotY < 0
            )
        }
    }

    private fun placeMainOverlayIfDefault(view: View, params: WindowManager.LayoutParams, defaultY: Boolean) {
        val minTop = topInsetPx
        if (defaultY) {
            params.y = minTop
        }
        clampOverlayPosition(params, view, minTop)
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun placePhoneClusterIfDefault(defaultX: Boolean, defaultY: Boolean) {
        val cluster = phoneCluster ?: return
        val params = cluster.layoutParams as? WindowManager.LayoutParams ?: return
        val minTop = topInsetPx
        if (defaultX && cluster.width > 0) {
            params.x = ((resources.displayMetrics.widthPixels - cluster.width) / 2).coerceAtLeast(0)
        }
        if (defaultY) {
            params.y = minTop
        }
        clampOverlayPosition(params, cluster, minTop)
        runCatching { windowManager.updateViewLayout(cluster, params) }
    }

    private fun handlePhoneClusterTouch(event: MotionEvent) {
        val cluster = phoneCluster ?: return
        val params = cluster.layoutParams as? WindowManager.LayoutParams ?: return
        val minTop = topInsetPx
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                phoneTouchStartX = event.rawX
                phoneTouchStartY = event.rawY
                phoneInitialX = params.x
                phoneInitialY = params.y
                phoneDragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - phoneTouchStartX).toInt()
                val dy = (event.rawY - phoneTouchStartY).toInt()
                if (!phoneDragging && (Math.abs(dx) + Math.abs(dy)) > dp(8)) phoneDragging = true
                if (phoneDragging) {
                    params.x = phoneInitialX + dx
                    params.y = phoneInitialY + dy
                    clampOverlayPosition(params, cluster, minTop)
                    runCatching { windowManager.updateViewLayout(cluster, params) }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (phoneDragging) {
                    lastDragUpTime = System.currentTimeMillis()
                    scope.launch { settingsRepository.setPhoneDotPosition(params.x, params.y) }
                }
                phoneDragging = false
            }
        }
    }

    private fun renderPhone(state: PhoneControlStatus.State) {
        updatePhoneCluster(state)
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

    private fun renderVirtualDisplay(snapshot: com.aicode.feature.virtualdisplay.domain.VirtualDisplaySnapshot) {
        val overlayPermitted = Settings.canDrawOverlays(this)
        val mainOverlayVisible = currentSettings.overlayEnabled && overlayPermitted &&
            (!currentSettings.backgroundOnly || !foreground)
        val visible = mainOverlayVisible && snapshot.active
        if (!visible) {
            virtualCluster?.let { cluster -> runCatching { windowManager.removeView(cluster) } }
            virtualCluster = null
            virtualLabel = null
            virtualDot = null
            return
        }

        val cluster = virtualCluster ?: run {
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val dotSize = dp(34)
            val dot = TextView(this).apply {
                text = "屏"
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(0xFFFFFFFF.toInt())
                background = GradientDrawable().apply {
                    cornerRadius = dotSize / 2f
                    setColor(0xFF7C3AED.toInt())
                }
                layoutParams = LinearLayout.LayoutParams(dotSize, dotSize)
            }
            val label = TextView(this).apply {
                text = "虚拟屏"
                textSize = 10f
                setTextColor(0xFFE5E7EB.toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
            root.addView(dot)
            root.addView(label)
            root.setOnClickListener { openMainApp() }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = dp(12)
                y = topInsetPx + dp(96)
            }
            runCatching { windowManager.addView(root, params) }
            root
        }
        val appLabel = snapshot.appName.ifBlank { snapshot.packageName }.ifBlank { "虚拟屏" }
        val label = labelOf(cluster)
        val dot = dotOf(cluster)
        label?.text = if (snapshot.userControlling) "接管中 · $appLabel" else "虚拟屏 · $appLabel"
        (dot?.background as? GradientDrawable)?.setColor(
            if (snapshot.userControlling) 0xFF16A34A.toInt() else 0xFF7C3AED.toInt()
        )
        virtualCluster = cluster
        virtualLabel = label
        virtualDot = dot
    }

    private fun labelOf(root: LinearLayout): TextView? = root.getChildAt(1) as? TextView
    private fun dotOf(root: LinearLayout): TextView? = root.getChildAt(0) as? TextView

    private fun updatePanelFocusable(focusable: Boolean) {
        val panel = panelView ?: return
        val params = panel.layoutParams as? WindowManager.LayoutParams ?: return
        params.flags = if (focusable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        runCatching { windowManager.updateViewLayout(panel, params) }
    }

    private fun openMainApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(com.aicode.MainActivity.EXTRA_OPEN_VIRTUAL_DISPLAY, true)
        }
        runCatching { startActivity(intent) }
    }

    private fun reclampExistingViews() {
        val minTop = topInsetPx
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
        phoneCluster?.let { view ->
            (view.layoutParams as? WindowManager.LayoutParams)?.let { params ->
                val phoneMinTop = topInsetPx
                if (currentSettings.phoneDotX < 0 && view.width > 0) {
                    params.x = ((resources.displayMetrics.widthPixels - view.width) / 2).coerceAtLeast(0)
                }
                if (currentSettings.phoneDotY < 0) {
                    params.y = phoneMinTop
                }
                clampOverlayPosition(params, view, phoneMinTop)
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
        phoneCluster?.let { cluster -> runCatching { windowManager.removeView(cluster) } }
        phoneCluster = null
        phoneDot = null
        phoneLabel = null
        phoneActionsRow = null
        phoneTakeoverButton = null
        phoneStopButton = null
        virtualCluster?.let { cluster -> runCatching { windowManager.removeView(cluster) } }
        virtualCluster = null
        virtualLabel = null
        virtualDot = null
        phoneExpanded = false
        panelApprovalRow = null
        panelAllowButton = null
        panelRejectButton = null
        questionContainer = null
        // 待回答问题保留到面板重建完成；问题结束由 question 状态流置 null 后清空。
        chatScroll = null
        chatColumn = null
        chatEmptyState = null
        approvalBody = null
        approvalScroll = null
        tabChat = null
        tabApproval = null
        idleDockRunnable = null
        activeTab = TAB_CHAT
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
        topInsetPx = insets.systemWindowInsetTop
        reclampExistingViews()
    }

    private fun clampOverlayPosition(params: WindowManager.LayoutParams, view: View, minTop: Int) {
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val viewWidth = if (view.width > 0) view.width else params.width
        val minX = -viewWidth / 3
        params.x = params.x.coerceIn(minX, (screenWidth - viewWidth).coerceAtLeast(0))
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
        private const val IDLE_DOCK_DELAY_MS = 3_000L
        private const val TAB_CHAT = 0
        private const val TAB_APPROVAL = 1
        private const val OTHER_SENTINEL = "\u0000__other__"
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
