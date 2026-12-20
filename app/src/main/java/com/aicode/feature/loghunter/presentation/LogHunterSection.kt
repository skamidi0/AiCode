package com.aicode.feature.loghunter.presentation

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.aicode.feature.loghunter.ui.MainActivity

/**
 * 日志猎手设置分区：说明已注册的 AI 工具，并提供进入迁移后的传统视图工作台
 * （[MainActivity]，作用域 / 规则 / 日志查看 / 注入）的入口。
 */
@Composable
fun LogHunterSection() {
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "日志猎手方法调用 Hook",
            style = MaterialTheme.typography.titleMedium
        )
        Text(
            text = "已向 AI 工具面板注册两个工具：LogHunterControl（配置、作用域、环境自检、Root 注入部署、APK 注入与 DEX 扫描）" +
                "和 LogHunterLogs（日志读取、导出、加密包、调用树、热点方法、差异分析与进程状态）。",
            style = MaterialTheme.typography.bodyMedium
        )
        Text(
            text = "工作台提供图形化的作用域选择、打印规则、实时日志查看与注入操作；AI 可通过工具直接读写同一套配置与日志存储。",
            style = MaterialTheme.typography.bodyMedium
        )
        Button(
            onClick = {
                context.startActivity(Intent(context, MainActivity::class.java))
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("打开日志猎手控制台")
        }
    }
}
