package com.aicode.feature.virtualscreen.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.aicode.feature.virtualscreen.domain.VirtualScreenController
import com.aicode.feature.virtualscreen.domain.VirtualScreenSettings
import kotlin.math.roundToInt

/**
 * AI 虚拟屏悬浮窗。
 *
 * 支持拖动、右下角缩放、全屏展开、最小化为图标、贴边隐藏；终止按钮把停止请求交给控制器，
 * 由 AI 工具在命令间隙检查并退出。
 */
internal class VirtualScreenOverlayWindow(
    private val context: Context,
    private val controller: VirtualScreenController
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val panel = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val header = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val titleView = TextView(context)
    private val actionView = TextView(context)
    private val detailView = TextView(context)
    private val placeholderView = TextView(context)
    private val resizeHandle = TextView(context)
    private val icon = TextView(context)

    private val fullscreenButton = TextView(context)
    private val minimizeButton = TextView(context)
    private val stopButton = TextView(context)

    private var layoutParams: WindowManager.LayoutParams? = null
    private var attached = false
    private var fullscreen = false
    private var edgeSide = EDGE_LEFT

    private var dragStartX = 0
    private var dragStartY = 0
    private var touchStartRawX = 0f
    private var touchStartRawY = 0f
    private var resizing = false
    private var resizeStartWidth = 0
    private var resizeStartHeight = 0
    private var resizeStartRawX = 0f
    private var resizeStartRawY = 0f

    fun attach(manager: WindowManager) {
        if (attached) return
        val metrics = context.resources.displayMetrics
        val settings = controller.state
        val width = dp(settings.widthDp)
        val height = dp(settings.heightDp)

        layoutParams = WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (settings.overlayX >= 0) settings.overlayX else dp(24)
            y = if (settings.overlayY >= 0) settings.overlayY else dp(96)
        }

        buildPanel()
        buildIcon()
        manager.addView(panel, layoutParams)
        manager.addView(icon, layoutParams)
        attached = true
    }

    fun render(settings: VirtualScreenSettings) {
        titleView.text = "AI 虚拟屏"
        actionView.text = settings.lastAction.ifBlank { "等待 AI 操作" }
        detailView.text = settings.lastDetail.ifBlank { "操作记录会显示在这里" }

        val showPanel = !settings.minimized && !settings.edgeHidden
        panel.visibility = if (showPanel) View.VISIBLE else View.GONE
        icon.visibility = if (showPanel) View.GONE else View.VISIBLE

        val params = layoutParams ?: return
        if (settings.edgeHidden) {
            val screenWidth = context.resources.displayMetrics.widthPixels
            params.width = dp(EDGE_BAR_DP)
            params.height = dp(220)
            params.x = if (edgeSide == EDGE_RIGHT) screenWidth - params.width else 0
            params.y = dp(120)
        } else if (settings.minimized) {
            params.width = dp(MINIMIZED_DP)
            params.height = dp(MINIMIZED_DP)
        } else if (!fullscreen) {
            params.width = dp(settings.widthDp)
            params.height = dp(settings.heightDp)
        } else {
            params.width = WindowManager.LayoutParams.MATCH_PARENT
            params.height = WindowManager.LayoutParams.MATCH_PARENT
        }
        if (settings.overlayX >= 0 && !settings.edgeHidden) params.x = settings.overlayX
        if (settings.overlayY >= 0 && !settings.edgeHidden) params.y = settings.overlayY
        runCatching { windowManager.updateViewLayout(panel, params) }
        runCatching { windowManager.updateViewLayout(icon, params) }
    }

    fun release() {
        if (!attached) return
    runCatching { windowManager.removeView(panel) }
        runCatching { windowManager.removeView(icon) }
        attached = false
    }

    private fun buildPanel() {
        panel.background = rounded(Color.parseColor("#E61B1F2A"), dp(18))
        panel.setPadding(dp(12), dp(10), dp(12), dp(12))

        titleView.text = "AI 虚拟屏"
        titleView.setTextColor(Color.WHITE)
        titleView.textSize = 14f
        titleView.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        header.addView(titleView)

        fullscreenButton.text = "⛶"
        minimizeButton.text = "—"
        stopButton.text = "■"
        listOf(fullscreenButton, minimizeButton, stopButton).forEach { button ->
            button.setTextColor(Color.WHITE)
            button.textSize = 15f
            button.setPadding(dp(10), dp(4), dp(10), dp(4))
            button.background = rounded(Color.parseColor("#33FFFFFF"), dp(10))
            header.addView(button)
        }
        fullscreenButton.setOnClickListener { fullscreen = !fullscreen; render(controller.state) }
        minimizeButton.setOnClickListener { controller.setMinimized(true) }
        stopButton.setOnClickListener { controller.requestStop() }
        header.setOnTouchListener(::onHeaderTouch)
        panel.addView(header)

        actionView.setTextColor(Color.WHITE)
        actionView.textSize = 14f
        actionView.setPadding(0, dp(10), 0, dp(4))
        panel.addView(actionView)

        detailView.setTextColor(Color.parseColor("#B3FFFFFF"))
        detailView.textSize = 12f
        detailView.maxLines = 3
        panel.addView(detailView)

        placeholderView.text = "虚拟屏画面预览区\nAI 启动应用、点击、滑动、截图等操作会在这里可视化跟踪"
        placeholderView.setTextColor(Color.parseColor("#CCFFFFFF"))
        placeholderView.textSize = 12f
        placeholderView.gravity = Gravity.CENTER
        placeholderView.background = rounded(Color.parseColor("#22FFFFFF"), dp(14))
        placeholderView.layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
        panel.addView(placeholderView)

        resizeHandle.text = "◻"
        resizeHandle.setTextColor(Color.parseColor("#B3FFFFFF"))
        resizeHandle.gravity = Gravity.END or Gravity.BOTTOM
        resizeHandle.setOnTouchListener(::onResizeTouch)
        panel.addView(resizeHandle)
    }

    private fun buildIcon() {
        icon.text = "AI"
        icon.gravity = Gravity.CENTER
        icon.setTextColor(Color.WHITE)
        icon.background = rounded(Color.parseColor("#FF2563EB"), dp(24))
        icon.setOnClickListener { controller.showOverlay() }
    }

    private fun onHeaderTouch(view: View, event: MotionEvent): Boolean {
        val params = layoutParams ?: return false
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                dragStartX = params.x
                dragStartY = params.y
                touchStartRawX = event.rawX
                touchStartRawY = event.rawY
            }
            MotionEvent.ACTION_MOVE -> {
                val newX = (dragStartX + (event.rawX - touchStartRawX)).roundToInt()
                val newY = (dragStartY + (event.rawY - touchStartRawY)).roundToInt()
                val screenWidth = context.resources.displayMetrics.widthPixels
                val screenHeight = context.resources.displayMetrics.heightPixels
                val clampedX = newX.coerceIn(0, (screenWidth - params.width).coerceAtLeast(0))
                val clampedY = newY.coerceIn(0, (screenHeight - params.height).coerceAtLeast(0))
                params.x = clampedX
                params.y = clampedY
                controller.setPosition(clampedX, clampedY)

                if (clampedX <= dp(EDGE_SNAP_DP) || clampedX >= screenWidth - params.width - dp(EDGE_SNAP_DP)) {
                    edgeSide = if (clampedX < screenWidth / 2f) EDGE_LEFT else EDGE_RIGHT
                    controller.setEdgeHidden(true)
                } else {
                    controller.setEdgeHidden(false)
                }
                runCatching { windowManager.updateViewLayout(panel, params) }
            }
        }
        return true
    }

    private fun onResizeTouch(view: View, event: MotionEvent): Boolean {
        val params = layoutParams ?: return false
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                resizing = true
                resizeStartWidth = params.width
                resizeStartHeight = params.height
                resizeStartRawX = event.rawX
                resizeStartRawY = event.rawY
            }
            MotionEvent.ACTION_MOVE -> if (resizing) {
                val widthDp = ((resizeStartWidth + (event.rawX - resizeStartRawX)) / density).roundToInt()
                val heightDp = ((resizeStartHeight + (event.rawY - resizeStartRawY)) / density).roundToInt()
                controller.setSize(widthDp, heightDp)
                render(controller.state)
            }
            MotionEvent.ACTION_UP -> resizing = false
        }
        return true
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private fun rounded(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    private companion object {
        const val EDGE_LEFT = 0
        const val EDGE_RIGHT = 1
        const val EDGE_BAR_DP = 18
        const val MINIMIZED_DP = 56
        const val EDGE_SNAP_DP = 24
    }
}
