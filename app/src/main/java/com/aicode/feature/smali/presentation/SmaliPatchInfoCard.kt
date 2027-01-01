package com.aicode.feature.smali.presentation

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import com.aicode.core.theme.Spacing

/**
 * Smali 补丁（实验性）入口说明卡片。
 *
 * 一期不做完整 smali 编辑器：用户通过 Agent 工具 `apk_smali_patch` 发起，
 * 本卡片只负责能力说明、支持/不支持输入、示例指令复制与产物目录告知。
 * 工具本身已注册进 ToolRegistry / ToolCatalogMetadata，可在 Agent 会话与工具目录发现。
 */
@Composable
fun SmaliPatchInfoCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(
            modifier = Modifier.padding(Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Text(
                "Smali 补丁（实验性）",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "通过 Agent 工具 apk_smali_patch 对单个 APK 做文本/方法级 smali 修改，" +
                    "自动汇编、4 字节对齐重打包、v1+v2 签名并导出 patched-debug APK。" +
                    "多 dex 自动定位目标类，仅回写所在 dex；原 APK 会备份。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "支持：普通单 APK（content:// 或工作区路径）、按类名/smali 路径定位、" +
                    "唯一文本替换与方法整体替换、inspect 分页查看方法。",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "暂不支持（会明确报错且不产出 APK）：AAB、split 分包合并、compact dex(cdex)、" +
                    "native/.so 与 resources.arsc 编辑、Flutter/IL2CPP、IR/CFG 可视化。" +
                    "二进制 AXML 字符串/属性值编辑请使用下方 apk_axml_patch 卡片。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
            Text(
                "产物：默认命名 <原名>-patched-debug.apk，重名自动追加 (2)；" +
                    "原包备份在 filesDir/smali-patch/<目标SHA-256>/<时间戳>/original.apk，" +
                    "可在导出后通过系统分享发送。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val example = EXAMPLE_PROMPT
            OutlinedButton(
                onClick = { copyExample(context, example) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("复制示例 Agent 指令")
            }
            Text(
                example,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun copyExample(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("apk_smali_patch_example", text))
}

const val EXAMPLE_PROMPT =
    "用 apk_smali_patch 把 <apk路径或content://> 中 Lcom/foo/Bar; 的 onButtonClick 方法体替换为：" +
        "先调用 super.onButtonClick(view) 并在点击时打印一行日志；" +
        "如果 oldText 不唯一或方法有多个重载，请先用 inspect 列出方法签名再重试，最后导出 patched APK。"
