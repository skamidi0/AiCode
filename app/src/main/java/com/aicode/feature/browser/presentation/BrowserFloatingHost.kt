package com.aicode.feature.browser.presentation

import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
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
 * 展开窗口可拖动标题栏移动；四条边与四个角都可拖拽缩放。最小化/关闭窗口都只收起为小图标，
 * 不销毁 WebView、不关闭浏览器标签页。图标视觉尺寸固定 24dp，触摸热区放大到 36dp。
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

    var parentWidthPx by remember { mutableIntStateOf(0) }
    var parentHeightPx by remember { mutableIntStateOf(0) }
    var fullscreen by remember { mutableStateOf(false) }

    val latestOffsetX = rememberUpdatedState(offsetX)
    val latestOffsetY = rememberUpdatedState(offsetY)
    val latestWidth = rememberUpdatedState(windowWidth)
    val latestHeight = rememberUpdatedState(windowHeight)

    DisposableEffect(container) {
        container.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        browserManager.attachContainerView(container)
        onDispose { browserManager.detachContainerView(container) }
    }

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

    fun dragOffset(amount: Offset): Pair<Dp, Dp> = with(density) {
        amount.x.toDp() to amount.y.toDp()
    }

    fun resizeAnchor(anchor: ResizeAnchor, amount: Offset) {
        val (dx, dy) = dragOffset(amount)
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
            ResizeAnchor.Top -> {
                height -= dy
                y += dy
            }
            ResizeAnchor.Bottom -> {
                height += dy
            }
            ResizeAnchor.Start -> {
                width -= dx
                x += dx
            }
            ResizeAnchor.End -> {
                width += dx
            }
        }

        width = width.coerceIn(MIN_WINDOW_WIDTH, MAX_WINDOW_WIDTH)
        height = height.coerceIn(MIN_WINDOW_HEIGHT, MAX_WINDOW_HEIGHT)
        clampWindowGeometry(x, y, width, height)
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
                    .padding(start = offsetX, top = offsetY)
                    .size(ICON_TOUCH_TARGET)
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDrag = { change, amount ->
                                change.consume()
                                val (dx, dy) = dragOffset(amount)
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
                                    val (dx, dy) = dragOffset(amount)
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

        if (!fullscreen) {
            ResizeHandle(
                Alignment.TopStart,
                Modifier.fillMaxWidth().height(RESIZE_THICKNESS),
                showDot = false
            ) { resizeAnchor(ResizeAnchor.Top, it) }
            ResizeHandle(
                Alignment.BottomStart,
                Modifier.fillMaxWidth().height(RESIZE_THICKNESS),
                showDot = false
            ) { resizeAnchor(ResizeAnchor.Bottom, it) }
            ResizeHandle(
                Alignment.TopStart,
                Modifier.fillMaxHeight().width(RESIZE_THICKNESS),
                showDot = false
            ) { resizeAnchor(ResizeAnchor.Start, it) }
            ResizeHandle(
                Alignment.TopEnd,
                Modifier.fillMaxHeight().width(RESIZE_THICKNESS),
                showDot = false
            ) { resizeAnchor(ResizeAnchor.End, it) }

            ResizeHandle(
                Alignment.TopStart,
                Modifier.size(RESIZE_CORNER_SIZE)
            ) { resizeAnchor(ResizeAnchor.TopStart, it) }
            ResizeHandle(
                Alignment.TopEnd,
                Modifier.size(RESIZE_CORNER_SIZE)
            ) { resizeAnchor(ResizeAnchor.TopEnd, it) }
            ResizeHandle(
                Alignment.BottomStart,
                Modifier.size(RESIZE_CORNER_SIZE)
            ) { resizeAnchor(ResizeAnchor.BottomStart, it) }
            ResizeHandle(
                Alignment.BottomEnd,
                Modifier.size(RESIZE_CORNER_SIZE)
            ) { resizeAnchor(ResizeAnchor.BottomEnd, it) }
        }
    }
}

@Composable
private fun BoxScope.ResizeHandle(
    alignment: Alignment,
    modifier: Modifier = Modifier,
    showDot: Boolean = true,
    onDrag: (Offset) -> Unit
) {
    Box(
        modifier = Modifier
            .align(alignment)
            .then(modifier)
            .pointerInput(Unit) {
                detectDragGestures(
                    onDrag = { change, amount ->
                        change.consume()
                        onDrag(amount)
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        if (showDot) {
            Box(
                modifier = Modifier
                    .size(12.dp)
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f))
                    .clip(CircleShape)
            )
        }
    }
}

private enum class ResizeAnchor {
    TopStart, TopEnd, BottomStart, BottomEnd, Top, Bottom, Start, End
}

private val ICON_SIZE = 24.dp
private val ICON_TOUCH_TARGET = 36.dp
private val RESIZE_CORNER_SIZE = 48.dp
private val RESIZE_THICKNESS = 24.dp
private val MIN_WINDOW_WIDTH = 260.dp
private val MAX_WINDOW_WIDTH = 520.dp
private val MIN_WINDOW_HEIGHT = 320.dp
private val MAX_WINDOW_HEIGHT = 640.dp
