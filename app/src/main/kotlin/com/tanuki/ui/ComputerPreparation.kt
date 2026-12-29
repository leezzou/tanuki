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

private enum class ComputerGuide(val label: String) {
    DESKTOP("豆芽电脑端"), SSH("SSH 直连"), REMOTE("不在同一网络")
}

/** 首次准备优先扫码。已在填写 SSH 地址的用户直接查看当前表单的帮助。 */
@Composable
internal fun ComputerPreparation(
    onAddress: () -> Unit,
    onScan: (() -> Unit)?,
    fromScanner: Boolean = false,
    onPaste: (() -> Unit)? = null,
    showNetworks: Boolean = false,
    fromAddress: Boolean = false
) {
    var guide by remember(showNetworks, fromAddress, onScan != null) {
        mutableStateOf(when {
            showNetworks -> ComputerGuide.REMOTE
            fromAddress || onScan == null -> ComputerGuide.SSH
            else -> ComputerGuide.DESKTOP
        })
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ComputerOptions(ComputerGuide.entries.filter { it != ComputerGuide.DESKTOP || onScan != null },
            guide, { it.label }) { guide = it }
        val mode = guide
        key(mode) {
            var system by remember { mutableStateOf<ComputerSystem?>(null) }
            val selected = system
            if (mode != ComputerGuide.REMOTE) {
                Text(
                    if (mode == ComputerGuide.DESKTOP) "选择电脑系统" else "在哪台电脑上开启 SSH？",
                    style = MaterialTheme.typography.titleMedium
                )
                ComputerOptions(ComputerSystem.entries, selected, { it.label }) { system = it }
            }
            key(selected) {
                // 切出再切回同一选项也要作废旧按钮，避免误用新页面的草稿或链接。
                var active by remember { mutableStateOf(true) }
                DisposableEffect(Unit) { onDispose { active = false } }
                fun current() = active && mode == guide && selected == system
                fun launch(action: () -> Unit) {
                    if (current()) action()
                }
                when (mode) {
                    ComputerGuide.DESKTOP -> {
                        if (selected != null) DesktopDownloadPanel(selected, ::current)
                        DesktopPairingSteps(selected != null)
                        if (onScan != null) Button(onClick = { launch(onScan) }, modifier = Modifier.fillMaxWidth()) {
                            Text("去扫码")
                        }
                    }
                    ComputerGuide.SSH -> {
                        if (selected != null) {
                            SshPreparation(selected)
                            Text("填好地址就能点「检查连接」，无需先输密码。", style = MaterialTheme.typography.bodySmall)
                            Button(onClick = { launch(onAddress) }, modifier = Modifier.fillMaxWidth()) {
                                Text("去填写地址")
                            }
                            if (onScan != null) ComputerQrHelp(fromScanner) { launch(onScan) }
                        }
                    }
                    ComputerGuide.REMOTE -> {
                        NetworkPreparation(onScan != null || onPaste != null) { launch(onAddress) }
                        if (onScan != null) Button(onClick = { launch(onScan) }, modifier = Modifier.fillMaxWidth()) {
                            Text("扫描配对码")
                        }
                    }
                }
                if (mode != ComputerGuide.SSH && onPaste != null) {
                    OutlinedButton(onClick = { launch(onPaste) }, modifier = Modifier.fillMaxWidth()) {
                        Text("粘贴配对链接")
                    }
                }
                if (mode == ComputerGuide.DESKTOP) DesktopTroubleshooting(selected)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T : Any> ComputerOptions(
    options: List<T>, current: T?, label: (T) -> String, choose: (T) -> Unit
) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option ->
            FilterChip(selected = current == option, onClick = { choose(option) }, label = { Text(label(option)) })
        }
    }
}

@Composable
private fun DesktopDownloadPanel(system: ComputerSystem, current: () -> Boolean) {
    var processor by remember(system) { mutableStateOf<ComputerCpu?>(null) }
    Text(when (system) {
        ComputerSystem.WINDOWS -> "在 Windows 设置中查看「系统类型」。x64 选 Intel / AMD，ARM 处理器（如骁龙）选 Windows ARM64。"
        ComputerSystem.MAC -> "打开苹果菜单里的「关于本机」。Apple M 系列选 Apple 芯片，Intel 处理器选 Intel。"
        ComputerSystem.LINUX -> "64 位 Intel 或 AMD 选 x64，aarch64 选 ARM64。"
    }, style = MaterialTheme.typography.bodyMedium)
    ComputerOptions(system.processors, processor, system::labelFor) { processor = it }
    val cpu = processor ?: return
    val download = remember(system, cpu) { ComputerDownload(system, cpu) }
    key(download) {
        val link = remember(download) { download.link(BuildConfig.VERSION_NAME) }
        var active by remember { mutableStateOf(true) }
        DisposableEffect(Unit) { onDispose { active = false } }
        val context = LocalContext.current
        var result by remember { mutableStateOf<String?>(null) }
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(download.file, style = MaterialTheme.typography.titleSmall)
                Text("v${BuildConfig.VERSION_NAME} · 免安装版。复制链接，在电脑浏览器中打开。", style = MaterialTheme.typography.bodyMedium)
                FilledTonalButton(modifier = Modifier.fillMaxWidth(), onClick = {
                    if (active && current() && cpu == processor) {
                        result = try {
                            context.getSystemService(ClipboardManager::class.java)
                                .setPrimaryClip(ClipData.newPlainText(download.file, link))
                            "已复制下载链接"
                        } catch (_: RuntimeException) { "请展开下载链接，长按复制" }
                    }
                }) { Text(result ?: "复制电脑端下载链接") }
                TanukiDetails("查看下载链接") {
                    SelectionContainer { Text(link, style = MaterialTheme.typography.bodySmall) }
                    Text("请核对豆芽 GitHub 同版发布页上的文件名和 SHA-256。", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        val launcher = system.launcher
        Text(when (system) {
            ComputerSystem.WINDOWS -> "在电脑本地完整解压后，双击文件夹里的 $launcher。"
            ComputerSystem.MAC -> "完整解压后，打开文件夹里的 $launcher。需要 macOS 13.5 或更高版本。"
            ComputerSystem.LINUX -> "在解压后的文件夹里运行 $launcher。也可以在该目录打开终端，输入 ./$launcher。"
        }, style = MaterialTheme.typography.bodyMedium)
        Text(
            if (system == ComputerSystem.MAC) "整包未做 Apple 签名和公证。请用普通账户运行，若系统拦截请停止。"
            else "整包未签名。请用普通账户运行，若系统拦截请停止。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text("拖入可信项目文件夹或输入完整路径，按回车。有 o 选项时也可打开选择框。核对项目、助手和网络，确认权限。")
    }
}

@Composable
private fun DesktopPairingSteps(hasSystem: Boolean) {
    if (hasSystem) HorizontalDivider()
    Text(if (hasSystem) "连接手机" else "已打开电脑端？", style = MaterialTheme.typography.titleMedium)
    Text("手机和电脑连同一网络。在电脑端输入 p 并回车，保持窗口打开。看不到二维码时放大窗口。")
    Text("只扫自己电脑上的码。核对电脑上的身份指纹，再点「确认配对」。")
    Text("任务使用电脑上的账号与额度。文件管理、终端和安装申请默认关闭。",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun DesktopTroubleshooting(system: ComputerSystem?) {
    Text("二维码 3 分钟内可用一次。按 p 重新生成，旧码随即失效。请勿转发配对信息。",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    TanukiDetails("启动或配对遇到问题？") {
        if (system != null) Text(when (system) {
            ComputerSystem.WINDOWS -> "使用本地目录，保留 runtime 文件夹。系统需要 PowerShell 和 .NET。"
            ComputerSystem.MAC -> "首次配对需要 OpenSSL。请核对芯片类型并用能保留执行权限的工具解压。"
            ComputerSystem.LINUX -> "需要 glibc 2.28 以上、内核 4.18 以上和 OpenSSL。请用能保留执行权限的工具解压。"
        })
        Text("放大电脑窗口后按 p，或粘贴窗口中的完整配对链接。")
        Text("在助手列表按 m 安装或更新 Codex、Claude Code 或 Pi。直接看到启动设置时，先按 c。")
        Text("Claude Code 和 Gemini CLI 在助手列表按 k 配置电脑专用的 API Key 和模型。")
    }
}

@Composable
private fun NetworkPreparation(canPair: Boolean, onAddress: () -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("电脑终端和助手", style = MaterialTheme.typography.titleMedium)
            Text("电脑先开启 SSH。有专用网络就填手机能访问的地址。已设好 SSH 中继就用电脑生成的配对码。")
            OutlinedButton(onClick = onAddress, modifier = Modifier.fillMaxWidth()) {
                Text("填写专用网络地址")
            }
            if (canPair) {
                HorizontalDivider()
                Text("DSH Remote 对话", style = MaterialTheme.typography.titleMedium)
                Text("电脑已配置 DSH Remote 时，用它生成的配对码连接。此方式仅支持对话。")
            }
        }
    }
}

@Composable
private fun SshPreparation(system: ComputerSystem) {
    Text("手机和电脑连同一 Wi-Fi，电脑也可接同一路由器的网线。", style = MaterialTheme.typography.bodyMedium)
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (system) {
                ComputerSystem.MAC -> {
                    Text("1. 在「系统设置 → 通用 → 共享」打开「远程登录」，确认你的账户获准访问。")
                    Text("2. 点旁边的信息按钮，把显示的 ssh 命令填入手机的「电脑地址」。")
                    TanukiDetails("怎么分开填写？") {
                        Text("例如 ssh mei@192.168.1.20，地址填 192.168.1.20，用户名填 mei。请用你电脑显示的值。")
                    }
                }
                ComputerSystem.WINDOWS -> {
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
                ComputerSystem.LINUX -> {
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
