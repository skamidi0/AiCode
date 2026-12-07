package com.aicode.core.util

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContract

/**
 * ACTION_GET_CONTENT 的多选契约。
 *
 * AndroidX 的 GetMultipleContents 只解析 ClipData 和 intent.data；部分第三方文件管理器
 * （包括 MT 管理器）会把多选结果放在 EXTRA_STREAM 流列表里。这里同时兼容三种返回位置，
 * 避免长按勾选多个文件后只回到第一个或回调为空。
 */
class MultipleGetContentContract : ActivityResultContract<String, List<Uri>>() {

    override fun createIntent(context: Context, input: String): Intent =
        Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = input.ifBlank { "*/*" }
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }

    override fun parseResult(resultCode: Int, intent: Intent?): List<Uri> {
        if (resultCode != Activity.RESULT_OK || intent == null) return emptyList()

        val uris = LinkedHashSet<Uri>()
        intent.clipData?.let { clipData ->
            repeat(clipData.itemCount) { index ->
                clipData.getItemAt(index).uri?.let(uris::add)
            }
        }
        intent.data?.let(uris::add)

        appendStreamParcelableUris(intent, uris)
        appendStreamStringUris(intent, uris)
        return uris.toList()
    }

    @Suppress("DEPRECATION")
    private fun appendStreamParcelableUris(intent: Intent, uris: MutableSet<Uri>) {
        intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.forEach { uri ->
            uri?.let(uris::add)
        }
    }

    private fun appendStreamStringUris(intent: Intent, uris: MutableSet<Uri>) {
        intent.getStringArrayListExtra(Intent.EXTRA_STREAM)?.forEach { raw ->
            raw?.trim()?.takeIf { it.isNotEmpty() }?.let { text ->
                runCatching { Uri.parse(text) }.getOrNull()?.let(uris::add)
            }
        }
    }
}
