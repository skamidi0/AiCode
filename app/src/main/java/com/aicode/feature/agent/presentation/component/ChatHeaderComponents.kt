package com.aicode.feature.agent.presentation.component

import android.os.Build
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.border
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.feature.agent.domain.model.AgentMode
import com.aicode.feature.onboarding.domain.OnboardingStep
import com.aicode.feature.onboarding.presentation.onboardingTarget
import com.aicode.feature.plugin.domain.PluginUiEntry
import com.aicode.feature.plugin.domain.PluginUiEntryKind
import com.aicode.feature.plugin.presentation.pluginPageIcon
import com.aicode.feature.settings.presentation.component.ModelLogoIcon
import compose.icons.FeatherIcons
import compose.icons.feathericons.Book
import compose.icons.feathericons.Check
import compose.icons.feathericons.GitBranch
import compose.icons.feathericons.Menu
import compose.icons.feathericons.MoreHorizontal
import compose.icons.feathericons.Package
import compose.icons.feathericons.PieChart
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Server
import compose.icons.feathericons.Terminal
import compose.icons.feathericons.User

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatHeader(
    sessionTitle: String,
    modelName: String?,
    inputTokens: Int,
    outputTokens: Int,
    onOpenDrawer: () -> Unit,
    onNewChat: () -> Unit,
    onNavigateToTerminal: () -> Unit,
    onNavigateToGit: () -> Unit,
    onOpenMcpSettings: () -> Unit = {},
    onOpenSkillSettings: () -> Unit = {},
    onOpenUsage: () -> Unit = {},
    onOpenPluginSettings: () -> Unit = {},
    tokenProgress: Float = 0f,
    tokenEstimated: Boolean = false,
    contextUsageDetail: ContextUsageDetail? = null,
    compactionThresholdPercent: Int = 85,
    onCompactContext: () -> Unit = {},
    currentMode: AgentMode,
    onToggleMode: (AgentMode) -> Unit,
    connectionState: com.aicode.feature.agent.domain.container.ConnectionState? = null,
    onReconnect: (() -> Unit)? = null,
    showMenuButton: Boolean = true,
    terminalActive: Boolean = false,
    gitActive: Boolean = false,
    pluginEntries: List<PluginUiEntry> = emptyList(),
    pluginLanguageTag: String = "zh-CN",
    onOpenModelPicker: () -> Unit = {},
    onLongOpenModelSettings: () -> Unit = {},
    onPluginEntry: (PluginUiEntry) -> Unit = {}
) {
    Surface(
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 50.dp)
                    .padding(horizontal = Spacing.sm, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                // 大屏常驻侧栏时隐掉汉堡键：侧栏已经摆在左边，再给个开关反而困惑。
                if (showMenuButton) {
                    CompactHeaderIconButton(
                        icon = FeatherIcons.Menu,
                        contentDescription = stringResource(R.string.chat_open_sidebar),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        onClick = onOpenDrawer,
                        modifier = Modifier.onboardingTarget(OnboardingStep.OPEN_SIDEBAR)
                    )
                } else {
                    Spacer(modifier = Modifier.width(Spacing.sm))
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = sessionTitle,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontSize = 15.sp,
                            lineHeight = 22.sp,
                            fontWeight = FontWeight.Medium
                        ),
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        modifier = Modifier
                            .heightIn(min = 14.dp)
                            .combinedClickable(
                                onClick = onOpenModelPicker,
                                onLongClick = onLongOpenModelSettings,
                                onLongClickLabel = stringResource(R.string.model_icon_long_press_settings)
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                    ) {
                        if (!modelName.isNullOrBlank()) {
                            ModelLogoIcon(modelName = modelName, size = 12.dp)
                        }
                        Text(
                            text = modelName?.takeIf { it.isNotBlank() } ?: stringResource(R.string.chat_no_model_selected),
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                HeaderContextUsageButton(
                    progress = tokenProgress,
                    tokenEstimated = tokenEstimated,
                    detail = contextUsageDetail,
                    thresholdPercent = compactionThresholdPercent,
                    onCompact = onCompactContext,
                    modelName = modelName
                )
                WorkbenchMenuButton(
                    onNewChat = onNewChat,
                    terminalActive = terminalActive,
                    gitActive = gitActive,
                    onNavigateToTerminal = onNavigateToTerminal,
                    onNavigateToGit = onNavigateToGit,
                    onOpenMcpSettings = onOpenMcpSettings,
                    onOpenSkillSettings = onOpenSkillSettings,
                    onOpenUsage = onOpenUsage,
                    onOpenPluginSettings = onOpenPluginSettings,
                    pluginEntries = pluginEntries,
                    pluginLanguageTag = pluginLanguageTag,
                    onPluginEntry = onPluginEntry
                )
            }
            // 远程模式：左边 SSH 连接状态，右边 token 累计统计
            if (connectionState != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.md, vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    ConnectionIndicator(state = connectionState, onReconnect = onReconnect)
                    TokenStats(
                        inputTokens = inputTokens,
                        outputTokens = outputTokens
                    )
                }
            }
        }
    }
}

/** 顶栏工作台菜单：终端 / Git 与插件槽位共用同一个溢出入口，避免顶栏继续挤图标。 */
@Composable
private fun WorkbenchMenuButton(
    onNewChat: () -> Unit,
    terminalActive: Boolean,
    gitActive: Boolean,
    onNavigateToTerminal: () -> Unit,
    onNavigateToGit: () -> Unit,
    onOpenMcpSettings: () -> Unit,
    onOpenSkillSettings: () -> Unit,
    onOpenUsage: () -> Unit,
    onOpenPluginSettings: () -> Unit,
    pluginEntries: List<PluginUiEntry>,
    pluginLanguageTag: String,
    onPluginEntry: (PluginUiEntry) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        CompactHeaderIconButton(
            icon = FeatherIcons.MoreHorizontal,
            contentDescription = stringResource(R.string.common_more),
            tint = if (terminalActive || gitActive) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            onClick = { expanded = true }
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            CompactHeaderMenuItem(
                icon = FeatherIcons.Plus,
                label = stringResource(R.string.chat_new_session),
                active = false,
                onClick = {
                    expanded = false
                    onNewChat()
                }
            )
            CompactHeaderMenuItem(
                icon = FeatherIcons.Terminal,
                label = stringResource(R.string.terminal_title),
                active = terminalActive,
                onClick = {
                    expanded = false
                    onNavigateToTerminal()
                }
            )
            CompactHeaderMenuItem(
                icon = FeatherIcons.GitBranch,
                label = stringResource(R.string.git_title),
                active = gitActive,
                onClick = {
                    expanded = false
                    onNavigateToGit()
                }
            )
            CompactHeaderMenuItem(
                icon = FeatherIcons.Server,
                label = stringResource(R.string.chat_menu_mcp),
                active = false,
                onClick = {
                    expanded = false
                    onOpenMcpSettings()
                }
            )
            CompactHeaderMenuItem(
                icon = FeatherIcons.Book,
                label = stringResource(R.string.chat_menu_skills),
                active = false,
                onClick = {
                    expanded = false
                    onOpenSkillSettings()
                }
            )
            CompactHeaderMenuItem(
                icon = FeatherIcons.PieChart,
                label = stringResource(R.string.chat_menu_usage),
                active = false,
                onClick = {
                    expanded = false
                    onOpenUsage()
                }
            )
            CompactHeaderMenuItem(
                icon = FeatherIcons.Package,
                label = stringResource(R.string.chat_menu_plugins),
                active = false,
                onClick = {
                    expanded = false
                    onOpenPluginSettings()
                }
            )
            if (pluginEntries.isNotEmpty()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                pluginEntries.forEach { entry ->
                    CompactHeaderMenuItem(
                        label = entry.title.resolve(pluginLanguageTag),
                        icon = pluginPageIcon(entry.icon),
                        active = false,
                        onClick = {
                            expanded = false
                            onPluginEntry(entry)
                        }
                    )
                }
            }
        }
    }
}

/** 顶栏上下文用量圆环（··· 左边，固定显示）：点击从圆环下方弹出用量明细。 */
@Composable
private fun HeaderContextUsageButton(
    progress: Float,
    tokenEstimated: Boolean,
    detail: ContextUsageDetail?,
    thresholdPercent: Int,
    onCompact: () -> Unit,
    modelName: String? = null
) {
    var expanded by remember { mutableStateOf(false) }
    var ringCenterX by remember { mutableStateOf(0f) }
    val density = LocalDensity.current
    val screenWidthPx = with(density) { LocalConfiguration.current.screenWidthDp.dp.roundToPx() }
    var bubbleWidthPx by remember { mutableStateOf(with(density) { 340.dp.roundToPx() }) }
    val effectiveDetail = detail ?: ContextUsageDetail(
        usedTokens = 0,
        budgetTokens = 0,
        fileTokens = 0,
        mcpTokens = 0,
        thinkingTokens = 0,
        otherTokens = 0,
        estimated = tokenEstimated
    )

    Box(
        modifier = Modifier.onGloballyPositioned { coords ->
            ringCenterX = coords.positionInRoot().x + coords.size.width / 2f
        }
    ) {
        ContextUsageRing(
            progress = progress,
            tokenEstimated = tokenEstimated,
            onToggle = { expanded = !expanded }
        )
        if (expanded) {
            val dropOffset = with(density) { 32.dp.roundToPx() }
            val horizontalOffset = run {
                val bubbleWidth = bubbleWidthPx
                val screenCenterX = screenWidthPx / 2
                val centeredLeft = screenCenterX - bubbleWidth / 2
                val clampedLeft = centeredLeft.coerceIn(0, (screenWidthPx - bubbleWidth).coerceAtLeast(0))
                val ringCenter = ringCenterX.roundToInt()
                clampedLeft - (ringCenter - bubbleWidth / 2)
            }
            Popup(
                alignment = Alignment.TopCenter,
                offset = IntOffset(horizontalOffset, dropOffset),
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true)
            ) {
                Surface(
                    modifier = Modifier
                        .widthIn(max = 340.dp)
                        .onGloballyPositioned { bubbleWidthPx = it.size.width },
                    shape = RoundedCornerShape(Radius.lg),
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 6.dp,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    ContextUsageDetailCard(
                        detail = effectiveDetail,
                        onCompact = onCompact,
                        onClose = { expanded = false },
                        thresholdPercent = thresholdPercent,
                        modelName = modelName.orEmpty()
                    )
                }
            }
        }
    }
}

/**
 * 上下文用量环（顶栏常驻）：26dp 迷你仪表盘，270° 弧从左下顺时针到右下、底部留 90° 缺口；
 * 颜色按占用程度：无占用白色、≤50% 绿色、≤75% 黄色、>75% 红色。
 */
@Composable
private fun ContextUsageRing(
    progress: Float,
    tokenEstimated: Boolean,
    onToggle: () -> Unit
) {
    val trackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)
    val usageLabel = stringResource(
        if (tokenEstimated) R.string.chat_context_usage_estimated else R.string.chat_context_usage,
        (progress * 100).toInt()
    )
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .clickable(onClick = onToggle)
            .semantics { contentDescription = usageLabel },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(26.dp)) {
            val stroke = 3.dp.toPx()
            val arcSize = size.minDimension - stroke
            val topLeft = Offset(stroke / 2f, stroke / 2f)
            val arcStyle = Stroke(width = stroke, cap = StrokeCap.Round)
            val capCenter = Offset(size.width / 2f, size.height / 2f)
            val radius = arcSize / 2f
            drawArc(
                color = trackColor,
                startAngle = 135f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = topLeft,
                size = Size(arcSize, arcSize),
                style = arcStyle
            )
            if (progress > 0f) {
                val ringColor = contextRingColor(progress)
                val sweep = 270f * progress.coerceIn(0f, 1f)
                drawArc(
                    color = ringColor,
                    startAngle = 135f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = Size(arcSize, arcSize),
                    style = arcStyle
                )
                listOf(135f, 135f + sweep).forEach { angle ->
                    val rad = Math.toRadians(angle.toDouble())
                    drawCircle(
                        color = ringColor,
                        radius = stroke / 2f,
                        center = Offset(
                            capCenter.x + radius * cos(rad).toFloat(),
                            capCenter.y + radius * sin(rad).toFloat()
                        )
                    )
                }
            }
        }
    }
}

/** 上下文用量环颜色：无占用白色、≤50% 绿色、≤75% 黄色、>75% 红色。 */
internal fun contextRingColor(progress: Float): Color = when {
    progress <= 0f -> Color.White
    progress > 0.75f -> Color(0xFFE53935)
    progress > 0.5f -> Color(0xFFF9A825)
    else -> Color(0xFF43A047)
}

/** 顶栏紧凑图标按钮：32dp 点击区 + 18dp 图标，给标题和模型副行留出横向空间。 */
@Composable
private fun CompactHeaderIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .size(32.dp)
            .clip(RoundedCornerShape(Radius.sm))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier.size(28.dp),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/** 顶栏下拉菜单项：36dp 紧凑行高，行间不保留额外空白占位。 */
@Composable
private fun CompactHeaderMenuItem(
    label: String,
    icon: ImageVector?,
    active: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(36.dp)
            .widthIn(min = 112.dp, max = 280.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        if (icon != null) {
            Box(
                modifier = Modifier.width(18.dp),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Box(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (active) {
            Icon(
                FeatherIcons.Check,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun ConnectionIndicator(
    state: com.aicode.feature.agent.domain.container.ConnectionState,
    onReconnect: (() -> Unit)?
) {
    val (dotColor, text) = when (state) {
        com.aicode.feature.agent.domain.container.ConnectionState.CONNECTED ->
            MaterialTheme.colorScheme.primary to stringResource(R.string.chat_ssh_connected)
        com.aicode.feature.agent.domain.container.ConnectionState.CONNECTING ->
            MaterialTheme.colorScheme.tertiary to stringResource(R.string.chat_ssh_connecting)
        com.aicode.feature.agent.domain.container.ConnectionState.FAILED ->
            MaterialTheme.colorScheme.error to stringResource(R.string.chat_ssh_failed)
        com.aicode.feature.agent.domain.container.ConnectionState.DISCONNECTED ->
            MaterialTheme.colorScheme.outline to stringResource(R.string.chat_ssh_disconnected)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (state == com.aicode.feature.agent.domain.container.ConnectionState.FAILED && onReconnect != null) {
            TextButton(
                onClick = onReconnect,
                modifier = Modifier.height(24.dp),
                contentPadding = PaddingValues(horizontal = Spacing.xs)
            ) {
                Text(
                    text = stringResource(R.string.chat_ssh_reconnect),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
private fun TokenStats(inputTokens: Int, outputTokens: Int) {
    val inStr = formatTokenCount(inputTokens.toLong())
    val outStr = formatTokenCount(outputTokens.toLong())
    Text(
        text = "↑$inStr ↓$outStr",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
internal fun RemoteConnectingPlaceholder(
    state: com.aicode.feature.agent.domain.container.ConnectionState
) {
    val text = when (state) {
        com.aicode.feature.agent.domain.container.ConnectionState.CONNECTING -> stringResource(R.string.chat_connecting_remote)
        com.aicode.feature.agent.domain.container.ConnectionState.FAILED -> stringResource(R.string.chat_remote_connect_failed)
        com.aicode.feature.agent.domain.container.ConnectionState.DISCONNECTED -> stringResource(R.string.chat_no_remote_connection)
        com.aicode.feature.agent.domain.container.ConnectionState.CONNECTED -> ""
    }
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            if (state == com.aicode.feature.agent.domain.container.ConnectionState.CONNECTING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
internal fun WelcomeState(
    bottomReserve: Dp,
    pluginEntries: List<PluginUiEntry> = emptyList(),
    languageTag: String = "zh-CN",
    onPluginEntry: (PluginUiEntry) -> Unit = {},
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(
        modifier = modifier.padding(Spacing.xl),
        contentAlignment = Alignment.Center
    ) {
        val targetOffset = minOf(-(maxHeight * 0.13f), -(bottomReserve / 2))
        val animatedOffset by animateDpAsState(
            targetValue = targetOffset,
            animationSpec = if (Build.VERSION.SDK_INT >= 30) snap() else tween(durationMillis = 220),
            label = "welcome-offset"
        )
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            modifier = Modifier.offset(y = animatedOffset)
        ) {
            Text(
                text = stringResource(R.string.chat_placeholder),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(Modifier.height(Spacing.sm))
            Text(
                text = stringResource(R.string.chat_input_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (pluginEntries.isNotEmpty()) {
                Spacer(Modifier.height(Spacing.lg))
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    pluginEntries.take(3).forEach { entry ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            shape = RoundedCornerShape(Radius.sm),
                            modifier = Modifier.widthIn(max = 360.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .clickable { onPluginEntry(entry) }
                                    .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                            ) {
                                Icon(
                                    pluginPageIcon(entry.icon),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = entry.title.resolve(languageTag),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (entry.kind == PluginUiEntryKind.ACTION) {
                                    Text(
                                        text = stringResource(R.string.plugins_entry_action),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}