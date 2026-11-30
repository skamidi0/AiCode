package com.aicode.feature.settings.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.AdaptiveModalBottomSheet
import com.aicode.core.ui.AppTextField
import com.aicode.feature.settings.presentation.TeamAgentOption
import com.aicode.feature.settings.presentation.TeamModelOption
import com.aicode.feature.settings.presentation.TeamProviderOption
import com.aicode.feature.team.domain.TeamDefinition
import com.aicode.feature.team.domain.TeamForm
import com.aicode.feature.team.domain.TeamMember
import compose.icons.FeatherIcons
import compose.icons.feathericons.Edit2
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Trash2
import compose.icons.feathericons.Users

/**
 * 设置 → 团队。
 *
 * 空态与桌面版保持一致：图标方块 + 「还没有团队」 + 一句说明 + 「已编排的团队」 + 「新建团队」。
 * 成员引用的是「子代理」页里已启用（未被禁用）的定义，团队本身只保存编排关系，
 * 群聊执行由 Agent 会话侧消费（本页只做定义管理）。
 */
@Composable
internal fun TeamsSection(
    teams: List<TeamDefinition>,
    agents: List<TeamAgentOption>,
    onOpenCreate: () -> Unit,
    onEdit: (TeamDefinition) -> Unit,
    onDelete: (String) -> Unit
) {
    var teamToDelete by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        if (teams.isEmpty()) {
            Spacer(Modifier.height(Spacing.xl))
            EmptyTeamsState()
        }

        SettingsGroupHeader(text = stringResource(R.string.teams_group_title))
        SettingsGroup {
            if (teams.isEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.teams_empty_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                teams.forEachIndexed { index, team ->
                    if (index > 0) SettingsDivider()
                    SettingsRow(
                        icon = FeatherIcons.Users,
                        title = team.name,
                        subtitle = listOfNotNull(
                            team.description.takeIf { it.isNotBlank() },
                            stringResource(R.string.teams_member_count, team.effectiveMembers().size),
                        team.ownerName.takeIf { it.isNotBlank() }?.let { "群主 $it" }
                        ).joinToString(" · "),
                        onClick = { onEdit(team) },
                        trailing = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { onEdit(team) }) {
                                    Icon(
                                        imageVector = FeatherIcons.Edit2,
                                        contentDescription = "编辑团队",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                IconButton(onClick = { teamToDelete = team.name }) {
                                    Icon(
                                        imageVector = FeatherIcons.Trash2,
                                        contentDescription = stringResource(R.string.teams_delete),
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    )
                }
            }
        }

        if (!teams.isEmpty()) {
            SettingsGroupHeader(text = stringResource(R.string.teams_new))
            SettingsGroup {
                SettingsRow(
                    icon = FeatherIcons.Plus,
                    title = stringResource(R.string.teams_new_team),
                    onClick = onOpenCreate
                )
            }
        } else {
            SettingsGroup {
                SettingsRow(
                    icon = FeatherIcons.Plus,
                    title = stringResource(R.string.teams_new_team),
                    onClick = onOpenCreate
                )
            }
        }

        Text(
            text = stringResource(R.string.teams_footer_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = Spacing.md, top = Spacing.sm)
        )
    }

    if (teamToDelete != null) {
        val name = teamToDelete.orEmpty()
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { teamToDelete = null },
            title = { Text(stringResource(R.string.teams_delete_title)) },
            text = { Text(stringResource(R.string.teams_delete_confirm, name)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    onDelete(name)
                    teamToDelete = null
                }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { teamToDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

}

@Composable
private fun EmptyTeamsState() {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(72.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = FeatherIcons.Users,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(30.dp)
            )
        }
        Spacer(Modifier.height(Spacing.lg))
        Text(
            text = stringResource(R.string.teams_empty_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(Spacing.sm))
        Text(
            text = stringResource(R.string.teams_empty_desc),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = Spacing.xl)
        )
        Spacer(Modifier.height(Spacing.xl))
    }
}

/**
 * 新建团队弹层：名称 + 说明 + 群主 + 成员（子代理或模型）+ 协作方式。
 * 「让 AI 排人」由 ViewModel 调模型生成候选成员，失败原样展示错误，不静默兜底。
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun TeamCreateSheet(
    agents: List<TeamAgentOption>,
    models: List<TeamModelOption>,
    providers: List<TeamProviderOption> = emptyList(),
    existing: TeamDefinition? = null,
    onDismiss: () -> Unit,
    onAutoCompose: (String, (List<TeamMember>?, String?) -> Unit) -> Unit,
    onSave: (TeamForm) -> Unit
) {
    var name by remember(existing?.name) { mutableStateOf(existing?.name.orEmpty()) }
    var description by remember(existing?.name) { mutableStateOf(existing?.description.orEmpty()) }
    var ownerName by remember(existing?.name) { mutableStateOf(existing?.ownerName ?: TeamDefinition.DEFAULT_OWNER_NAME) }
    var ownerAvatar by remember(existing?.name) { mutableStateOf(existing?.ownerAvatar?.takeIf { it.isNotBlank() } ?: AVATAR_PRESETS.first()) }
    var strategy by remember(existing?.name) { mutableStateOf(existing?.strategy.orEmpty()) }
    var members by remember(existing?.name) { mutableStateOf(existing?.effectiveMembers() ?: emptyList()) }
    var showAgentPicker by remember { mutableStateOf(false) }
    var showModelPicker by remember { mutableStateOf(false) }
    var customProviderId by remember { mutableStateOf(providers.firstOrNull()?.id.orEmpty()) }
    var customModel by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var composing by remember { mutableStateOf(false) }
    var composeHint by remember { mutableStateOf<String?>(null) }

    fun addMember(member: TeamMember) {
        if (members.size >= TeamDefinition.MAX_MEMBERS) {
            error = "成员最多 ${TeamDefinition.MAX_MEMBERS} 个"
            return
        }
        if (members.any { it.name.equals(member.name, true) }) {
            error = "已有同名成员「${member.name}」"
            return
        }
        members = members + member
        error = null
    }

    fun toggleLead(index: Int) {
        members = members.mapIndexed { i, m -> m.copy(isLead = i == index && !m.isLead) }
    }

    val sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Text(
                text = if (existing == null) stringResource(R.string.teams_new_team) else "编辑团队",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            AppTextField(
                value = name,
                onValueChange = { if (it.length <= TeamDefinition.MAX_NAME_LENGTH) name = it },
                label = stringResource(R.string.teams_field_name),
                placeholder = stringResource(R.string.teams_field_name_hint)
            )
            AppTextField(
                value = description,
                onValueChange = { if (it.length <= TeamDefinition.MAX_DESCRIPTION_LENGTH) description = it },
                label = stringResource(R.string.teams_field_desc),
                placeholder = stringResource(R.string.teams_field_desc_hint)
            )

            Text("群主", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                AVATAR_PRESETS.forEach { emoji ->
                    Text(
                        text = emoji,
                        fontSize = 22.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                if (ownerAvatar == emoji) MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
                                else androidx.compose.ui.graphics.Color.Transparent
                            )
                            .clickable { ownerAvatar = emoji }
                            .padding(6.dp)
                    )
                }
                androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                AppTextField(
                    value = ownerName,
                    onValueChange = { if (it.length <= 20) ownerName = it },
                    placeholder = "你的显示名",
                    modifier = Modifier.weight(1f)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "团队成员 ${members.size}/${TeamDefinition.MAX_MEMBERS}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
                androidx.compose.material3.TextButton(
                    enabled = !composing,
                    onClick = {
                        composing = true
                        composeHint = null
                        onAutoCompose(description) { composed, err ->
                            composing = false
                            if (composed.isNullOrEmpty()) {
                                composeHint = err ?: "AI 没有给出可用成员"
                            } else {
                                members = composed.take(TeamDefinition.MAX_MEMBERS)
                                composeHint = "AI 已排好 ${composed.size} 人，可再手动调整"
                            }
                        }
                    }
                ) { Text(if (composing) "编排中…" else "让 AI 排人") }
            }
            Text(
                text = composeHint ?: "按团队说明自动挑选子代理并分配角色；也可以手动从子代理或模型添加。",
                style = MaterialTheme.typography.bodySmall,
                color = if (composeHint?.startsWith("AI 已") == true) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (members.isEmpty()) {
                Text(
                    text = "还没有成员，先添加子代理或模型。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                SettingsGroup {
                    members.forEachIndexed { index, member ->
                        if (index > 0) SettingsDivider()
                        SettingsRow(
                            title = (if (member.isLead) "★ " else "") + member.name,
                            subtitle = member.subtitle + if (member.prompt.isNotBlank()) " · ${member.prompt}" else "",
                            onClick = { toggleLead(index) },
                            trailing = {
                                Text(
                                    text = "移除",
                                    color = MaterialTheme.colorScheme.error,
                                    fontSize = 12.sp,
                                    modifier = Modifier
                                        .clickable { members = members.filterIndexed { i, _ -> i != index } }
                                        .padding(6.dp)
                                )
                            }
                        )
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                androidx.compose.material3.OutlinedButton(
                    enabled = members.size < TeamDefinition.MAX_MEMBERS,
                    onClick = { showAgentPicker = !showAgentPicker; showModelPicker = false }
                ) { Text("从子代理添加") }
                androidx.compose.material3.OutlinedButton(
                    enabled = members.size < TeamDefinition.MAX_MEMBERS && providers.isNotEmpty(),
                    onClick = { showModelPicker = !showModelPicker; showAgentPicker = false }
                ) { Text("从模型添加") }
            }

            if (showAgentPicker) {
                if (agents.isEmpty()) {
                    Text("没有可用子代理", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                } else {
                    SettingsGroup {
                        agents.forEachIndexed { index, agent ->
                            if (index > 0) SettingsDivider()
                            SettingsRow(
                                title = agent.name,
                                subtitle = agent.description.takeIf { it.isNotBlank() },
                                onClick = {
                                    addMember(TeamMember(name = agent.name, agent = agent.name))
                                    showAgentPicker = false
                                }
                            )
                        }
                    }
                }
            }

            if (showModelPicker) {
                if (models.isNotEmpty()) {
                    SettingsGroup {
                        models.take(80).forEachIndexed { index, option ->
                            if (index > 0) SettingsDivider()
                            SettingsRow(
                                title = option.model,
                                subtitle = option.providerName,
                                onClick = {
                                    addMember(
                                        TeamMember(
                                            name = option.model.take(TeamDefinition.MAX_NAME_LENGTH),
                                            providerId = option.providerId,
                                            model = option.model
                                        )
                                    )
                                    showModelPicker = false
                                }
                            )
                        }
                    }
                }

                Text(
                    "自定义绑定模型",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    "提供商列表里没有的模型，可以手动填模型名直接绑定；请求会按所选提供商 + 这个模型名发送。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (providers.isEmpty()) {
                    Text("没有可用的 AI 提供商", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        providers.forEach { provider ->
                            androidx.compose.material3.TextButton(
                                onClick = { customProviderId = provider.id }
                            ) {
                                Text(if (customProviderId == provider.id) "● ${provider.name}" else provider.name)
                            }
                        }
                    }
                    AppTextField(
                        value = customModel,
                        onValueChange = { customModel = it },
                        label = "模型名（例如 deepseek-v4.1-flash）",
                        placeholder = "按提供商实际接受的模型名填写"
                    )
                    androidx.compose.material3.OutlinedButton(
                        enabled = customModel.isNotBlank() && customProviderId.isNotBlank(),
                        onClick = {
                            val provider = providers.firstOrNull { it.id == customProviderId }
                            if (provider != null) {
                                addMember(
                                    TeamMember(
                                        name = customModel.trim().take(TeamDefinition.MAX_NAME_LENGTH),
                                        providerId = provider.id,
                                        model = customModel.trim()
                                    )
                                )
                                customModel = ""
                            }
                        }
                    ) { Text("添加自定义模型成员") }
                }
            }

            AppTextField(
                value = strategy,
                onValueChange = { if (it.length <= TeamDefinition.MAX_STRATEGY_LENGTH) strategy = it },
                label = "协作方式",
                placeholder = "例如：先各自给方案，队长汇总；有分歧时列出依据，不要和稀泥",
                singleLine = false
            )

            error?.let {
                Text(text = it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                androidx.compose.material3.TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f)
                ) { Text(stringResource(R.string.common_cancel)) }
                androidx.compose.material3.Button(
                    onClick = {
                        error = when {
                            !TeamDefinition.isValidName(name) -> "团队名需 1~40 字符，且不含 / \\ : * ? \" < > |"
                            members.isEmpty() -> "至少添加一个成员"
                            else -> null
                        }
                        if (error == null) {
                            onSave(
                                TeamForm(
                                    name = name.trim(),
                                    description = description.trim(),
                                    ownerName = ownerName.trim().ifBlank { TeamDefinition.DEFAULT_OWNER_NAME },
                                    ownerAvatar = ownerAvatar,
                                    members = members,
                                    strategy = strategy.trim()
                                )
                            )
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text(stringResource(R.string.teams_save)) }
            }
        }
    }
}

private val AVATAR_PRESETS = listOf("🦊", "🐼", "🐯", "🦉", "🤖", "🐧")
