package com.aicode.feature.agent.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.Settings
import compose.icons.feathericons.User
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.AdaptiveModalBottomSheet
import com.aicode.feature.character.domain.CharacterCard

/**
 * 聊天页「角色」底部抽屉：默认角色 + 所有已导入角色卡，点一下即切换（写入 ActiveCharacterRepository，
 * 下一轮请求的系统提示词随之变化）。「管理角色」跳到设置 → 角色卡。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RoleSheet(
    activeId: String?,
    cards: List<CharacterCard>,
    onSelect: (String?) -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit,
    sessionBound: Boolean = false,
    onSetGlobalDefault: () -> Unit = {}
) {
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = Spacing.md),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "角色",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onManage) {
                    Icon(FeatherIcons.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("管理角色")
                }
            }

            Text(
                text = if (sessionBound) "本会话已指定角色，切换只影响当前会话"
                else "当前跟随全局默认角色，切换只影响本会话",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = Spacing.sm)
            )
            RoleRow(
                name = "默认角色",
                description = "不注入人设，使用内置系统提示词",
                selected = activeId == null,
                onClick = { onSelect(null) }
            )
            Spacer(Modifier.size(Spacing.sm))
            cards.forEach { card ->
                RoleRow(
                    avatarUri = card.avatarUri,
                    name = card.name,
                    description = listOf(card.description, card.identityPrompt, card.personality, card.scenario)
                        .asSequence()
                        .map { it.trim() }
                        .firstOrNull { it.isNotBlank() }
                        ?.lineSequence()?.firstOrNull()?.trim()
                        ?.let { if (it.length > 40) it.take(40) + "…" else it }
                        .orEmpty(),
                    selected = card.id == activeId,
                    onClick = { onSelect(card.id) }
                )
                Spacer(Modifier.size(Spacing.xs))
            }
            if (activeId != null) {
                TextButton(onClick = onSetGlobalDefault) {
                    Text("把当前角色设为新会话默认")
                }
            }
            if (cards.isEmpty()) {
                Text(
                    text = "还没有角色卡。点「管理角色」导入酒馆 JSON/PNG，或手动新建。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = Spacing.sm)
                )
            }
        }
    }
}

@Composable
private fun RoleRow(
    avatarUri: String? = null,
    name: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val containerColor = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.04f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(containerColor)
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.md, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        com.aicode.feature.character.presentation.CharacterAvatar(
            avatarUri = avatarUri,
            size = 40.dp
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (description.isNotBlank()) {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (selected) {
            Icon(
                FeatherIcons.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
