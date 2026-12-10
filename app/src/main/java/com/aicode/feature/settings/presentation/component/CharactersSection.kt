package com.aicode.feature.settings.presentation.component

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ResolveInfo
import android.net.Uri
import android.widget.Toast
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import android.os.Environment
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.Cpu
import compose.icons.feathericons.MoreVertical
import compose.icons.feathericons.Database
import compose.icons.feathericons.Image
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Share2
import compose.icons.feathericons.User
import compose.icons.feathericons.Trash2
import compose.icons.feathericons.Upload
import com.aicode.R
import com.aicode.core.util.MultipleGetContentContract
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.AdaptiveModalBottomSheet
import com.aicode.core.ui.AppTextField
import com.aicode.feature.character.domain.CharacterCard
import com.aicode.feature.character.domain.CharacterCardCodec
import com.aicode.feature.settings.presentation.CharactersViewModel
import com.aicode.feature.character.presentation.CharacterAvatar
import java.io.File

/**
 * 设置 → 角色卡。
 *
 * 空态 + 列表 + 新建/编辑弹层；支持从文件导入酒馆 v1/v2 JSON 或 PNG（chara 段），
 * 导出统一为 v2 JSON 并走系统分享。模型/记忆空间绑定字段已预留，本页暂不提供选择器。
 */
@Composable
internal fun CharactersSection(
    cards: List<CharacterCard>,
    onRefresh: () -> Unit,
    onSave: (
        existingId: String?,
        name: String,
        description: String,
        personality: String,
        scenario: String,
        firstMessage: String,
        exampleDialogue: String,
        identityPrompt: String,
        tags: String,
        onDone: () -> Unit
    ) -> Unit,
    onDelete: (String) -> Unit,
    onImport: (List<android.net.Uri>) -> Unit,
    onExport: (CharacterCard, String, (File) -> Unit) -> Unit,
    activeId: String? = null,
    modelOptions: List<CharactersViewModel.ModelOption> = emptyList(),
    onSetActive: (String?) -> Unit = {},
    onBind: (cardId: String, providerId: String?, model: String?) -> Unit = { _, _, _ -> },
    memoryOptions: List<String> = emptyList(),
    onBindMemory: (cardId: String, name: String?) -> Unit = { _, _ -> },
    onPickAvatar: (cardId: String, uri: android.net.Uri) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    var editing by remember { mutableStateOf<CharacterCard?>(null) }
    var cardToDelete by remember { mutableStateOf<String?>(null) }
    var bindingCard by remember { mutableStateOf<CharacterCard?>(null) }
    var memoryCard by remember { mutableStateOf<CharacterCard?>(null) }
    var exportPickerOpen by remember { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<Pair<CharacterCard, File>?>(null) }

    val importPicker = rememberLauncherForActivityResult(MultipleGetContentContract()) { uris ->
        if (uris.isNotEmpty()) onImport(uris)
    }
    val importFallback = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) onImport(uris)
    }

    var showEditorSheet by remember { mutableStateOf(false) }
    if (showEditorSheet) {
        CharacterEditorSheet(
            initial = editing,
            onDismiss = { showEditorSheet = false },
            onSave = { id, name, desc, personality, scenario, first, example, identity, tags ->
                onSave(id, name, desc, personality, scenario, first, example, identity, tags) {
                    showEditorSheet = false
                }
            },
            onPickAvatar = editing?.let { card -> { uri -> onPickAvatar(card.id, uri) } }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        if (cards.isEmpty()) {
            Spacer(Modifier.height(Spacing.xl))
            EmptyCharactersState()
        }

        SettingsGroupHeader(text = stringResource(R.string.characters_group_title))
        SettingsGroup {
            if (cards.isEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg, vertical = Spacing.md)
                ) {
                    Text(
                        text = stringResource(R.string.characters_empty_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                cards.forEachIndexed { index, card ->
                    if (index > 0) SettingsDivider()
                    // 按卡 id 分组：列表重排序后，行内的菜单展开状态不会跟着位置迁移到另一张卡。
                    key(card.id) {
                    CharacterCardRow(
                        card = card,
                        isActive = card.id == activeId,
                        subtitle = buildString {
                            val bound = card.model?.takeIf { it.isNotBlank() }
                            append(if (bound != null) "模型 $bound" else "跟随会话默认模型")
                            // 简介来源按优先级回退：人设描述 → 身份正文 → 性格/场景/开场白，避免导入后一片空白。
                            val desc = listOf(card.description, card.identityPrompt, card.personality, card.scenario, card.firstMessage)
                                .asSequence()
                                .map { it.trim() }
                                .firstOrNull { it.isNotBlank() }
                                ?.let { firstMeaningfulLine(it, 18) }
                            if (desc != null) append(" · $desc")
                        },
                        onClick = {
                            editing = card
                            showEditorSheet = true
                        },
                        onToggleActive = { onSetActive(if (card.id == activeId) null else card.id) },
                        onBindModel = { bindingCard = card },
                        onBindMemory = { memoryCard = card },
                        onShare = {
                            onExport(card, "zip") { file ->
                                val publicFile = copyToPublicExport(file, card.name) ?: file
                                shareFile(context, publicFile, card.name)
                            }
                        },
                        onDelete = { cardToDelete = card.id }
                    )
                    }
                }
            }
        }

        SettingsGroupHeader(text = stringResource(R.string.characters_add_group))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Plus,
                title = stringResource(R.string.characters_new),
                onClick = {
                    editing = null
                    showEditorSheet = true
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Upload,
                title = stringResource(R.string.characters_import),
                subtitle = stringResource(R.string.characters_import_desc),
                onClick = {
                    try {
                        importPicker.launch("*/*")
                    } catch (_: Exception) {
                        importFallback.launch(arrayOf("*/*"))
                    }
                }
            )
            if (cards.isNotEmpty()) {
                SettingsDivider()
                SettingsRow(
                    icon = FeatherIcons.Share2,
                    title = "导出角色卡（带头像）",
                    subtitle = "选择角色卡，JSON 文件会连同头像图片一起导出",
                    onClick = { exportPickerOpen = true }
                )
            }
        }

        Text(
            text = stringResource(R.string.characters_footer_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = Spacing.md, top = Spacing.sm)
        )
    }

    memoryCard?.let { card ->
        CardMemorySheet(
            card = card,
            options = memoryOptions,
            onDismiss = { memoryCard = null },
            onPick = { name ->
                onBindMemory(card.id, name)
                memoryCard = null
            }
        )
    }

    bindingCard?.let { card ->
        CardBindingSheet(
            card = card,
            options = modelOptions,
            onDismiss = { bindingCard = null },
            onPick = { providerId, model ->
                onBind(card.id, providerId, model)
                bindingCard = null
            }
        )
    }

    if (exportPickerOpen) {
        CardExportSheet(
            cards = cards,
            onDismiss = { exportPickerOpen = false },
            onPick = { card, format ->
                onExport(card, format) { file -> pendingExport = card to file }
                exportPickerOpen = false
            }
        )
    }

    pendingExport?.let { (card, file) ->
        val publicFile = remember(file) { copyToPublicExport(file, card.name) }
        AlertDialog(
            onDismissRequest = { pendingExport = null },
            title = { Text("导出角色卡") },
            text = {
                Text(
                    if (publicFile != null) {
                        "JSON 已保存到：\n${publicFile.absolutePath}\n可直接用 MT 管理器定位打开，也可以走系统分享。"
                    } else {
                        "文件已导出；若 MT 无法定位，可改用系统分享保存。"
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val target = publicFile ?: file
                    if (!openInMt(context, target, card.name)) {
                        Toast.makeText(context, "未能拉起 MT，文件路径：${target.absolutePath}", Toast.LENGTH_LONG).show()
                        shareFile(context, target, card.name)
                    }
                    pendingExport = null
                }) { Text("MT 管理器") }
            },
            dismissButton = {
                TextButton(onClick = {
                    shareFile(context, file, card.name)
                    pendingExport = null
                }) { Text("系统分享") }
            }
        )
    }

    cardToDelete?.let { id ->
        val name = cards.firstOrNull { it.id == id }?.name.orEmpty()
        AlertDialog(
            onDismissRequest = { cardToDelete = null },
            title = { Text(stringResource(R.string.characters_delete_title)) },
            text = { Text(stringResource(R.string.characters_delete_confirm, name)) },
            confirmButton = {
                TextButton(onClick = {
                    onDelete(id)
                    cardToDelete = null
                }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { cardToDelete = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}

/** 角色卡的模型绑定选择器：跟随会话默认，或显式指定某个提供商的模型。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CardBindingSheet(
    card: CharacterCard,
    options: List<CharactersViewModel.ModelOption>,
    onDismiss: () -> Unit,
    onPick: (providerId: String?, model: String?) -> Unit,
) {
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Text(
                text = "为「${card.name}」绑定模型",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(vertical = Spacing.md)
            )
            SettingsGroup {
                SettingsRow(
                    icon = FeatherIcons.Cpu,
                    title = "跟随会话默认",
                    subtitle = "聊天时使用当前会话选中的模型",
                    onClick = { onPick(null, null) }
                )
                if (options.isNotEmpty()) {
                    SettingsDivider()
                }
                options.forEachIndexed { index, option ->
                    if (index > 0) SettingsDivider()
                    SettingsRow(
                        icon = FeatherIcons.Cpu,
                        title = option.model,
                        subtitle = if (card.providerId == option.providerId && card.model == option.model)
                            "● 已绑定 · ${option.providerName}" else option.providerName,
                        onClick = { onPick(option.providerId, option.model) }
                    )
                }
            }
            if (options.isEmpty()) {
                Text(
                    text = "还没有可用的提供商或模型，请先在「AI 供应商」里添加。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = Spacing.sm)
                )
            }
        }
    }
}

/** 角色卡导出选择器：每张卡单独导出，头像随 JSON 一起打包。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CardExportSheet(
    cards: List<CharacterCard>,
    onDismiss: () -> Unit,
    onPick: (CharacterCard, String) -> Unit
) {
    var selectedCard by remember { mutableStateOf<CharacterCard?>(null) }
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Text(
                text = "导出角色卡（带头像）",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(vertical = Spacing.md)
            )
            SettingsGroup {
                cards.forEachIndexed { index, card ->
                    if (index > 0) SettingsDivider()
                    SettingsRow(
                        icon = FeatherIcons.User,
                        title = card.name,
                        subtitle = if (!card.avatarUri.isNullOrBlank()) "头像已随卡导出" else "未设置头像",
                        onClick = { selectedCard = card }
                    )
                }
            }
            selectedCard?.let { card ->
                SettingsDivider()
                SettingsGroup {
                    SettingsRow(
                        icon = FeatherIcons.Database,
                        title = "导出 ZIP 包",
                        subtitle = "包含角色卡 JSON 与独立头像文件",
                        onClick = { onPick(card, "zip") }
                    )
                    SettingsDivider()
                    SettingsRow(
                        icon = FeatherIcons.Database,
                        title = "导出 7z 包",
                        subtitle = "压缩率更高，适合跨设备迁移",
                        onClick = { onPick(card, "7z") }
                    )
                }
            }
            Text(
                text = "导出的 JSON 会把头像编码为 data URL；再次导入这份 JSON、ZIP 或 7z 即可恢复头像。MT 通道会先复制到公共 Documents 目录再定位打开。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = Spacing.sm)
            )
        }
    }
}

/**
 * 角色卡列表行：头像 + 名称/副标题（各限一行）+ 启用勾选 + 溢出菜单。
 * 之前把分享/删除/绑定/记忆四个按钮全排在行尾，剩余宽度被挤到十几 dp，中文被迫逐字竖排，故收敛为菜单。
 */
@Composable
private fun CharacterCardRow(
    card: CharacterCard,
    isActive: Boolean,
    subtitle: String,
    onClick: () -> Unit,
    onToggleActive: () -> Unit,
    onBindModel: () -> Unit,
    onBindMemory: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.lg, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CharacterAvatar(avatarUri = card.avatarUri, size = 36.dp)
        Spacer(Modifier.size(Spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = card.name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (isActive) "● 当前角色 · $subtitle" else subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onClick = onToggleActive, modifier = Modifier.size(36.dp)) {
            Icon(
                imageVector = FeatherIcons.Check,
                contentDescription = "启用角色",
                tint = if (isActive) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
        Box {
            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = FeatherIcons.MoreVertical,
                    contentDescription = "更多",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text(if (card.model.isNullOrBlank()) "绑定模型（跟随默认）" else "绑定模型：${card.model}") },
                    onClick = { menuOpen = false; onBindModel() }
                )
                DropdownMenuItem(
                    text = { Text(if (card.memorySpace.isNullOrBlank()) "绑定记忆（未绑定）" else "绑定记忆：${card.memorySpace}") },
                    onClick = { menuOpen = false; onBindMemory() }
                )
                DropdownMenuItem(
                    text = { Text("导出角色卡（带头像）") },
                    onClick = { menuOpen = false; onShare() }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) },
                    onClick = { menuOpen = false; onDelete() }
                )
            }
        }
    }
}

/** 角色卡的记忆空间选择器：绑定后该条 memory 正文会随人设一起注入。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CardMemorySheet(
    card: CharacterCard,
    options: List<String>,
    onDismiss: () -> Unit,
    onPick: (String?) -> Unit,
) {
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Text(
                text = "为「${card.name}」绑定记忆",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(vertical = Spacing.md)
            )
            SettingsGroup {
                SettingsRow(
                    icon = FeatherIcons.Database,
                    title = "不绑定",
                    subtitle = "只注入角色设定，不带记忆正文",
                    onClick = { onPick(null) }
                )
                options.forEach { name ->
                    SettingsDivider()
                    SettingsRow(
                        icon = FeatherIcons.Database,
                        title = name,
                        subtitle = if (card.memorySpace == name) "● 已绑定" else "记忆正文会随人设注入",
                        onClick = { onPick(name) }
                    )
                }
            }
            if (options.isEmpty()) {
                Text(
                    text = "还没有全局记忆。可先在对话里让 AI 存一条记忆，或在记忆页新建。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = Spacing.sm)
                )
            }
        }
    }
}

/** 取首个「有内容」的行：跳过空行、纯符号行（如 JSON 的 `{`）与过短的行。 */
private fun firstMeaningfulLine(text: String, maxLength: Int = 26): String? =
    text.lineSequence()
        .map { it.trim().removePrefix("*").trim() }
        .firstOrNull { line -> line.isNotBlank() && line.length >= 3 && line.any { it.isLetterOrDigit() } }
        ?.let { line -> if (line.length > maxLength) line.take(maxLength) + "…" else line }

/** 用 FileProvider 把导出的角色卡交给系统分享面板。 */
private fun shareFile(context: android.content.Context, file: File, name: String) {
    runCatching {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = exportMime(file)
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, name)
            putExtra("path", file.absolutePath)
            putExtra("file_path", file.absolutePath)
            putExtra("EXTRA_FILE_PATH", file.absolutePath)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享角色卡"))
    }
}

private fun exportMime(file: File): String = when (file.extension.lowercase()) {
    "zip" -> "application/zip"
    "7z" -> "application/x-7z-compressed"
    else -> "application/json"
}

/** 复制一份到公共 Documents 目录：MT 管理器能直接按真实路径定位，不再依赖缓存目录的临时授权。 */
private fun copyToPublicExport(source: File, cardName: String): File? = runCatching {
    val dir = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
        "SKML/角色卡"
    )
    if (!dir.exists() && !dir.mkdirs()) return null
    val rawName = com.aicode.feature.character.domain.CharacterCard.normalizeName(cardName)
    val safeName = rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { "character-card" }
    val extension = source.extension.lowercase().ifBlank { "json" }
    val target = File(dir, "$safeName.$extension")
    source.copyTo(target, overwrite = true)
    target
}.getOrNull()

private data class MtActivity(val packageName: String, val activityName: String)

private val mtPackageNames = setOf("bin.mt.plus", "bin.mt.plus.canary", "com.mt.manager")

/**
 * 从启动器和分享解析表里动态找 MT。硬编码包名在共存版、改版或厂商 ROM 上可能查不到；
 * 分享面板能显示 MT，说明系统解析表里一定存在对应 Activity。
 */
private fun mtTarget(context: android.content.Context): MtActivity? {
    val pm = context.packageManager
    fun matches(info: ResolveInfo): Boolean {
        val activity = info.activityInfo ?: return false
        val label = activity.loadLabel(pm).toString().trim()
        return activity.packageName in mtPackageNames ||
            activity.packageName.contains("mt.plus", ignoreCase = true) ||
            label.contains("MT", ignoreCase = true)
    }
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    pm.queryIntentActivities(launcher, 0).firstOrNull(::matches)?.let {
        return MtActivity(it.activityInfo.packageName, it.activityInfo.name)
    }
    val shareTarget = Intent(Intent.ACTION_SEND).setType("*/*")
    pm.queryIntentActivities(shareTarget, 0).firstOrNull(::matches)?.let {
        return MtActivity(it.activityInfo.packageName, it.activityInfo.name)
    }
    return null
}

/** 直接拉起 MT 管理器；同时给 FileProvider URI、真实绝对路径和常见路径 Extra，兼容不同 MT 版本。 */
private fun openInMt(context: android.content.Context, file: File, name: String): Boolean {
    val target = mtTarget(context) ?: return false
    val providerUri = runCatching {
        FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
    }.getOrNull()

    fun attachExtras(intent: Intent) {
        intent.setPackage(target.packageName)
        intent.setComponent(ComponentName(target.packageName, target.activityName))
        providerUri?.let { intent.putExtra(Intent.EXTRA_STREAM, it) }
        intent.putExtra(Intent.EXTRA_SUBJECT, name)
        intent.putExtra("path", file.absolutePath)
        intent.putExtra("file_path", file.absolutePath)
        intent.putExtra("EXTRA_FILE_PATH", file.absolutePath)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    val viewIntent = Intent(Intent.ACTION_VIEW).apply {
        attachExtras(this)
        addCategory(Intent.CATEGORY_DEFAULT)
        setDataAndType(Uri.fromFile(file), exportMime(file))
    }
    runCatching { context.startActivity(viewIntent) }.getOrElse {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            attachExtras(this)
            type = exportMime(file)
        }
        runCatching { context.startActivity(sendIntent) }.getOrElse {
            val launcher = context.packageManager.getLaunchIntentForPackage(target.packageName) ?: return false
            launcher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            launcher.putExtra("path", file.absolutePath)
            launcher.putExtra("file_path", file.absolutePath)
            launcher.putExtra("EXTRA_FILE_PATH", file.absolutePath)
            context.startActivity(launcher)
        }
    }
    return true
}

@Composable
private fun EmptyCharactersState() {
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
                imageVector = FeatherIcons.User,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(30.dp)
            )
        }
        Spacer(Modifier.height(Spacing.lg))
        Text(
            text = stringResource(R.string.characters_empty_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )
        Spacer(Modifier.height(Spacing.sm))
        Text(
            text = stringResource(R.string.characters_empty_desc),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = Spacing.xl)
        )
        Spacer(Modifier.height(Spacing.xl))
    }
}

/** 新建 / 编辑角色卡弹层。 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun CharacterEditorSheet(
    initial: CharacterCard?,
    onDismiss: () -> Unit,
    onSave: (
        id: String?,
        name: String,
        description: String,
        personality: String,
        scenario: String,
        firstMessage: String,
        exampleDialogue: String,
        identityPrompt: String,
        tags: String
    ) -> Unit,
    onPickAvatar: ((uri: android.net.Uri) -> Unit)? = null
) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var description by remember { mutableStateOf(initial?.description.orEmpty()) }
    var personality by remember { mutableStateOf(initial?.personality.orEmpty()) }
    var scenario by remember { mutableStateOf(initial?.scenario.orEmpty()) }
    var firstMessage by remember { mutableStateOf(initial?.firstMessage.orEmpty()) }
    var example by remember { mutableStateOf(initial?.exampleDialogue.orEmpty()) }
    val context = LocalContext.current
    val avatarLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) onPickAvatar?.invoke(uri)
    }
    var identityPrompt by remember { mutableStateOf(initial?.identityPrompt.orEmpty()) }
    var tags by remember { mutableStateOf(initial?.tags.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }

    // 编辑器内导入 .md / .txt：整份文件作为「身份 Prompt」，标题/头部里的名字与标签顺带填好。
    fun fillIdentityPrompt(uri: android.net.Uri) {
        val bytes = runCatching {
            com.aicode.core.util.PickedUriReader.openInput(context, uri)?.use { it.readBytes() }
        }.getOrNull()
        val text = bytes?.toString(Charsets.UTF_8)
        if (text.isNullOrBlank()) {
            error = "无法读取该文件"
        } else {
            val parsed = CharacterCardCodec.parseMarkdown(text, name.ifBlank { "未命名角色" })
            if (parsed == null) {
                error = "文件内容为空"
            } else {
                identityPrompt = parsed.identityPrompt
                if (name.isBlank()) name = parsed.name
                if (parsed.description.isNotBlank() && description.isBlank()) description = parsed.description
                if (parsed.tags.isNotBlank()) tags = parsed.tags
                error = null
            }
        }
    }
    val mdPicker = rememberLauncherForActivityResult(MultipleGetContentContract()) { uris ->
        uris.firstOrNull()?.let(::fillIdentityPrompt)
    }
    val mdFallback = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.firstOrNull()?.let(::fillIdentityPrompt)
    }

    AdaptiveModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Text(
                text = stringResource(if (initial == null) R.string.characters_new else R.string.characters_edit),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            // 头像：仅编辑已存在的卡时可选（新建先保存拿到 id 再设头像）。
            if (initial != null && onPickAvatar != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.md)
                ) {
                    CharacterAvatar(avatarUri = initial.avatarUri, size = 48.dp)
                    TextButton(onClick = { runCatching { avatarLauncher.launch("image/*") } }) {
                        Icon(FeatherIcons.Image, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text(if (initial.avatarUri.isNullOrBlank()) "选择头像" else "更换头像")
                    }
                }
            }
            AppTextField(
                value = name,
                onValueChange = { if (it.length <= CharacterCard.MAX_NAME_LENGTH) name = it },
                label = stringResource(R.string.characters_field_name),
                placeholder = stringResource(R.string.characters_field_name_hint)
            )
            AppTextField(
                value = description,
                onValueChange = { description = it },
                label = stringResource(R.string.characters_field_desc)
            )
            // 身份 Prompt：.md / .txt 角色卡的核心字段，填了就整段注入系统提示词最前。
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.characters_field_identity),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = {
                    try {
                        mdPicker.launch("*/*")
                    } catch (_: Exception) {
                        mdFallback.launch(arrayOf("*/*"))
                    }
                }) {
                    Icon(FeatherIcons.Upload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(4.dp))
                    Text(stringResource(R.string.characters_import_md))
                }
            }
            AppTextField(
                value = identityPrompt,
                onValueChange = { if (it.length <= CharacterCardCodec.MAX_IDENTITY_LENGTH) identityPrompt = it },
                placeholder = stringResource(R.string.characters_identity_hint),
                // 默认单行会把长正文压成「{」一行，这里必须多行可滚。
                singleLine = false,
                minLines = 6,
                maxLines = 10,
                supportingText = { Text("${identityPrompt.length} 字") }
            )
            AppTextField(
                value = tags,
                onValueChange = { tags = it },
                label = stringResource(R.string.characters_field_tags),
                placeholder = stringResource(R.string.characters_tags_hint)
            )
            AppTextField(
                value = personality,
                onValueChange = { personality = it },
                label = stringResource(R.string.characters_field_personality)
            )
            AppTextField(
                value = scenario,
                onValueChange = { scenario = it },
                label = stringResource(R.string.characters_field_scenario)
            )
            AppTextField(
                value = firstMessage,
                onValueChange = { firstMessage = it },
                label = stringResource(R.string.characters_field_first),
                singleLine = false,
                minLines = 2,
                maxLines = 4
            )
            AppTextField(
                value = example,
                onValueChange = { example = it },
                label = stringResource(R.string.characters_field_example),
                singleLine = false,
                minLines = 3,
                maxLines = 6
            )

            error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.common_cancel))
                }
                Button(
                    onClick = {
                        error = when {
                            name.isBlank() -> "角色名不能为空"
                            name.length > CharacterCard.MAX_NAME_LENGTH -> "角色名过长"
                            else -> null
                        }
                        if (error == null) {
                            onSave(initial?.id, name, description, personality, scenario, firstMessage, example, identityPrompt, tags)
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text(stringResource(R.string.characters_save)) }
            }
        }
    }
}
