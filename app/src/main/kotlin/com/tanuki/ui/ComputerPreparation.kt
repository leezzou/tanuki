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
    DOUYA("豆芽电脑端"), MAC("Mac"), WINDOWS("Windows"), LINUX("Linux"),
    REMOTE("不在同一网络")
}

/** 只展示用户选中的系统。页面不保存选择和输入，也不执行电脑命令。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ComputerPreparation(
    onAddress: () -> Unit,
    onScan: (() -> Unit)?,
    fromScanner: Boolean = false,
    onPaste: (() -> Unit)? = null,
    showNetworks: Boolean = false
) {
    var platform by remember(showNetworks) {
        mutableStateOf(if (showNetworks) ComputerPlatform.REMOTE else null)
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            if (platform == ComputerPlatform.REMOTE) "跨网连接需要可达地址或配对码。"
            else "手机和电脑连同一 Wi-Fi，电脑也可接同一路由器的网线。",
            style = MaterialTheme.typography.bodyMedium
        )
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ComputerPlatform.entries.forEach { option ->
                if (option != ComputerPlatform.DOUYA || onScan != null) {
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
            // 选回同一个平台也不能让旧按钮丢弃当前草稿。
            var active by remember { mutableStateOf(true) }
            DisposableEffect(Unit) { onDispose { active = false } }
            fun launch(action: () -> Unit) {
                if (active && platform == selected) action()
            }
            val desktop = selected == ComputerPlatform.DOUYA
            Surface(
                Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    when (selected) {
                        ComputerPlatform.DOUYA -> DouyaComputerHelp()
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
                            Text("此处的 Windows SSH 直连用于终端。要使用 Windows 原生助手，请选「豆芽电脑端」。",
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
                        ComputerPlatform.REMOTE -> {
                            Text("电脑终端和助手", style = MaterialTheme.typography.titleMedium)
                            Text("电脑先开启 SSH。有专用网络就填手机能访问的地址。已设好 SSH 中继就用电脑生成的配对码。")
                            OutlinedButton(onClick = { launch(onAddress) }, modifier = Modifier.fillMaxWidth()) {
                                Text("填写专用网络地址")
                            }
                            if (onScan != null || onPaste != null) {
                                HorizontalDivider()
                                Text("DSH Remote 对话", style = MaterialTheme.typography.titleMedium)
                                Text("电脑已配置 DSH Remote 时，用它生成的配对码连接。此方式仅支持对话。")
                            }
                        }
                    }
                }
            }
            if (selected == ComputerPlatform.REMOTE) {
                if (onScan != null) Button(onClick = { launch(onScan) }, modifier = Modifier.fillMaxWidth()) {
                    Text("扫描配对码")
                }
                if (onPaste != null) OutlinedButton(onClick = { launch(onPaste) }, modifier = Modifier.fillMaxWidth()) {
                    Text("粘贴配对链接")
                }
            } else if (desktop) {
                if (onScan != null) Button(onClick = { launch(onScan) }, modifier = Modifier.fillMaxWidth()) {
                    Text("去扫码")
                }
                if (onPaste != null) {
                    OutlinedButton(onClick = { launch(onPaste) }, modifier = Modifier.fillMaxWidth()) {
                        Text("粘贴配对链接")
                    }
                }
            } else {
                Text("填好地址就能点「检查连接」，无需先输密码。", style = MaterialTheme.typography.bodySmall)
                Button(onClick = { launch(onAddress) }, modifier = Modifier.fillMaxWidth()) {
                    Text("去填写地址")
                }
                if (onScan != null) ComputerQrHelp(fromScanner) { launch(onScan) }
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

@Composable
private fun DouyaComputerHelp() {
    val context = LocalContext.current
    val link = "https://github.com/${AppUpdatePolicy.REPOSITORY}/releases/download/v${BuildConfig.VERSION_NAME}/douya-host.zip"
    var result by remember { mutableStateOf<String?>(null) }
    Text("1. 手机和电脑连到同一网络。电脑需要 Node.js 22.13 或更高版本。")
    Text("2. 解压豆芽电脑端。Windows 打开 start.cmd，Mac 打开 start.command。")
    TextButton(onClick = {
        result = try {
            context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("douya-host.zip", link))
            "已复制下载链接"
        } catch (_: RuntimeException) { "请长按链接复制" }
    }) { Text(result ?: "复制电脑端下载链接") }
    TanukiDetails("Linux 和手动启动") {
        SelectionContainer { Text(link, style = MaterialTheme.typography.bodySmall) }
        Text("在解压后的 host-service 文件夹打开终端，运行")
        ComputerCommand("node host.cjs")
    }
    Text("3. 把项目文件夹拖进窗口，回车。核对助手、地址和权限后输入 p，手机扫码连接。")
    TanukiDetails("配置助手或重新扫码") {
        Text("按 c 进入详细设置。在助手列表按 k 为 Claude 或 Gemini 配置专用 API Key 和模型。")
        Text("保持电脑端运行。二维码过期后按 p 重新生成，也可以粘贴完整连接信息。")
    }
}
