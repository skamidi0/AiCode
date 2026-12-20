package com.aicode.feature.loghunter.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.aicode.databinding.ActivityTextBinding
import java.io.File

/** 通用长文本页面（使用说明 / 自检诊断 / 配置预览等）。 */
class TextActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTextBinding

    /** P3-10：大文本临时文件，页面销毁时随之清理 */
    private var tempFile: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTextBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "详情"
        supportActionBar?.title = title
        binding.toolbar.title = title
        binding.tvContent.text = readContent()
        binding.toolbar.setNavigationOnClickListener { finish() }
        // 一键复制：诊断/配置出问题时直接贴给支持者，不用手动全选
        binding.btnCopyText.setOnClickListener {
            val text = binding.tvContent.text?.toString().orEmpty()
            if (text.isNotEmpty()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText(title, text))
                android.widget.Toast.makeText(this, "已复制全文", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * 读取待展示文本。
     * P3-10：历史缺陷——大文本（诊断/配置预览可达数百 KB）直接塞 Intent extra，
     * Binder 事务缓冲区约 1MB 且为全进程共享，超限时直接 TransactionTooLargeException 崩溃。
     * 现在大文本在 open() 阶段已落临时文件，这里从 URI 读回；小文本仍走 extra。
     */
    private fun readContent(): String {
        val uri = intent.getStringExtra(EXTRA_URI) ?: return intent.getStringExtra(EXTRA_CONTENT) ?: ""
        val f = runCatching { File(Uri.parse(uri).path ?: "") }.getOrNull()
            ?: return "（大文本读取失败：临时文件路径无效）"
        tempFile = f
        return runCatching { f.readText() }
            .getOrElse { "（大文本读取失败：${it.message}）" }
    }

    override fun onDestroy() {
        tempFile?.let { runCatching { it.delete() } }
        tempFile = null
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_CONTENT = "content"
        private const val EXTRA_URI = "uri"

        /** 超过 200KB 的文本落临时文件传 URI，防 Binder 事务超限 */
        private const val BIG_TEXT = 200 * 1024

        /** 遗留临时文本的最长老化时间（进程被未来不及删的情况由这里兜底） */
        private const val STALE_MS = 6 * 3600 * 1000L

        fun open(ctx: Context, title: String, content: String) {
            val intent = Intent(ctx, TextActivity::class.java)
                .putExtra(EXTRA_TITLE, title)
            if (content.length > BIG_TEXT) {
                val f = File(ctx.cacheDir, "text_${System.currentTimeMillis()}.txt")
                val written = runCatching { f.writeText(content) }.isSuccess
                if (written) {
                    intent.putExtra(EXTRA_URI, Uri.fromFile(f).toString())
                } else {
                    // 落盘失败就截断传递，至少不崩
                    intent.putExtra(
                        EXTRA_CONTENT,
                        content.take(BIG_TEXT) + "\n……（文本过大且临时文件写入失败，已截断）"
                    )
                }
            } else {
                intent.putExtra(EXTRA_CONTENT, content)
            }
            if (ctx !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            cleanStale(ctx)
        }

        /** 清理超过 6 小时的遗留临时文本文件 */
        private fun cleanStale(ctx: Context) {
            runCatching {
                ctx.cacheDir.listFiles { f -> f.name.startsWith("text_") && f.name.endsWith(".txt") }
                    ?.forEach {
                        if (System.currentTimeMillis() - it.lastModified() > STALE_MS) it.delete()
                    }
            }
        }
    }
}
