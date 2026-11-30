package com.aicode.feature.virtualscreen.overlay

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.aicode.feature.virtualscreen.domain.VirtualScreenController
import com.aicode.feature.virtualscreen.domain.VirtualScreenSettings
import kotlin.math.hypot

/** 虚拟屏悬浮窗：AI 操作跟踪、镜像画面、拖动/缩放/全屏/最小化/贴边隐藏。 */
@SuppressLint("ClickableViewAccessibility")
class VirtualScreenOverlayWindow(
    private val controller: VirtualScreenController
) {
    private lateinit var panel: LinearLayout
    private lateinit var icon: TextView
    private lateinit var screenView: ImageView
    private lateinit var placeholder: TextView
    private lateinit var actionView: TextView
    private lateinit var statusView: TextView
    private lateinit var resizeHandle: TextView
    private var mirrorBitmap: Bitmap? = null

    private val windowManager = controller.overlayContext().getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        android.graphics.PixelFormat.TRANSLUCENT
    )
    private var panelAttached = false
    private var iconAttached = false
    private var fullscreen = false
    private var edgeSide = EdgeSide.LEFT

    fun attach() {
        panel = buildPanel()
        icon = buildIcon()
        params.gravity = Gravity.TOP or Gravity.START
        params.x = controller.state.overlayX
        params.y = controller.state.overlayY
    }

    fun render(settings: VirtualScreenSettings) {
        val pxWidth = dp(settings.widthDp)
        val pxHeight = dp(settings.heightDp)
        params.width = if (fullscreen) WindowManager.LayoutParams.MATCH_PARENT else pxWidth
        params.height = if (fullscreen) WindowManager.LayoutParams.MATCH_PARENT else pxHeight
        params.x = settings.overlayX
        params.y = settings.overlayY

        actionView.text = settings.lastAction.ifBlank { "等待 AI 操作" }
        statusView.text = settings.lastDetail.ifBlank {
            if (settings.displayId >= 0) "虚拟屏 #${settings.displayId}" else "虚拟屏尚未创建"
        }
        placeholder.visibility = if (mirrorBitmap == null) View.VISIBLE else View.GONE
        screenView.setImageBitmap(mirrorBitmap)

        when {
            settings.edgeHidden -> {
                showIcon(settings)
                panel.visibility = View.GONE
                icon.visibility = View.VISIBLE
            }
            settings.minimized -> {
                showIcon(settings)
                panel.visibility = View.GONE
                icon.visibility = View.VISIBLE
            }
            else -> {
                showPanel(settings)
                panel.visibility = View.VISIBLE
                icon.visibility = View.GONE
            }
        }
        if (panelAttached) windowManager.updateViewLayout(panel, params)
        if (iconAttached) windowManager.updateViewLayout(icon, params)
    }

    fun renderMirror(bitmap: Bitmap?) {
        mirrorBitmap = bitmap
        if (::screenView.isInitialized) {
            placeholder.visibility = if (bitmap == null) View.VISIBLE else View.GONE
            screenView.setImageBitmap(bitmap)
        }
    }

    fun detach() {
        if (panelAttached) windowManager.removeView(panel)
        if (iconAttached) windowManager.removeView(icon)
        panelAttached = false
        iconAttached = false
    }

    private fun buildPanel(): LinearLayout {
        val root = LinearLayout(context()).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#E6101418"), 18f)
            setPadding(dp(12), dp(12), dp(12), dp(10))
        }
        val header = LinearLayout(context()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context()).apply {
            text = "AI 虚拟屏"
            setTextColor(Color.WHITE)
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val fullButton = smallButton("⛶") {
            fullscreen = !fullscreen
            render(controller.state)
        }
        val minimizeButton = smallButton("—") { controller.setMinimized(true) }
        val stopButton = TextView(context()).apply {
            text = "■ 终止"
            setTextColor(Color.WHITE)
            textSize = 12f
            background = rounded(Color.parseColor("#D93025"), 10f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { controller.requestStop() }
        }
        header.addView(title)
        header.addView(fullButton)
        header.addView(minimizeButton)
        header.addView(stopButton)

        val screenContainer = FrameLayout(context()).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            background = rounded(Color.parseColor("#22FFFFFF"), 14f)
            setOnTouchListener(dragListener(isIcon = false))
        }
        screenView = ImageView(context()).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setOnTouchListener(dragListener(isIcon = false))
        }
        placeholder = TextView(context()).apply {
            text = "AI 启动应用、点击、滑动、截图等操作会在这里显示\n镜像画面就绪后将实时显示虚拟屏内容"
            setTextColor(Color.parseColor("#B3FFFFFF"))
            textSize = 12f
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        actionView = TextView(context()).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(10), dp(8), dp(10), dp(2))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        screenContainer.addView(screenView)
        screenContainer.addView(placeholder)
        screenContainer.addView(actionView)

        statusView = TextView(context()).apply {
            setTextColor(Color.parseColor("#B3FFFFFF"))
            textSize = 11f
            maxLines = 2
            setPadding(0, dp(8), 0, 0)
        }
        resizeHandle = TextView(context()).apply {
            text = "⋮⋮ 拖动缩放"
            setTextColor(Color.parseColor("#B3FFFFFF"))
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
            setOnTouchListener(resizeListener())
        }

        root.addView(header)
        root.addView(screenContainer)
        root.addView(statusView)
        root.addView(resizeHandle)
        attachPanel(root)
        root.setOnTouchListener(dragListener(isIcon = false))
        return root
    }

    private fun buildIcon(): TextView = TextView(context()).apply {
        text = "AI"
        setTextColor(Color.WHITE)
        textSize = 14f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        gravity = Gravity.CENTER
        background = rounded(Color.parseColor("#FF2563EB"), 22f)
        val size = dp(44)
        layoutParams = LinearLayout.LayoutParams(size, size)
        setOnTouchListener(dragListener(isIcon = true))
        attachIcon(this)
    }

    private fun attachPanel(view: View) {
        if (!panelAttached) {
            windowManager.addView(view, params)
            panelAttached = true
        }
    }

    private fun attachIcon(view: View) {
        if (!iconAttached) {
            windowManager.addView(view, params)
            iconAttached = true
        }
    }

    private fun showPanel(settings: VirtualScreenSettings) {
        params.width = if (fullscreen) WindowManager.LayoutParams.MATCH_PARENT else dp(settings.widthDp)
        params.height = if (fullscreen) WindowManager.LayoutParams.MATCH_PARENT else dp(settings.heightDp)
    }

    private fun showIcon(settings: VirtualScreenSettings) {
        params.width = dp(44)
        params.height = dp(44)
        if (edgeSide == EdgeSide.LEFT) params.x = dp(4) else params.x = screenWidth() - dp(48)
        params.y = settings.overlayY
    }

    private fun dragListener(isIcon: Boolean): View.OnTouchListener = object : View.OnTouchListener {
        private var startRawX = 0f
        private var startRawY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startRawX
                    val dy = event.rawY - startRawY
                    if (!dragging && hypot(dx, dy) > dp(6).toFloat()) dragging = true
                    if (dragging) {
                        params.x = (startX + dx.toInt()).coerceAtLeast(0)
                        params.y = (startY + dy.toInt()).coerceAtLeast(0)
                        edgeSide = if (params.x < screenWidth() / 2) EdgeSide.LEFT else EdgeSide.RIGHT
                        controller.setPosition(params.x, params.y)
                        if (panelAttached) windowManager.updateViewLayout(panel, params)
                        if (iconAttached) windowManager.updateViewLayout(icon, params)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging && isIcon) {
                        controller.showOverlay()
                        return true
                    }
                    if (isIcon && (params.x < dp(24) || params.x > screenWidth() - dp(24))) {
                        controller.setEdgeHidden(true)
                    }
                    return true
                }
            }
            return true
        }
    }

    private fun resizeListener(): View.OnTouchListener = object : View.OnTouchListener {
        private var startX = 0f
        private var startY = 0f
        private var startWidth = 0
        private var startHeight = 0

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    startWidth = controller.state.widthDp
                    startHeight = controller.state.heightDp
                }
                MotionEvent.ACTION_MOVE -> {
                    val dxDp = (event.rawX - startX) / density()
                    val dyDp = (event.rawY - startY) / density()
                    val nextWidth = (startWidth + dxDp.toInt()).coerceIn(220, 520)
                    val nextHeight = (startHeight + dyDp.toInt()).coerceIn(300, 900)
                    controller.setSize(nextWidth, nextHeight)
                }
            }
            return true
        }
    }

    private fun smallButton(text: String, onClick: () -> Unit): TextView = TextView(context()).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 12f
        background = rounded(Color.parseColor("#33FFFFFF"), 10f)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setOnClickListener { onClick() }
    }

    private fun context(): android.content.Context = controller.overlayContext()

    private fun screenWidth(): Int = context().resources.displayMetrics.widthPixels

    private fun density(): Float = context().resources.displayMetrics.density

    private fun dp(value: Int): Int = (value * density()).toInt()

    private fun dp(value: Float): Int = (value * density()).toInt()

    private fun rounded(color: Int, radius: Float): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
    }

    private enum class EdgeSide { LEFT, RIGHT }
}
