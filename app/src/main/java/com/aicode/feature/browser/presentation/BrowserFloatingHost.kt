package com.aicode.feature.browser.presentation

import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.onSizeChanged
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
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
import compose.icons.feathericons.Minimize
import compose.icons.feathericons.X
import kotlin.math.max
import kotlin.math.min

/**
 * 插件唤起的内置浏览器悬浮宿主。
 *
 * 展开时是一个可拖动、可双指缩放的浮动窗口；最小化或关闭窗口都只收起为小图标，不销毁 WebView、
 * 不关闭浏览器标签页。图标尺寸固定 24dp，小于 25dp 的上限。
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

    DisposableEffect(container) {
        browserManager.attachContainerView(container)
        onDispose { browserManager.detachContainerView(container) }
    }

    fun clampGeometry(x: Dp, y: Dp, width: Dp, height: Dp) {
        val widthPx = with(density) { width.toPx() }
        val heightPx = with(density) { height.toPx() }
        val maxX = (parentWidthPx - widthPx).coerceAtLeast(0f)
        val maxY = (parentHeightPx - heightPx).coerceAtLeast(0f)
        val nextX = with(density) { max(0f, min(x.toPx(), maxX)).toDp() }
        val nextY = with(density) { max(0f, min(y.toPx(), maxY)).toDp() }
        onOffsetChange(nextX, nextY)
        onSizeChange(width, height)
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
            Surface(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = offsetX, top = offsetY)
                    .size(ICON_SIZE)
                    .pointerInput(parentWidthPx, parentHeightPx, offsetX, offsetY) {
                        detectDragGestures(
                            onDrag = { change, dragAmount ->
                                change.consume()
                                val dx = with(density) { dragAmount.x.toDp() }
                                val dy = with(density) { dragAmount.y.toDp() }
                                clampGeometry(offsetX + dx, offsetY + dy, windowWidth, windowHeight)
                            }
                        )
                    }
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { onExpand() })
                    },
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            ) {
                Icon(
                    imageVector = FeatherIcons.Globe,
                    contentDescription = "展开浏览器",
                    modifier = Modifier.size(16.dp)
                )
            }
            return@Box
        }

        val title = state.title.ifBlank { state.url }

        Surface(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = offsetX, top = offsetY)
                .size(windowWidth, windowHeight)
                .clip(MaterialTheme.shapes.large)
                .pointerInput(parentWidthPx, parentHeightPx, offsetX, offsetY, windowWidth, windowHeight) {
                    detectTransformGestures { _, _, zoom, _ ->
                        if (zoom == 1f) return@detectTransformGestures
                        val nextWidth = (windowWidth * zoom).coerceIn(MIN_WINDOW_WIDTH, MAX_WINDOW_WIDTH)
                        val nextHeight = (windowHeight * zoom).coerceIn(MIN_WINDOW_HEIGHT, MAX_WINDOW_HEIGHT)
                        clampGeometry(offsetX, offsetY, nextWidth, nextHeight)
                    }
                },
            tonalElevation = 3.dp,
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .pointerInput(parentWidthPx, parentHeightPx, offsetX, offsetY, windowWidth, windowHeight) {
                            detectDragGestures(
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    val dx = with(density) { dragAmount.x.toDp() }
                                    val dy = with(density) { dragAmount.y.toDp() }
                                    clampGeometry(offsetX + dx, offsetY + dy, windowWidth, windowHeight)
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
                    IconButton(onClick = onCollapse) {
                        Icon(FeatherIcons.Minimize, contentDescription = "最小化浏览器")
                    }
                    IconButton(onClick = onCollapse) {
                        Icon(FeatherIcons.X, contentDescription = "关闭浏览器窗口")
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

private val ICON_SIZE = 24.dp
private val MIN_WINDOW_WIDTH = 260.dp
private val MAX_WINDOW_WIDTH = 520.dp
private val MIN_WINDOW_HEIGHT = 320.dp
private val MAX_WINDOW_HEIGHT = 640.dp
