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
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ComputerPreparation(
    onAddress: () -> Unit,
    onScan: (() -> Unit)?,
    fromScanner: Boolean = false
) {
    var platform by remember { mutableStateOf<ComputerPlatform?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("手机和电脑连同一 Wi-Fi，电脑也可接同一路由器的网线。", style = MaterialTheme.typography.bodyMedium)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                            Text("1. 在「系统设置 → 通用 → 共享」打开「远程登录」，确认你的账户获准访问。")
                            Text("2. 点旁边的信息按钮，把显示的 ssh 命令填入手机的「电脑地址」。")
                            TanukiDetails("怎么分开填写？") {
                                Text("例如 ssh mei@192.168.1.20，地址填 192.168.1.20，用户名填 mei。请用你电脑显示的值。")
                            }
                        }
                        ComputerPlatform.WINDOWS -> {
                            Text("1. 从开始菜单搜索「可选功能」，安装 OpenSSH 服务器，再到「服务」启动 OpenSSH SSH Server。")
                            Text("2. 打开命令提示符（cmd），依次运行")
                            ComputerCommand("ipconfig")
                            ComputerCommand("echo %USERNAME%")
                            Text("填写当前网络的 IPv4 地址和最后一行的用户名。")
                            Text("直连 Windows 可用终端，运行助手需连接 WSL 里的 SSH 服务。",
                                style = MaterialTheme.typography.bodySmall)
                            TanukiDetails("Windows 登录提示") {
                                Text("请用账户密码，不能用开机 PIN。")
                                Text("用户名含中文或空格时，请换用只含英文字母、数字、点、下划线或短横线的登录账号。")
                            }
                        }
                        ComputerPlatform.LINUX -> {
                            Text("1. 如果 Ubuntu 尚未开启 SSH，在电脑终端依次运行")
                            ComputerCommand("sudo apt install openssh-server")
                            ComputerCommand("sudo systemctl start ssh")
                            Text("2. 查看地址和用户名。有多个地址时，选当前 Wi-Fi 或网线的局域网地址。")
                            ComputerCommand("hostname -I")
                            ComputerCommand("whoami")
                            TanukiDetails("怎么检查 SSH？") {
                                Text("在 Ubuntu 运行 systemctl status ssh 查看服务状态。其他发行版请按系统说明开启 OpenSSH 服务。")
                            }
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
                Text("填好地址就能点「检查连接」，无需先输密码。", style = MaterialTheme.typography.bodySmall)
                Button(onClick = onAddress, modifier = Modifier.fillMaxWidth()) {
                    Text("去填写地址")
                }
                if (onScan != null) ComputerQrHelp(fromScanner, onScan)
            }
        }
    }
}

/** 分行选择，窄屏折行时也能区分不同的命令。 */
@Composable
private fun ComputerCommand(command: String) {
    SelectionContainer {
        Text(command, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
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
