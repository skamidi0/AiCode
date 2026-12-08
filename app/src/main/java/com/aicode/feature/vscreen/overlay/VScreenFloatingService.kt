package com.aicode.feature.vscreen.overlay

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.aicode.MainActivity
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.vscreen.data.VScreenSettings
import com.aicode.feature.vscreen.data.VScreenSettingsRepository
import com.aicode.feature.vscreen.domain.VScreenControlLease
import com.aicode.feature.vscreen.tool.VScreenControlGateway
import com.aicode.feature.vscreen.domain.VScreenOverlayAppearance
import com.aicode.feature.vscreen.domain.VScreenOverlayGeometry
import com.aicode.feature.vscreen.domain.VScreenOverlayState
import com.aicode.feature.vscreen.domain.VScreenSessionController
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 虚拟屏预览悬浮窗服务（传统 View 体系，未引入 Compose）。
 *
 * ## 需要在后续任务统一添加的 Manifest 声明（本任务不修改 AndroidManifest.xml）
 * ```xml
 * <service
 *     android:name="com.aicode.feature.vscreen.overlay.VScreenFloatingService"
 *     android:exported="false"
 *     android:foregroundServiceType="dataSync" />
 * ```
 * 并确保宿主 App 已持有 `SYSTEM_ALERT_WINDOW` 权限。
 *
 * ## 手势状态机（与 [VScreenOverlayGeometry] 配合）
 * 窗口上存在三条互不抢锁的触摸链路：
 *
 * 1. **单指拖动（Drag）** —— 作用于面板主体/标题栏。
 *    - ACTION_DOWN：记录按下 rawX/rawY、初始 params.x/y，模式置 [GestureMode.DRAG_PENDING]。
 *    - ACTION_MOVE：位移曼哈顿距离超过 [DRAG_THRESHOLD_DP] 后进入 [GestureMode.DRAGGING]，
 *      更新 params.x/y 并经 [VScreenOverlayGeometry.clampPosition] 钳制；拖动期间不响应缩放。
 *    - ACTION_UP：若处于拖动态，把最终位置（px）持久化到仓库；复位状态机。
 *
 * 2. **双指捏合缩放（Pinch）** —— 第二指落下即从拖动态切换到捏合态。
 *    - ACTION_POINTER_DOWN（pointerCount == 2）：记录两根 pointerId、起始双指间距、
 *      起始宽高 dp；取消尚未生效的拖动。
 *    - ACTION_MOVE：按当前间距/起始间距得到比例，经 [VScreenOverlayGeometry.scaleSizeDp]
 *      夹取宽高 dp；只改尺寸，不改位置。
 *    - 最后一指 UP：持久化尺寸 dp；复位状态机。
 *    - 冲突处理：一旦进入 PINCH，本次手势序列内主体拖动不再生效；pointerId 失效
 *      （指抬走/被取消）时按剩余指数量回退，避免单指残留位移误拖动窗口。
 *
 * 3. **角点手柄缩放（Handle）** —— 右下角独立手柄 View，自带 OnTouchListener 并消费事件。
 *    - 与主体拖动/捏合完全隔离：手柄 DOWN 后事件不冒泡到面板主体；MOVE 改变宽高 px，
 *      换算 dp 后夹取；UP 持久化尺寸。
 *
 * ## 持久化字段（经 [VScreenSettingsRepository.setOverlayAppearance]）
 * - `overlayX` / `overlayY`：窗口左上角 px（与现有 Agent 悬浮窗口径一致）；-1 表示未记忆。
 * - `widthDp` / `heightDp`：预览面板尺寸 dp，夹取在 MIN/MAX 区间。
 * - `opacity`：整窗透明度，夹取在 MIN/MAX 区间。
 * - `autoCollapse` / `backgroundOnly`：保持仓库现值，本服务不覆写。
 *
 * ## 待接线缺口（本任务只定义钩子，不接真实后端）
 * - [sessionController] 由后续会话管理器在启动服务后 attach；当前为空时按钮按默认状态隐藏。
 * - [setFrame] 接收 ImageReader 产出的最新 Bitmap；帧节流只预留间隔钩子，不创建 ImageReader。
 * - 展开/收起、接管/交还/停止动作转发到 [sessionController]；会话状态流订阅在 attach 后开启。
 */
@AndroidEntryPoint
class VScreenFloatingService : Service() {

    @Inject
    lateinit var settingsRepository: VScreenSettingsRepository

    @Inject
    lateinit var controlGateway: VScreenControlGateway

    /**
     * 会话控制器挂载点。服务启动前由网关先写入静态引用；服务实例创建后再同步到实例字段，
     * 避免控制器为空导致接管、交还、停止按钮按默认隐藏。
     */
    @Volatile
    var sessionController: VScreenSessionController? = null
        set(value) {
            field = value
            attachedController = value
            value?.let { controller ->
                scope.launch {
                    controller.overlayState.collectLatest { renderOverlayState(it) }
                }
            }
        }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private val windowManager: WindowManager by lazy {
        getSystemService(WINDOW_SERVICE) as WindowManager
    }

    // ---- 视图 ----
    private var rootView: FrameLayout? = null
    private var panelView: LinearLayout? = null
    private var ballView: TextView? = null
    private var previewImage: ImageView? = null
    private var titleView: TextView? = null
    private var subtitleView: TextView? = null
    private var takeoverButton: TextView? = null
    private var releaseButton: TextView? = null
    private var stopButton: TextView? = null
    private var collapseButton: TextView? = null
    private var resizeHandle: View? = null

    // ---- 外观 / 状态 ----
    private var currentSettings: VScreenSettings = VScreenSettings()
    private var settingsLoaded = false
    private var foreground = true
    private var expanded = true
    private var topInsetPx = 0
    private var currentWidthDp: Int = VScreenOverlayAppearance.DEFAULT_PREVIEW_WIDTH_DP
    private var currentHeightDp: Int = VScreenOverlayAppearance.DEFAULT_PREVIEW_HEIGHT_DP
    private var currentOpacity: Float = VScreenOverlayAppearance.DEFAULT_OPACITY
    private var currentOverlayX: Int = -1
    private var currentOverlayY: Int = -1
    private var latestState: VScreenOverlayState = VScreenOverlayState()

    // ---- 帧节流 ----
    private var lastFrameAtMs: Long = 0L

    // ---- 拖动状态 ----
    private var touchStartRawX = 0f
    private var touchStartRawY = 0f
    private var initialParamsX = 0
    private var initialParamsY = 0
    private var dragging = false

    // ---- 捏合状态 ----
    private var gestureMode = GestureMode.IDLE
    private var pointerId1 = -1
    private var pointerId2 = -1
    private var pinchStartDistancePx = 0f
    private var pinchStartWidthDp = 0
    private var pinchStartHeightDp = 0

    // ---- 手柄拖拽状态 ----
    private var handleStartRawX = 0f
    private var handleStartRawY = 0f
    private var handleStartWidthPx = 0
    private var handleStartHeightPx = 0
    private var handleDragging = false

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
        sessionController = attachedController
        topInsetPx = statusBarHeightPx()
        createChannel()
        currentSettings = settingsRepository.snapshot
        settingsLoaded = currentSettings != VScreenSettings()
        refreshForegroundState()
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
        if (!startForegroundSafely()) return

        scope.launch {
            settingsRepository.settingsFlow.collectLatest { settings ->
                currentSettings = settings
                settingsLoaded = true
                applyAppearanceToWindow(settings.overlay)
                applyVisibility()
            }
        }
        scope.launch { framePollingLoop() }
    }

    private suspend fun framePollingLoop() {
        while (true) {
            delay(if (expanded) EXPANDED_FRAME_INTERVAL_MS else COLLAPSED_FRAME_INTERVAL_MS)
            runCatching {
                val frame = controlGateway.latestFrame() ?: return@runCatching
                val bytes = frame.image?.base64Data?.let { encoded ->
                    runCatching { Base64.decode(encoded, Base64.NO_WRAP) }.getOrNull()
                } ?: return@runCatching
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@runCatching
                setFrame(bitmap)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HIDE) {
            stopSelf()
            return START_NOT_STICKY
        }
        refreshForegroundState()
        if (!Settings.canDrawOverlays(this)) {
            FileLogger.w(TAG, "虚拟屏悬浮窗未获得 SYSTEM_ALERT_WINDOW 权限，服务退出")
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
        // 预览悬浮窗需要在任务划掉后继续保活，与现有 Agent 悬浮窗一致。
        super.onTaskRemoved(rootIntent)
    }

    // =====================================================================
    // 可见性与生命周期
    // =====================================================================

    private fun refreshForegroundState() {
        foreground = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }

    private fun applyVisibility() {
        val overlayPermitted = Settings.canDrawOverlays(this)
        if (!currentSettings.enabled || !overlayPermitted) {
            FileLogger.i(TAG, "虚拟屏悬浮窗停止显示：enabled=${currentSettings.enabled}, permission=$overlayPermitted")
            handler.removeCallbacksAndMessages(null)
            removeViews()
            if (settingsLoaded) {
                handler.postDelayed({ if (rootView == null) stopSelf() }, EMPTY_STOP_DELAY_MS)
            }
            return
        }
        handler.removeCallbacksAndMessages(null)
        val shouldShow = !currentSettings.overlay.backgroundOnly || !foreground
        if (!shouldShow) {
            FileLogger.i(TAG, "主应用前台隐藏悬浮窗：backgroundOnly=${currentSettings.overlay.backgroundOnly}, foreground=$foreground")
            removeViews()
            return
        }
        reclampExistingView()
        if (rootView == null) showWindow()
    }

    private fun removeViews() {
        rootView?.let { root ->
            runCatching { windowManager.removeView(root) }
            root.removeAllViews()
        }
        rootView = null
        panelView = null
        ballView = null
        previewImage = null
        titleView = null
        subtitleView = null
        takeoverButton = null
        releaseButton = null
        stopButton = null
        collapseButton = null
        resizeHandle = null
    }

    // =====================================================================
    // 窗口构建（展开面板 / 收起胶囊）
    // =====================================================================

    private fun showWindow() {
        removeViews()
        val appearance = currentSettings.overlay
        currentWidthDp = VScreenOverlayGeometry.clampWidthDp(appearance.widthDp)
        currentHeightDp = VScreenOverlayGeometry.clampHeightDp(appearance.heightDp)
        currentOpacity = VScreenOverlayGeometry.clampOpacity(appearance.opacity)
        currentOverlayX = appearance.overlayX
        currentOverlayY = appearance.overlayY

        val root = FrameLayout(this).apply {
            alpha = currentOpacity
            elevation = dp(12).toFloat()
            setOnApplyWindowInsetsListener { _, insets ->
                updateTopInset(insets)
                insets
            }
        }

        panelView = buildPanel(root)
        ballView = buildBall(root)
        root.addView(panelView)
        root.addView(ballView)

        val params = buildWindowParams()
        val sizePx = currentSizePx()
        params.width = sizePx.first
        params.height = sizePx.second
        restoreOrDefaultPosition(params, sizePx.first, sizePx.second)
        rootView = root

        runCatching { windowManager.addView(root, params) }
            .onFailure { FileLogger.w(TAG, "添加虚拟屏悬浮窗失败", it); stopSelf() }

        applyExpandedUi()
        renderOverlayState(latestState)
    }

    private fun buildBall(root: FrameLayout): TextView {
        return TextView(this).apply {
            text = "VS"
            gravity = Gravity.CENTER
            textSize = 15f
            setTextColor(0xFF93C5FD.toInt())
            background = GradientDrawable().apply {
                cornerRadius = dp(BALL_SIZE_DP) / 2f
                setColor(0xF21B1D22.toInt())
                setStroke(dp(1), 0x22FFFFFF.toInt())
            }
            setOnClickListener { toggleExpanded() }
            setOnTouchListener { _, event -> handleBodyTouch(event) }
            contentDescription = "虚拟屏预览悬浮球，拖动移动，点击展开"
            val lp = FrameLayout.LayoutParams(dp(BALL_SIZE_DP), dp(BALL_SIZE_DP))
            layoutParams = lp
        }
    }

    private fun buildPanel(root: FrameLayout): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(0xF21B1D22.toInt())
                cornerRadius = dp(20).toFloat()
            }
        }

        // 标题栏：拖动 + 收起按钮
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleView = TextView(this).apply {
            text = "虚拟屏预览"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
        }
        subtitleView = TextView(this).apply {
            text = "等待会话帧"
            setTextColor(0xFF9CA3AF.toInt())
            textSize = 11f
            maxLines = 1
            setPadding(dp(8), 0, 0, 0)
        }
        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            weightSum = 1f
        }
        titleColumn.addView(titleView)
        titleColumn.addView(subtitleView)
        collapseButton = TextView(this).apply {
            text = "−"
            setTextColor(0xFF9CA3AF.toInt())
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(4), 0)
            setOnClickListener { toggleExpanded() }
        }
        header.addView(titleColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(collapseButton)
        header.setOnTouchListener { _, event -> handleBodyTouch(event) }
        panel.addView(header)

        // 预览区：承载最新 Bitmap；帧由外部会话控制器经 [setFrame] 注入。
        previewImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFF111318.toInt())
            contentDescription = "虚拟屏副屏实时预览"
        }
        panel.addView(
            previewImage,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(8)
            }
        )

        // 控制按钮行
        val controlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        takeoverButton = pillButton("接管", true)
        releaseButton = pillButton("交还", false)
        stopButton = pillButton("停止", false)
        takeoverButton?.setOnClickListener { sessionController?.takeover() }
        releaseButton?.setOnClickListener { sessionController?.releaseTakeover() }
        stopButton?.setOnClickListener { sessionController?.stop() }
        controlRow.addView(takeoverButton, rowWeightParams())
        controlRow.addView(releaseButton, rowWeightParams())
        controlRow.addView(stopButton, rowWeightParams())
        panel.addView(controlRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(36)
        ).apply { topMargin = dp(8) })

        // 右下角尺寸手柄：独立触摸链路，与主体拖动/捏合隔离。
        resizeHandle = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(0x33FFFFFF.toInt())
            }
            setOnTouchListener { _, event -> handleResizeTouch(event) }
            contentDescription = "拖拽调整预览窗口大小"
        }
        val handleLp = FrameLayout.LayoutParams(dp(HANDLE_SIZE_DP), dp(HANDLE_SIZE_DP)).apply {
            gravity = Gravity.END or Gravity.BOTTOM
            marginEnd = dp(6)
            bottomMargin = dp(6)
        }
        root.addView(resizeHandle, handleLp)

        panel.setOnTouchListener { _, event -> handleBodyTouch(event) }
        return panel
    }

    private fun pillButton(text: String, filled: Boolean): TextView = TextView(this).apply {
        this.text = text
        gravity = Gravity.CENTER
        textSize = 12f
        setTextColor(if (filled) 0xFFFFFFFF.toInt() else 0xFFD1D5DB.toInt())
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(if (filled) 0xFF2563EB.toInt() else 0xFF2A2D33.toInt())
        }
        setPadding(dp(10), dp(6), dp(10), dp(6))
    }

    private fun rowWeightParams() = LinearLayout.LayoutParams(0, dp(36), 1f).apply {
        leftMargin = dp(6)
        rightMargin = dp(6)
    }

    private fun buildWindowParams(): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
    }

    /** 当前展开/收起状态对应的窗口像素尺寸。 */
    private fun currentSizePx(): Pair<Int, Int> {
        return if (expanded) {
            VScreenOverlayGeometry.dpToPx(currentWidthDp, density()) to
                VScreenOverlayGeometry.dpToPx(currentHeightDp, density())
        } else {
            dp(BALL_SIZE_DP) to dp(BALL_SIZE_DP)
        }
    }

    private fun restoreOrDefaultPosition(params: WindowManager.LayoutParams, widthPx: Int, heightPx: Int) {
        val minTop = topInsetPx + dp(12)
        val restored = VScreenOverlayGeometry.restorePosition(
            storedX = currentOverlayX,
            storedY = currentOverlayY,
            viewWidthPx = widthPx,
            viewHeightPx = heightPx,
            screenWidthPx = resources.displayMetrics.widthPixels,
            screenHeightPx = resources.displayMetrics.heightPixels,
            minTopPx = minTop
        )
        if (restored != null) {
            params.x = restored.x
            params.y = restored.y
        } else {
            params.x = dp(12)
            params.y = minTop
        }
    }

    private fun applyExpandedUi() {
        panelView?.visibility = if (expanded) View.VISIBLE else View.GONE
        ballView?.visibility = if (expanded) View.GONE else View.VISIBLE
        // 尺寸手柄仅在展开面板时可用；收起胶囊不展示手柄。
        resizeHandle?.visibility = if (expanded) View.VISIBLE else View.GONE
    }

    private fun toggleExpanded() {
        expanded = !expanded
        sessionController?.setExpanded(expanded)
        applyExpandedUi()
        updateWindowSizeAndPosition()
    }

    // =====================================================================
    // 外观应用（设置流 / 恢复）
    // =====================================================================

    private fun applyAppearanceToWindow(appearance: VScreenOverlayAppearance) {
        currentWidthDp = VScreenOverlayGeometry.clampWidthDp(appearance.widthDp)
        currentHeightDp = VScreenOverlayGeometry.clampHeightDp(appearance.heightDp)
        currentOpacity = VScreenOverlayGeometry.clampOpacity(appearance.opacity)
        currentOverlayX = appearance.overlayX
        currentOverlayY = appearance.overlayY
        rootView?.alpha = currentOpacity
        updateWindowSizeAndPosition()
    }

    private fun updateWindowSizeAndPosition() {
        val root = rootView ?: return
        val params = root.layoutParams as? WindowManager.LayoutParams ?: return
        val sizePx = currentSizePx()
        params.width = sizePx.first
        params.height = sizePx.second
        val minTop = topInsetPx + dp(12)
        val clamped = VScreenOverlayGeometry.clampPosition(
            x = params.x,
            y = params.y,
            viewWidthPx = sizePx.first,
            viewHeightPx = sizePx.second,
            screenWidthPx = resources.displayMetrics.widthPixels,
            screenHeightPx = resources.displayMetrics.heightPixels,
            minTopPx = minTop
        )
        params.x = clamped.x
        params.y = clamped.y
        runCatching { windowManager.updateViewLayout(root, params) }
    }

    private fun reclampExistingView() {
        val root = rootView ?: return
        val params = root.layoutParams as? WindowManager.LayoutParams ?: return
        val sizePx = currentSizePx()
        val minTop = topInsetPx + dp(12)
        val clamped = VScreenOverlayGeometry.clampPosition(
            x = params.x, y = params.y,
            viewWidthPx = sizePx.first, viewHeightPx = sizePx.second,
            screenWidthPx = resources.displayMetrics.widthPixels,
            screenHeightPx = resources.displayMetrics.heightPixels,
            minTopPx = minTop
        )
        params.x = clamped.x
        params.y = clamped.y
        runCatching { windowManager.updateViewLayout(root, params) }
    }

    // =====================================================================
    // 主体触摸：单指拖动 + 双指捏合
    // =====================================================================

    private fun handleBodyTouch(event: MotionEvent): Boolean {
        val root = rootView ?: return false
        val params = root.layoutParams as? WindowManager.LayoutParams ?: return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gestureMode = GestureMode.DRAG_PENDING
                dragging = false
                touchStartRawX = event.rawX
                touchStartRawY = event.rawY
                initialParamsX = params.x
                initialParamsY = params.y
                pointerId1 = event.getPointerId(0)
                pointerId2 = -1
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // 第二指落下：切换为捏合；取消尚未生效的拖动。
                if (event.pointerCount == 2) {
                    pointerId2 = event.getPointerId(1)
                    gestureMode = GestureMode.PINCH
                    dragging = false
                    pinchStartDistancePx = pointerDistance(event, 0, 1)
                    pinchStartWidthDp = currentWidthDp
                    pinchStartHeightDp = currentHeightDp
                }
            }

            MotionEvent.ACTION_MOVE -> {
                when (gestureMode) {
                    GestureMode.PINCH -> handlePinchMove(event)
                    GestureMode.DRAG_PENDING, GestureMode.DRAGGING -> handleDragMove(event, params)
                    else -> Unit
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // 一指抬起：若仍剩一指，回到拖动态并以剩余指重新记录起点，避免残留位移。
                val remaining = event.pointerCount - 1
                if (gestureMode == GestureMode.PINCH && remaining == 1) {
                    val upId = event.getPointerId(event.actionIndex)
                    if (upId == pointerId1) pointerId1 = pointerId2
                    pointerId2 = -1
                    gestureMode = GestureMode.DRAG_PENDING
                    val idx = event.findPointerIndex(pointerId1)
                    if (idx >= 0) {
                        touchStartRawX = event.getX(idx)
                        touchStartRawY = event.getY(idx)
                        initialParamsX = params.x
                        initialParamsY = params.y
                    }
                    dragging = false
                    persistSizeIfNeeded()
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                finishGesture(params, ended = true)
            }
        }
        return false
    }

    private fun handleDragMove(event: MotionEvent, params: WindowManager.LayoutParams) {
        val thresholdPx = dp(DRAG_THRESHOLD_DP)
        if (!dragging && VScreenOverlayGeometry.hasDragged(
                touchStartRawX, touchStartRawY, event.rawX, event.rawY, thresholdPx
            )) {
            dragging = true
            gestureMode = GestureMode.DRAGGING
        }
        if (dragging) {
            val dx = (event.rawX - touchStartRawX).toInt()
            val dy = (event.rawY - touchStartRawY).toInt()
            params.x = initialParamsX + dx
            params.y = initialParamsY + dy
            reclampExistingView()
        }
    }

    private fun handlePinchMove(event: MotionEvent) {
        val idx1 = event.findPointerIndex(pointerId1)
        val idx2 = event.findPointerIndex(pointerId2)
        if (idx1 < 0 || idx2 < 0) return
        val currentDistance = VScreenOverlayGeometry.pointerDistance(
            event.getX(idx1), event.getY(idx1),
            event.getX(idx2), event.getY(idx2)
        )
        val scale = VScreenOverlayGeometry.pinchScale(
            currentDistance, pinchStartDistancePx, MIN_PINCH_DISTANCE_PX
        )
        val size = VScreenOverlayGeometry.scaleSizeDp(
            pinchStartWidthDp, pinchStartHeightDp, scale, lockAspectRatio = false
        )
        currentWidthDp = size.widthDp
        currentHeightDp = size.heightDp
        updateWindowSizeAndPosition()
        // 捏合只改尺寸；位置保持不变，拖动分支在本次手势序列内不运行。
    }

    private fun finishGesture(params: WindowManager.LayoutParams, ended: Boolean) {
        if (gestureMode == GestureMode.DRAGGING && dragging) {
            persistPosition(params.x, params.y)
        }
        if (gestureMode == GestureMode.PINCH) {
            persistSize()
        }
        if (ended) {
            gestureMode = GestureMode.IDLE
            dragging = false
            pointerId1 = -1
            pointerId2 = -1
            pinchStartDistancePx = 0f
        }
    }

    private fun persistSizeIfNeeded() {
        if (gestureMode == GestureMode.PINCH) persistSize()
    }

    // =====================================================================
    // 手柄触摸：右下角独立拖拽调尺寸
    // =====================================================================

    private fun handleResizeTouch(event: MotionEvent): Boolean {
        val root = rootView ?: return false
        val params = root.layoutParams as? WindowManager.LayoutParams ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handleDragging = false
                handleStartRawX = event.rawX
                handleStartRawY = event.rawY
                handleStartWidthPx = params.width
                handleStartHeightPx = params.height
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - handleStartRawX).toInt()
                val dy = (event.rawY - handleStartRawY).toInt()
                if (!handleDragging && (kotlin.math.abs(dx) + kotlin.math.abs(dy)) > dp(DRAG_THRESHOLD_DP)) {
                    handleDragging = true
                }
                if (handleDragging) {
                    val newWidthPx = (handleStartWidthPx + dx).coerceAtLeast(0)
                    val newHeightPx = (handleStartHeightPx + dy).coerceAtLeast(0)
                    currentWidthDp = VScreenOverlayGeometry.clampWidthDp(
                        VScreenOverlayGeometry.pxToDp(newWidthPx, density())
                    )
                    currentHeightDp = VScreenOverlayGeometry.clampHeightDp(
                        VScreenOverlayGeometry.pxToDp(newHeightPx, density())
                    )
                    updateWindowSizeAndPosition()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (handleDragging) persistSize()
                handleDragging = false
            }
        }
        return true
    }

    // =====================================================================
    // 持久化
    // =====================================================================

    private fun persistPosition(x: Int, y: Int) {
        currentOverlayX = x
        currentOverlayY = y
        persistAppearance()
    }

    private fun persistSize() {
        persistAppearance()
    }

    private fun persistAppearance() {
        val snapshot = settingsRepository.snapshot.overlay
        scope.launch {
            settingsRepository.setOverlayAppearance(
                snapshot.copy(
                    widthDp = currentWidthDp,
                    heightDp = currentHeightDp,
                    opacity = currentOpacity,
                    overlayX = currentOverlayX,
                    overlayY = currentOverlayY
                )
            )
        }
    }

    // =====================================================================
    // 会话状态渲染与帧钩子
    // =====================================================================

    private fun renderOverlayState(state: VScreenOverlayState) {
        latestState = state
        expanded = state.expanded
        takeoverButton?.visibility = if (state.canTakeover) View.VISIBLE else View.GONE
        releaseButton?.visibility = if (state.canReleaseTakeover) View.VISIBLE else View.GONE
        stopButton?.visibility = if (state.canStop) View.VISIBLE else View.GONE

        val leaseText = when (state.lease) {
            VScreenControlLease.USER -> "用户接管中"
            VScreenControlLease.AGENT -> "Agent 操作中"
            VScreenControlLease.NONE -> "空闲"
        }
        subtitleView?.text = if (state.frameAvailable) leaseText else "等待会话帧 · $leaseText"
        applyExpandedUi()
        updateWindowSizeAndPosition()
    }

    /**
     * 注入最新预览帧（Bitmap）。真实 ImageReader 帧泵由后续会话管理器接入后回调本方法；
     * 收起态按 [COLLAPSED_FRAME_INTERVAL_MS] 节流，展开态按 [EXPANDED_FRAME_INTERVAL_MS] 节流，
     * 避免低价值刷新压住主线程。
     */
    fun setFrame(bitmap: Bitmap?) {
        val now = System.currentTimeMillis()
        val interval = if (expanded) EXPANDED_FRAME_INTERVAL_MS else COLLAPSED_FRAME_INTERVAL_MS
        if (now - lastFrameAtMs < interval && previewImage?.drawable != null) return
        lastFrameAtMs = now
        previewImage?.setImageBitmap(bitmap)
    }

    // =====================================================================
    // 系统工具
    // =====================================================================

    private fun density(): Float =
        if (resources.displayMetrics.density > 0f) resources.displayMetrics.density else 1f

    private fun dp(value: Int): Int = VScreenOverlayGeometry.dpToPx(value, density())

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
        reclampExistingView()
    }

    private fun pointerDistance(event: MotionEvent, idx1: Int, idx2: Int): Float =
        VScreenOverlayGeometry.pointerDistance(
            event.getX(idx1), event.getY(idx1),
            event.getX(idx2), event.getY(idx2)
        )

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
            .setContentText("虚拟屏预览悬浮窗运行中")
            .setContentIntent(openApp)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        return runCatching { startForeground(NOTIFICATION_ID, notification) }
            .onFailure { FileLogger.w(TAG, "虚拟屏悬浮窗前台服务启动失败", it); stopSelf() }
            .isSuccess
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "虚拟屏预览悬浮窗",
            NotificationManager.IMPORTANCE_LOW
        ).apply { description = "展示后台虚拟屏实时预览、接管与停止入口" }
        manager.createNotificationChannel(channel)
    }

    private enum class GestureMode {
        IDLE,
        DRAG_PENDING,
        DRAGGING,
        PINCH
    }

    companion object {
        @Volatile
        private var attachedController: VScreenSessionController? = null

        fun attachController(controller: VScreenSessionController) {
            attachedController = controller
        }

        private const val TAG = "VScreenFloatingService"
        private const val CHANNEL_ID = "vscreen_overlay"
        private const val NOTIFICATION_ID = 1021
        private const val EMPTY_STOP_DELAY_MS = 1_500L

        /** 拖动阈值（dp），位移超过该值才进入拖动态，避免点击误拖。 */
        private const val DRAG_THRESHOLD_DP = 8
        private const val BALL_SIZE_DP = 56
        private const val HANDLE_SIZE_DP = 24

        /** 捏合起始间距小于该值（px）时比例兜底为 1，防止分母接近 0。 */
        private const val MIN_PINCH_DISTANCE_PX = 10f

        /** 展开态帧刷新间隔（ms）；收起态胶囊低帧率钩子预留。 */
        private const val EXPANDED_FRAME_INTERVAL_MS = 33L
        private const val COLLAPSED_FRAME_INTERVAL_MS = 250L

        const val ACTION_HIDE = "com.aicode.action.HIDE_VSCREEN_OVERLAY"

        fun show(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            runCatching {
                context.startForegroundService(Intent(context, VScreenFloatingService::class.java))
            }
        }

        fun hide(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, VScreenFloatingService::class.java).setAction(ACTION_HIDE)
                )
            }
        }
    }
}
