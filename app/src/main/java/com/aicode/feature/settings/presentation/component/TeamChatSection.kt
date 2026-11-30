package com.aicode.feature.settings.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import compose.icons.FeatherIcons
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.Send
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.AppTextField
import com.aicode.feature.team.presentation.TeamChatViewModel

/**
 * 设置 → 团队群聊：选一个团队，用户发言后成员按顺序各回一段。
 * 纯对话（不挂工具），上下文只保留最近 20 行。
 */
@Composable
internal fun TeamChatSection(
    state: TeamChatViewModel.UiState,
    onSelectTeam: (String) -> Unit,
    onSetRounds: (Int) -> Unit,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onClear: () -> Unit
) {
    var input by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        Text(
            text = if (state.selectedTeam == null) "还没有团队，请先在「团队」页新建"
            else "群成员：" + state.selectedTeam.effectiveMembers().joinToString("、") { it.name } +
                " · 最多 ${state.rounds} 轮，主持人收敛即结束",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (state.selectedTeam != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("讨论轮数", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                listOf(1, 2, 3, 4).forEach { n ->
                    androidx.compose.material3.TextButton(
                        enabled = !state.running,
                        onClick = { onSetRounds(n) }
                    ) { Text(if (state.rounds == n) "● $n" else "$n") }
                }
                Spacer(Modifier.weight(1f))
                Text("队长/主持人会判断收敛", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        if (state.teams.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                state.teams.forEach { team ->
                    androidx.compose.material3.TextButton(onClick = { onSelectTeam(team.name) }) {
                        Text(if (team.name == state.selectedTeam?.name) "● ${team.name}" else team.name)
                    }
                }
            }
        }

        Box(modifier = Modifier.weight(1f)) {
            val listState = androidx.compose.foundation.rememberScrollState()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(listState),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                if (state.lines.isEmpty()) {
                    Spacer(Modifier.height(Spacing.xl))
                    Text(
                        text = "发一条消息，团队成员会依次回应。例如：\"帮我看下这个需求怎么拆任务\"",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                state.lines.forEach { line ->
                    val isUser = line.isUser
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
                    ) {
                        Text(
                            text = line.speaker,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = line.content,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (line.isError) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .padding(top = 2.dp)
                                .fillMaxWidth(0.92f)
                        )
                    }
                }
                if (state.running) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(Spacing.sm))
                        Text("成员正在依次发言…", style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.weight(1f))
                        androidx.compose.material3.TextButton(onClick = onStop) { Text("停止") }
                    }
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            AppTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = stringResource(R.string.team_chat_input_hint),
                modifier = Modifier.weight(1f)
            )
            IconButton(
                enabled = !state.running && input.isNotBlank(),
                onClick = {
                    onSend(input)
                    input = ""
                }
            ) {
                Icon(FeatherIcons.Send, contentDescription = "发送")
            }
            IconButton(enabled = !state.running && state.lines.isNotEmpty(), onClick = onClear) {
                Icon(FeatherIcons.RefreshCw, contentDescription = "清空对话")
            }
        }
    }
}
