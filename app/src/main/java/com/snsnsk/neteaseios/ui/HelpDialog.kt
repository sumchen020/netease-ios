package com.snsnsk.neteaseios.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.snsnsk.neteaseios.BuildConfig

/**
 * Short in-app help. Official game UI and server results remain authoritative.
 * External references moved here from the home header to reduce clutter.
 */
@Composable
internal fun HelpDialog(
    onDismiss: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    diagnosticsAvailable: Boolean,
    compatibilityPrepareAvailable: Boolean,
    onPrepareWithConfirmation: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val uriHandler = LocalUriHandler.current

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth().heightIn(max = 600.dp),
            shape = RoundedCornerShape(24.dp),
            color = scheme.surface,
            border = BorderStroke(1.dp, scheme.outlineVariant),
            tonalElevation = 4.dp
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "使用说明",
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        "快速操作",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "选择游戏 → 开始准备（如需目录授权，授权后自动继续） → 如需登录，在游戏内正常登录后返回助手 → 回游戏重新登录并核对角色。",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        "若已打开游戏登录弹窗，请先关闭再重新打开。组件回执不代表最终登录成功。",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant
                    )

                    HorizontalDivider()
                    Text("常见问题", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    HelpFaq(
                        title = "原账号未显示？",
                        answer = "重新打开游戏登录入口；必要时正常登录原账号。不要清除游戏数据。"
                    )
                    HelpFaq(
                        title = "需要更换目录？",
                        answer = "点击首页「目录已授权」取消授权，再点击「授权并开始准备」；授权后自动继续。"
                    )
                    HelpFaq(
                        title = "通信超时？",
                        answer = "检查省电模式与助手后台运行限制，按系统提示处理后重试。"
                    )
                    HelpFaq(
                        title = "一键准备无法正常完成？",
                        answer = "登录后返回助手，最多自动续接一次。仍未完成时查看诊断日志及后台运行限制；必要时手动尝试确认流程。"
                    )
                    if (compatibilityPrepareAvailable) {
                        TextButton(onClick = onPrepareWithConfirmation) { Text("使用确认式准备（兼容）") }
                    }
                    if (diagnosticsAvailable) {
                        TextButton(onClick = onOpenDiagnostics) { Text("查看诊断日志") }
                    }

                    HorizontalDivider()
                    Text(
                        "第三方非官方工具，使用存在账号风险。请遵守游戏服务协议，最终结果以游戏内显示为准。",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant
                    )
                    Text(
                        "版本 ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}） · ${BuildConfig.BUILD_TYPE}\n" +
                            "构建 ${BuildConfig.ACTIONS_RUN_NUMBER.ifEmpty { "未记录" }} · ${BuildConfig.SOURCE_COMMIT.take(7).ifEmpty { "未记录" }}",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant
                    )
                    TextButton(
                        onClick = {
                            runCatching { uriHandler.openUri("https://github.com/sumchen020/netease-ios#readme") }
                        }
                    ) { Text("完整说明与开源信息") }
                }
            }
        }
    }
}

@Composable
private fun HelpFaq(title: String, answer: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Medium
        )
        Text(
            answer,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
