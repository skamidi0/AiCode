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
 * 二进制 AXML 字符串/属性值补丁（实验性二期）入口说明卡片。
 *
 * 仅做最小闭环：inspect AndroidManifest.xml / res/**/*.xml，替换已有字符串池值并重编码，
 * 复用一期重打包/签名/导出链路。不做 AAB/split、native so、IR/CFG、完整方法编辑 UI、revc 集成。
 */
@Composable
fun AxmlPatchInfoCard(modifier: Modifier = Modifier) {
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
                "AXML 字符串值补丁（实验性二期）",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "通过 Agent 工具 apk_axml_patch 检视二进制 AndroidManifest.xml" +
                    "（可扩展 res/**/*.xml）的节点/属性/文本/字符串索引，" +
                    "在严格边界内替换已有字符串值，重编码为合法 AXML，" +
                    "并复用一期保序重打包、删旧签名、4 字节对齐、v1/v2 签名与导出链路。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "定位方式：唯一 oldValue；或 nodePath + attrName/attrIndex、textIndex、stringIndex。" +
                    "0 处返回 NO_MATCH，多处且定位不足返回 AMBIGUOUS_MATCH。",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "明确不支持（返回 NOT_SUPPORTED/UNSUPPORTED_INPUT 且不产出 APK）：" +
                    "新增 resource ID/节点/属性/字符串索引/资源文件，resources.arsc 编辑，" +
                    "主题/资源引用重映射，整数/布尔/引用类型属性，元素名/属性名/命名空间等结构串。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
            Text(
                "产物：默认命名 <原名去扩展名>-axml-debug.apk，重名自动追加 (2)；" +
                    "原包备份在 filesDir/axml-patch/<目标SHA-256>/<时间戳>/original.apk。" +
                    "默认仅 debug、不触发 R8；真机 SAF 选文件、真实 APK 汇编、覆盖安装、" +
                    "资源渲染与签名兼容性仍待上机验证。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val example = AXML_EXAMPLE_PROMPT
            OutlinedButton(
                onClick = { copyAxmlExample(context, example) },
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

private fun copyAxmlExample(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("apk_axml_patch_example", text))
}

const val AXML_EXAMPLE_PROMPT =
    "用 apk_axml_patch 先 inspect <apk路径或content://> 的 AndroidManifest.xml，" +
        "找到 application 节点上 android:label 的字符串索引；" +
        "再用 nodePath + attrName 定位并把显示名替换为新值，最后导出 -axml-debug.apk。" +
        "若匹配多处请补充 attrIndex/stringIndex；新增资源 ID、改 resources.arsc 或引用重映射不在支持范围。"
