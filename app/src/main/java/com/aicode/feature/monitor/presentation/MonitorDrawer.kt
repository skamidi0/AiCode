package com.aicode.feature.monitor.presentation

import android.content.Intent
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.AdaptiveModalBottomSheet
import com.aicode.core.ui.FileOpenExternal
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.loghunter.ui.MainActivity as LogHunterMainActivity
import compose.icons.FeatherIcons
import compose.icons.feathericons.Activity
import compose.icons.feathericons.Image
import compose.icons.feathericons.AlertCircle
import compose.icons.feathericons.ChevronLeft
import compose.icons.feathericons.Clock
import compose.icons.feathericons.Folder
import compose.icons.feathericons.FileText
import compose.icons.feathericons.Pause
import compose.icons.feathericons.Play
import compose.icons.feathericons.Smartphone
import compose.icons.feathericons.Square
import compose.icons.feathericons.Tool
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * AI 后台操控实时监控台右侧抽屉。
 *
 * 主页面：顶部状态条 → 环境状态 → 界面状态预览 → 实时动作流 → 工具调用记录 → 底部控制。
 * 工具目录与操作记录为抽屉内二级页；项目工具跳转到既有插件工具路由。
 */
@Composable
fun MonitorDrawer(
    viewModel: MonitorViewModel,
    onOpenProjectTools: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snapshot by viewModel.snapshot.collectAsStateWithLifecycle()
    val catalog by viewModel.catalogTools.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var page by rememberSaveable { mutableStateOf(MonitorPage.MAIN) }
    var showLogSheet by remember { mutableStateOf(false) }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        when (page) {
            MonitorPage.CATALOG -> MonitorCatalogPage(
                tools = catalog,
                onBack = { page = MonitorPage.MAIN }
            )

            MonitorPage.RECORDS -> MonitorRecordsPage(
                toolCalls = state.toolCalls,
                onBack = { page = MonitorPage.MAIN }
            )

            MonitorPage.MAIN -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(vertical = Spacing.md)
            ) {
                MonitorHeader(
                    onOpenCatalog = { page = MonitorPage.CATALOG },
                    onOpenProjectTools = onOpenProjectTools
                )
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = Spacing.md, vertical = Spacing.xs),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    item { StatusCard(state) }
                    item { EnvCard(state.env, onOpenDiagnostics = {
                        runCatching {
                            context.startActivity(Intent(context, LogHunterMainActivity::class.java))
                        }
                    }) }
                    item { PreviewCard(snapshot) }
                    item {
                        SectionTitle(stringResource(R.string.monitor_flow_title))
                    }
                    if (state.flow.isEmpty()) {
                        item { EmptyHint(stringResource(R.string.monitor_records_empty)) }
                    } else {
                        items(state.flow, key = { it.id }) { entry ->
                            FlowEntryRow(entry)
                        }
                    }
                    item {
                        SectionTitle(stringResource(R.string.monitor_called_tools))
                    }
                    if (state.toolCalls.isEmpty()) {
                        item { EmptyHint(stringResource(R.string.monitor_records_empty)) }
                    } else {
                        items(state.toolCalls, key = { it.id }) { call ->
                            ToolCallRow(call)
                        }
                    }
                    item {
                        BottomControls(
                            state = state,
                            onTogglePause = viewModel::togglePause,
                            onStop = viewModel::stopAgentRun,
                            onOpenForeground = {
                                val ok = viewModel.openTargetApp()
                                if (!ok) {
                                    Toast.makeText(
                                        context,
                                        R.string.monitor_open_foreground_failed,
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            },
                            onViewLogs = { showLogSheet = true },
                            onViewRecords = { page = MonitorPage.RECORDS }
                        )
                    }
                }
            }
        }
    }

    if (showLogSheet) {
        LogFileSheet(
            files = state.logFiles,
            onDismiss = { showLogSheet = false },
            onOpenFile = { file ->
                val opened = FileOpenExternal.open(context, file, "text/plain")
                if (!opened) {
                    Toast.makeText(context, R.string.monitor_log_open_failed, Toast.LENGTH_SHORT).show()
                }
            }
        )
    }
}

private enum class MonitorPage { MAIN, CATALOG, RECORDS }

@Composable
private fun MonitorHeader(
    onOpenCatalog: () -> Unit,
    onOpenProjectTools: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.md, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = FeatherIcons.Activity,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(Spacing.sm))
        Text(
            text = stringResource(R.string.monitor_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f)
        )
        HeaderAction(
            icon = FeatherIcons.Tool,
            label = stringResource(R.string.monitor_catalog_title),
            onClick = onOpenCatalog
        )
        Spacer(Modifier.width(Spacing.xs))
        HeaderAction(
            icon = FeatherIcons.Folder,
            label = stringResource(R.string.monitor_project_tools),
            onClick = onOpenProjectTools
        )
    }
}

@Composable
private fun HeaderAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(Radius.md))
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.sm, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun StatusCard(state: MonitorUiState) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radius.mdLarge),
        color = MaterialTheme.semanticColors.cardSurface,
        tonalElevation = 1.dp
    ) {
        Column(
            modifier = Modifier.padding(Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StageChip(state.stage)
                Spacer(Modifier.weight(1f))
                if (state.paused) {
                    Text(
                        text = stringResource(R.string.monitor_paused_note),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(Spacing.sm))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = FeatherIcons.Clock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = formatElapsed(state.startedAt?.let { System.currentTimeMillis() - it }),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            InfoRow(
                label = stringResource(R.string.monitor_target_app),
                value = state.targetAppLabel ?: state.targetPackage
                    ?: stringResource(R.string.monitor_no_target_app)
            )
            state.targetPackage?.takeIf { it.isNotBlank() }?.let { pkg ->
                InfoRow(label = "Package", value = pkg, muted = true)
            }
            InfoRow(
                label = stringResource(R.string.monitor_task_title),
                value = state.taskTitle.ifBlank { "—" }
            )
            InfoRow(
                label = stringResource(R.string.monitor_last_action),
                value = formatTime(state.lastActionAt)
            )
            state.errorMessage?.takeIf { it.isNotBlank() }?.let { error ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = FeatherIcons.AlertCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun StageChip(stage: MonitorStage) {
    val (labelRes, color) = when (stage) {
        MonitorStage.IDLE -> R.string.monitor_stage_idle to MaterialTheme.colorScheme.onSurfaceVariant
        MonitorStage.LAUNCHING_APP -> R.string.monitor_stage_launching_app to MaterialTheme.colorScheme.primary
        MonitorStage.WAITING_PAGE -> R.string.monitor_stage_waiting_page to MaterialTheme.colorScheme.primary
        MonitorStage.CLICKING -> R.string.monitor_stage_clicking to MaterialTheme.colorScheme.primary
        MonitorStage.INPUTTING -> R.string.monitor_stage_inputting to MaterialTheme.colorScheme.primary
        MonitorStage.WAITING_RESULT -> R.string.monitor_stage_waiting_result to MaterialTheme.colorScheme.primary
        MonitorStage.ERROR -> R.string.monitor_stage_error to MaterialTheme.colorScheme.error
    }
    Surface(
        shape = RoundedCornerShape(Radius.pill),
        color = color.copy(alpha = 0.12f)
    ) {
        Text(
            text = stringResource(labelRes),
            style = MaterialTheme.typography.labelMedium,
            color = color,
            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 4.dp)
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String, muted: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(88.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

private enum class ChipStatus { ON, CHECKING, PENDING, OFF }

@Composable
private fun EnvCard(env: MonitorEnvState?, onOpenDiagnostics: () -> Unit) {
    val rootStatus = when {
        env == null -> ChipStatus.OFF
        !env.rootChecked -> ChipStatus.CHECKING
        env.rootAvailable -> ChipStatus.ON
        else -> ChipStatus.OFF
    }
    val hookStatus = when (env?.hookState) {
        "alive" -> ChipStatus.ON
        "unknown" -> ChipStatus.PENDING
        else -> ChipStatus.OFF
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radius.mdLarge),
        color = MaterialTheme.semanticColors.cardSurface,
        tonalElevation = 1.dp
    ) {
        Column(
            modifier = Modifier.padding(Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            SectionTitle(stringResource(R.string.monitor_env_title))
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                StatusChip(
                    modifier = Modifier.weight(1f),
                    label = stringResource(R.string.monitor_env_a11y),
                    status = if (env?.accessibilityEnabled == true) ChipStatus.ON else ChipStatus.OFF
                )
                StatusChip(
                    modifier = Modifier.weight(1f),
                    label = stringResource(R.string.monitor_env_shizuku),
                    status = if (env?.shizukuState == ShizukuState.READY) ChipStatus.ON else ChipStatus.OFF
                )
                StatusChip(
                    modifier = Modifier.weight(1f),
                    label = stringResource(R.string.monitor_env_root),
                    status = rootStatus,
                    onClick = onOpenDiagnostics
                )
                StatusChip(
                    modifier = Modifier.weight(1f),
                    label = stringResource(R.string.monitor_env_hook),
                    status = hookStatus,
                    suffix = env?.hookAliveCount?.takeIf { it > 0 }?.let {
                        stringResource(R.string.monitor_env_hook_alive, it)
                    },
                    onClick = onOpenDiagnostics
                )
            }
            env?.rootDetail?.takeIf { it.isNotBlank() }?.let { detail ->
                StatusDetailLine(detail)
            }
            env?.hookDetail?.takeIf { it.isNotBlank() }?.let { detail ->
                StatusDetailLine(detail)
            }
            if (env?.rootDetail?.isNotBlank() == true || env?.hookDetail?.isNotBlank() == true) {
                Text(
                    text = stringResource(R.string.monitor_open_diagnostics),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(Radius.md))
                        .clickable(onClick = onOpenDiagnostics)
                        .padding(vertical = 2.dp)
                )
            }
        }
    }
}

@Composable
private fun StatusChip(
    label: String,
    status: ChipStatus,
    modifier: Modifier = Modifier,
    suffix: String? = null,
    onClick: (() -> Unit)? = null
) {
    val color = when (status) {
        ChipStatus.ON -> MaterialTheme.colorScheme.primary
        ChipStatus.CHECKING, ChipStatus.PENDING -> MaterialTheme.colorScheme.onSurfaceVariant
        ChipStatus.OFF -> MaterialTheme.colorScheme.error
    }
    val statusLabel = when (status) {
        ChipStatus.ON -> stringResource(R.string.monitor_env_on)
        ChipStatus.CHECKING -> stringResource(R.string.monitor_root_checking)
        ChipStatus.PENDING -> stringResource(R.string.monitor_hook_pending)
        ChipStatus.OFF -> stringResource(R.string.monitor_env_off)
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(Radius.md))
            .background(color.copy(alpha = 0.08f))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(Spacing.sm),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = suffix ?: statusLabel,
            style = MaterialTheme.typography.labelMedium,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun StatusDetailLine(detail: String) {
    Text(
        text = detail,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun PreviewCard(snapshot: MonitorSnapshot) {
    val bitmap = remember(snapshot.file) {
        snapshot.file?.let { runCatching { BitmapFactory.decodeFile(it.absolutePath) }.getOrNull() }
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radius.mdLarge),
        color = MaterialTheme.semanticColors.cardSurface,
        tonalElevation = 1.dp
    ) {
        Column(
            modifier = Modifier.padding(Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            SectionTitle(stringResource(R.string.monitor_preview_title))
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = stringResource(R.string.monitor_preview_title),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp)
                        .clip(RoundedCornerShape(Radius.md))
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (snapshot.source == "browser") {
                            stringResource(R.string.monitor_source_browser)
                        } else {
                            stringResource(R.string.monitor_preview_native)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(R.string.monitor_screenshot_time) + ": " + formatTime(snapshot.updatedAt),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp)
                        .clip(RoundedCornerShape(Radius.md))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                        .padding(Spacing.md),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = FeatherIcons.Image,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(Modifier.height(Spacing.sm))
                    Text(
                        text = stringResource(R.string.monitor_preview_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(Spacing.xs))
                    Text(
                        text = stringResource(R.string.monitor_preview_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(top = Spacing.xs)
    )
}

@Composable
private fun EmptyHint(text: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(Spacing.md)
        )
    }
}

@Composable
private fun FlowEntryRow(entry: MonitorFlowEntry) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.semanticColors.cardSurface,
        tonalElevation = 1.dp
    ) {
        Row(
            modifier = Modifier.padding(Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatusDot(entry.status)
            Spacer(Modifier.width(Spacing.sm))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (entry.detail.isNotBlank()) {
                    Text(
                        text = entry.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                entry.failureReason?.takeIf { it.isNotBlank() }?.let { reason ->
                    Text(
                        text = reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                StatusLabel(entry.status)
                Text(
                    text = formatElapsed(entry.elapsedMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun StatusDot(status: MonitorEntryStatus) {
    val color = when (status) {
        MonitorEntryStatus.PENDING -> MaterialTheme.colorScheme.onSurfaceVariant
        MonitorEntryStatus.RUNNING -> MaterialTheme.colorScheme.primary
        MonitorEntryStatus.SUCCESS -> MaterialTheme.colorScheme.primary
        MonitorEntryStatus.FAILED -> MaterialTheme.colorScheme.error
    }
    Box(
        modifier = Modifier
            .size(10.dp)
            .background(color, RoundedCornerShape(50))
    )
}

@Composable
private fun StatusLabel(status: MonitorEntryStatus) {
    val res = when (status) {
        MonitorEntryStatus.PENDING -> R.string.monitor_status_pending
        MonitorEntryStatus.RUNNING -> R.string.monitor_status_running
        MonitorEntryStatus.SUCCESS -> R.string.monitor_status_success
        MonitorEntryStatus.FAILED -> R.string.monitor_status_failed
    }
    Text(
        text = stringResource(res),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun ToolCallRow(call: MonitorToolCall) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.semanticColors.cardSurface,
        tonalElevation = 1.dp
    ) {
        Row(
            modifier = Modifier.padding(Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = FeatherIcons.Tool,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(Spacing.sm))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = call.toolName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = call.args.ifBlank { stringResource(R.string.monitor_detail_empty) },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = formatElapsed(call.elapsedMs),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun BottomControls(
    state: MonitorUiState,
    onTogglePause: () -> Unit,
    onStop: () -> Unit,
    onOpenForeground: () -> Unit,
    onViewLogs: () -> Unit,
    onViewRecords: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            OutlinedButton(
                onClick = onTogglePause,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = if (state.paused) FeatherIcons.Play else FeatherIcons.Pause,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(Spacing.xs))
                Text(stringResource(if (state.paused) R.string.monitor_resume else R.string.monitor_pause))
            }
            Button(
                onClick = onStop,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = FeatherIcons.Square,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(Spacing.xs))
                Text(stringResource(R.string.monitor_stop))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            OutlinedButton(
                onClick = onOpenForeground,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = FeatherIcons.Smartphone,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(Spacing.xs))
                Text(stringResource(R.string.monitor_open_foreground), maxLines = 1)
            }
            OutlinedButton(
                onClick = onViewLogs,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = FeatherIcons.FileText,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(Spacing.xs))
                Text(stringResource(R.string.monitor_view_logs))
            }
            OutlinedButton(
                onClick = onViewRecords,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = FeatherIcons.Tool,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(Spacing.xs))
                Text(stringResource(R.string.monitor_view_records), maxLines = 1)
            }
        }
    }
}

@Composable
private fun MonitorCatalogPage(
    tools: List<MonitorToolCatalogItem>,
    onBack: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        SubPageHeader(
            title = stringResource(R.string.monitor_catalog_title),
            onBack = onBack
        )
        if (tools.isEmpty()) {
            EmptyHint(stringResource(R.string.monitor_catalog_empty))
            return
        }
        val grouped = tools.groupBy { it.group.ifBlank { stringResource(R.string.monitor_group_general) } }
        LazyColumn(
            contentPadding = PaddingValues(horizontal = Spacing.md, vertical = Spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            grouped.forEach { (group, items) ->
                item {
                    SectionTitle(group)
                }
                items(items, key = { it.name }) { tool ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(Radius.md),
                        color = MaterialTheme.semanticColors.cardSurface,
                        tonalElevation = 1.dp
                    ) {
                        Column(
                            modifier = Modifier.padding(Spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = tool.name,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = tool.summary.ifBlank { tool.description },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MonitorRecordsPage(
    toolCalls: List<MonitorToolCall>,
    onBack: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        SubPageHeader(
            title = stringResource(R.string.monitor_view_records),
            onBack = onBack
        )
        if (toolCalls.isEmpty()) {
            EmptyHint(stringResource(R.string.monitor_records_empty))
            return
        }
        LazyColumn(
            contentPadding = PaddingValues(horizontal = Spacing.md, vertical = Spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            items(toolCalls, key = { it.id }) { call ->
                ToolCallRow(call)
            }
        }
    }
}

@Composable
private fun SubPageHeader(title: String, onBack: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = FeatherIcons.ChevronLeft,
            contentDescription = stringResource(R.string.monitor_back),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .size(20.dp)
                .clickable(onClick = onBack)
        )
        Spacer(Modifier.width(Spacing.sm))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogFileSheet(
    files: List<File>,
    onDismiss: () -> Unit,
    onOpenFile: (File) -> Unit
) {
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Spacing.md)
        ) {
            SectionTitle(stringResource(R.string.monitor_view_logs))
            Spacer(Modifier.height(Spacing.sm))
            if (files.isEmpty()) {
                EmptyHint(stringResource(R.string.monitor_log_empty))
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    items(files, key = { it.name }) { file ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radius.md))
                                .clickable { onOpenFile(file) }
                                .padding(vertical = Spacing.sm, horizontal = Spacing.xs),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = FeatherIcons.FileText,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(Spacing.sm))
                            Text(
                                text = file.name,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(Spacing.md))
        }
    }
}

private fun formatElapsed(ms: Long?): String {
    if (ms == null || ms < 0) return "—"
    val totalSeconds = ms / 1000
    return "%02d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

private fun formatTime(timestamp: Long?): String {
    if (timestamp == null || timestamp == 0L) return "—"
    return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestamp))
}
