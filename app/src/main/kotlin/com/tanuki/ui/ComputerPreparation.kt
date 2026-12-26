package com.tanuki.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.tanuki.BuildConfig
import com.tanuki.update.AppUpdatePolicy

private enum class ComputerPlatform(val label: String) {
    MAC("Mac"), WINDOWS("Windows"), LINUX("Linux"), DESKTOP("DSH Go 电脑版")
}

/** 只展示用户选中的系统。页面不保存选择和输入，也不执行电脑命令。 */
@Composable
internal fun ComputerPreparation(
    onAddress: () -> Unit,
    onScan: (() -> Unit)?,
    fromScanner: Boolean = false
) {
    var platform by remember { mutableStateOf<ComputerPlatform?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("手机和电脑先连到同一 Wi-Fi。", style = MaterialTheme.typography.bodyMedium)
        TanukiResponsiveActionRow {
            ComputerPlatform.entries.forEach { option ->
                if (option != ComputerPlatform.DESKTOP || onScan != null) {
                    FilterChip(
                        selected = platform == option,
                        onClick = { platform = option },
                        label = { Text(option.label) }
                    )
                }
            }
        }
        val selected = platform ?: return@Column
        key(selected) {
            val desktop = selected == ComputerPlatform.DESKTOP
            Surface(
                Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    when (selected) {
                        ComputerPlatform.MAC -> {
                            Text("在「系统设置 → 通用 → 共享」打开「远程登录」。")
                            Text("允许你的账户登录，把显示的 ssh 命令粘贴到手机。")
                        }
                        ComputerPlatform.WINDOWS -> {
                            Text("在「可选功能」安装 OpenSSH 服务器。打开「服务」，启动 OpenSSH SSH Server。")
                            Text("在命令提示符中查看地址和用户名。")
                            SelectionContainer { Text("ipconfig\necho %USERNAME%", fontFamily = FontFamily.Monospace) }
                            Text("填写当前网络的 IPv4 地址，登录请用账户密码。")
                            Text("使用电脑助手时，请连接 WSL 内的 SSH 服务。",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        ComputerPlatform.LINUX -> {
                            Text("Ubuntu 需要安装 openssh-server。用 systemctl status ssh 查看服务是否运行。")
                            Text("在终端查看局域网地址和用户名。")
                            SelectionContainer { Text("hostname -I\nwhoami", fontFamily = FontFamily.Monospace) }
                        }
                        ComputerPlatform.DESKTOP -> {
                            Text("在 DSH Go 电脑版打开「设备 → 连接手机」。")
                            Text("只扫自己电脑上当前显示的二维码，核对电脑名称和局域网地址。")
                        }
                    }
                }
            }
            if (desktop) {
                if (onScan != null) Button(onClick = onScan, modifier = Modifier.fillMaxWidth()) {
                    Text("去扫码")
                }
            } else {
                Button(onClick = onAddress, modifier = Modifier.fillMaxWidth()) {
                    Text("去填写地址")
                }
                if (onScan != null) ComputerQrHelp(fromScanner, onScan)
            }
        }
    }
}

/** 只复制当前发布版本的公开脚本链接，不访问剪贴板内容，也不包含连接草稿。 */
@Composable
private fun ComputerQrHelp(fromScanner: Boolean, onScan: () -> Unit) {
    var expanded by remember { mutableStateOf(fromScanner) }
    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth()) {
        Text(if (expanded) "收起二维码说明" else "用电脑生成二维码")
    }
    if (!expanded) return
    val context = LocalContext.current
    val link = "https://github.com/${AppUpdatePolicy.REPOSITORY}/releases/download/v${BuildConfig.VERSION_NAME}/douya-ssh.mjs"
    var copyStatus by remember { mutableStateOf<String?>(null) }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("电脑开启 SSH 并安装 Node.js 后，下载这个脚本。", style = MaterialTheme.typography.bodyMedium)
            SelectionContainer { Text(link, style = MaterialTheme.typography.bodySmall) }
            TextButton(onClick = {
                copyStatus = try {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("douya-ssh.mjs", link))
                    "已复制下载链接"
                } catch (_: RuntimeException) {
                    "请长按上方链接复制"
                }
            }) { Text(copyStatus ?: "复制下载链接") }
            Text("在电脑的下载目录运行", style = MaterialTheme.typography.bodyMedium)
            SelectionContainer { Text("node douya-ssh.mjs", fontFamily = FontFamily.Monospace) }
            Text("扫码只填写地址和用户名，连接前仍需核对指纹。", style = MaterialTheme.typography.bodySmall)
        }
    }
    OutlinedButton(onClick = onScan, modifier = Modifier.fillMaxWidth()) { Text("去扫码") }
}
