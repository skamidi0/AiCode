package com.aicode.feature.browser.presentation

import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aicode.feature.agent.domain.tool.browser.BrowserManager
import compose.icons.FeatherIcons
import compose.icons.feathericons.Globe
import compose.icons.feathericons.Maximize
import compose.icons.feathericons.Minimize
import compose.icons.feathericons.X
import kotlin.math.max
import kotlin.math.min

/**
 * 插件唤起的内置浏览器悬浮宿主。
 *
 * 展开窗口可拖动标题栏移动；四个角使用原生 View 拖拽缩放，避免 WebView 抢占触摸事件。
 * 最小化/关闭窗口都只收起为小图标，不销毁 WebView、不关闭浏览器标签页。
 */
@Composable
fun BrowserFloatingHost(
    browserManager: BrowserManager,
    expanded: Boolean,
    offsetX: Dp,
    offsetY: Dp,
    windowWidth: Dp,
    windowHeight: Dp,
    onOffsetChange: (Dp, Dp) -> Unit,
    onSizeChange: (Dp, Dp) -> Unit,
    onExpand: () -> Unit,
    onCollapse: () -> Unit
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val state by browserManager.state.collectAsStateWithLifecycle()
    val container = remember { FrameLayout(context) }
    val windowFrame = remember {
        FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
    }
    val webContainer = remember { FrameLayout(context) }
    val resizeHandles = remember { mutableStateListOf<View>() }

    var parentWidthPx by remember { mutableIntStateOf(0) }
    var parentHeightPx by remember { mutableIntStateOf(0) }
    var fullscreen by remember { mutableStateOf(false) }

    val latestOffsetX = rememberUpdatedState(offsetX)
    val latestOffsetY = rememberUpdatedState(offsetY)
    val latestWidth = rememberUpdatedState(windowWidth)
    val latestHeight = rememberUpdatedState(windowHeight)
    val colorScheme = MaterialTheme.colorScheme

    fun clampWindowGeometry(x: Dp, y: Dp, width: Dp, height: Dp) {
        val widthPx = with(density) { width.toPx() }
        val heightPx = with(density) { height.toPx() }
        val maxX = (parentWidthPx - widthPx).coerceAtLeast(0f)
        val maxY = (parentHeightPx - heightPx).coerceAtLeast(0f)
        val nextX = with(density) { max(0f, min(x.toPx(), maxX)).toDp() }
        val nextY = with(density) { max(0f, min(y.toPx(), maxY)).toDp() }
        onOffsetChange(nextX, nextY)
        onSizeChange(width, height)
    }

    fun clampIconGeometry(x: Dp, y: Dp) {
        val iconPx = with(density) { ICON_TOUCH_TARGET.toPx() }
        val maxX = (parentWidthPx - iconPx).coerceAtLeast(0f)
        val maxY = (parentHeightPx - iconPx).coerceAtLeast(0f)
        val nextX = with(density) { max(0f, min(x.toPx(), maxX)).toDp() }
        val nextY = with(density) { max(0f, min(y.toPx(), maxY)).toDp() }
        onOffsetChange(nextX, nextY)
        onSizeChange(latestWidth.value, latestHeight.value)
    }

    fun resizeAnchor(anchor: ResizeAnchor, rawDelta: Offset) {
        val dx = with(density) { rawDelta.x.toDp() }
        val dy = with(density) { rawDelta.y.toDp() }
        var x = latestOffsetX.value
        var y = latestOffsetY.value
        var width = latestWidth.value
        var height = latestHeight.value

        when (anchor) {
            ResizeAnchor.TopStart -> {
                width -= dx
                height -= dy
                x += dx
                y += dy
            }
            ResizeAnchor.TopEnd -> {
                width += dx
                height -= dy
                y += dy
            }
            ResizeAnchor.BottomStart -> {
                width -= dx
                height += dy
                x += dx
            }
            ResizeAnchor.BottomEnd -> {
                width += dx
                height += dy
            }
        }

        width = width.coerceIn(MIN_WINDOW_WIDTH, MAX_WINDOW_WIDTH)
        height = height.coerceIn(MIN_WINDOW_HEIGHT, MAX_WINDOW_HEIGHT)
        clampWindowGeometry(x, y, width, height)
    }

    DisposableEffect(container, windowFrame, webContainer, density) {
        container.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        if (windowFrame.parent == null) {
            container.addView(
                windowFrame,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        if (webContainer.parent == null) {
            windowFrame.addView(
                webContainer,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        browserManager.attachContainerView(webContainer)

        val handleSizePx = with(density) { RESIZE_CORNER_SIZE.toPx() }.toInt()
        val handleColor = colorScheme.primary.copy(alpha = 0.18f).toArgb()
        listOf(
            ResizeAnchor.TopStart,
            ResizeAnchor.TopEnd,
            ResizeAnchor.BottomStart,
            ResizeAnchor.BottomEnd
        ).forEach { anchor ->
            val gravity = when (anchor) {
                ResizeAnchor.TopStart -> Gravity.TOP or Gravity.START
                ResizeAnchor.TopEnd -> Gravity.TOP or Gravity.END
                ResizeAnchor.BottomStart -> Gravity.BOTTOM or Gravity.START
                ResizeAnchor.BottomEnd -> Gravity.BOTTOM or Gravity.END
            }
            val handle = View(context).apply {
                layoutParams = FrameLayout.LayoutParams(handleSizePx, handleSizePx, gravity)
                setBackgroundColor(handleColor)
                isClickable = true
                isFocusable = true
                setOnTouchListener(
                    CornerResizeListener(anchor) { a, o -> resizeAnchor(a, o) }
                )
            }
            windowFrame.addView(handle)
            handle.bringToFront()
            resizeHandles.add(handle)
        }

        onDispose {
            browserManager.detachContainerView(webContainer)
            resizeHandles.clear()
        }
    }

    LaunchedEffect(webContainer, expanded, state.activeTabId) {
        if (expanded) {
            browserManager.attachContainerView(webContainer)
        }
    }

    SideEffect {
        val lp = windowFrame.layoutParams as FrameLayout.LayoutParams
        lp.gravity = Gravity.TOP or Gravity.START
        if (fullscreen) {
            lp.width = FrameLayout.LayoutParams.MATCH_PARENT
            lp.height = FrameLayout.LayoutParams.MATCH_PARENT
            lp.leftMargin = 0
            lp.topMargin = 0
        } else {
            lp.width = with(density) { windowWidth.toPx() }.toInt()
            lp.height = with(density) { windowHeight.toPx() }.toInt()
            lp.leftMargin = with(density) { offsetX.toPx() }.toInt()
            lp.topMargin = with(density) { offsetY.toPx() }.toInt()
        }
        windowFrame.layoutParams = lp
        resizeHandles.forEach { it.visibility = if (fullscreen) View.GONE else View.VISIBLE }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { size ->
                parentWidthPx = size.width
                parentHeightPx = size.height
            }
    ) {
        if (!expanded) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(start = offsetX, top = offsetY)
                    .size(ICON_TOUCH_TARGET)
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDrag = { change, amount ->
                                change.consume()
                                val dx = with(density) { amount.x.toDp() }
                                val dy = with(density) { amount.y.toDp() }
                                clampIconGeometry(
                                    latestOffsetX.value + dx,
                                    latestOffsetY.value + dy
                                )
                            }
                        )
                    }
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { onExpand() })
                    }
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = FeatherIcons.Globe,
                            contentDescription = "展开浏览器",
                            modifier = Modifier.size(ICON_SIZE)
                        )
                    }
                }
            }
            return@Box
        }

        val title = state.title.ifBlank { state.url }

        Surface(
            modifier = Modifier
                .align(Alignment.TopStart)
                .then(
                    if (fullscreen) {
                        Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                    } else {
                        Modifier
                            .padding(start = offsetX, top = offsetY)
                            .size(windowWidth, windowHeight)
                    }
                )
                .clip(MaterialTheme.shapes.large),
            tonalElevation = 3.dp,
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDrag = { change, amount ->
                                    change.consume()
                                    val dx = with(density) { amount.x.toDp() }
                                    val dy = with(density) { amount.y.toDp() }
                                    clampWindowGeometry(
                                        latestOffsetX.value + dx,
                                        latestOffsetY.value + dy,
                                        latestWidth.value,
                                        latestHeight.value
                                    )
                                }
                            )
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Start
                ) {
                    Icon(
                        imageVector = FeatherIcons.Globe,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = title,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    IconButton(onClick = { fullscreen = !fullscreen }) {
                        Icon(
                            imageVector = if (fullscreen) FeatherIcons.Minimize else FeatherIcons.Maximize,
                            contentDescription = if (fullscreen) "退出全屏浏览器" else "全屏浏览器"
                        )
                    }
                    IconButton(onClick = onCollapse) {
                        Icon(FeatherIcons.X, contentDescription = "关闭浏览器窗口并收起为图标")
                    }
                }

                AndroidView(
                    factory = { container },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

private class CornerResizeListener(
    private val anchor: ResizeAnchor,
    private val onResize: (ResizeAnchor, Offset) -> Unit
) : View.OnTouchListener {
    private var lastRawX = 0f
    private var lastRawY = 0f

    override fun onTouch(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.parent?.requestDisallowInterceptTouchEvent(true)
                lastRawX = event.rawX
                lastRawY = event.rawY
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                view.parent?.requestDisallowInterceptTouchEvent(true)
                val rawDx = event.rawX - lastRawX
                val rawDy = event.rawY - lastRawY
                lastRawX = event.rawX
                lastRawY = event.rawY
                onResize(anchor, Offset(rawDx, rawDy))
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> return true
        }
        return true
    }
}

private enum class ResizeAnchor {
    TopStart, TopEnd, BottomStart, BottomEnd
}

private val ICON_SIZE = 24.dp
private val ICON_TOUCH_TARGET = 36.dp
private val RESIZE_CORNER_SIZE = 64.dp
private val MIN_WINDOW_WIDTH = 260.dp
private val MAX_WINDOW_WIDTH = 520.dp
private val MIN_WINDOW_HEIGHT = 320.dp
private val MAX_WINDOW_HEIGHT = 640.dp
