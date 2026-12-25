package com.tanuki.relay

import android.os.Bundle
import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.tanuki.BuildConfig
import com.tanuki.TanukiApp
import com.tanuki.chat.AgentPool
import com.tanuki.chat.ChatSurface
import com.tanuki.chat.WorkspaceHub
import com.tanuki.ui.*
import com.tanuki.web.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull

/** 独立的连接生命周期。只从本机加密存储选取已配对的设备，不接收外部 Intent 参数。 */
class RelayActivity : ComponentActivity() {
    companion object {
        // 非导出页面仅接收本机记录标识。配对码、凭据、服务器和地址都不经过 Intent。
        private const val LOCAL_ID = "pairedComputer"

        internal fun visit(context: Context, id: String): Intent {
            require(id.length in 1..128)
            return Intent(context, RelayActivity::class.java).putExtra(LOCAL_ID, id)
        }
    }

    // 仅用于隔离的预览版模拟器测试。生产连接只读取当前应用自己的配对记录。
    internal var desktopHostsForTest: DesktopHosts? = null

    private fun desktopHosts(): DesktopHosts {
        if (packageName == "com.tanuki.modern.rewrite.workspacecheck" &&
            applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            desktopHostsForTest?.let { return it }
        }
        return DesktopHosts(applicationContext)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(LOCAL_ID)
        if (id == null || id.length !in 1..128 || savedInstanceState != null) {
            // 进程被重建时不自动连接或重新启动电脑上的服务。
            finish()
            return
        }
        setContent {
            TanukiTheme {
                TanukiSystemBars(window, workbench = true)
                BackHandler { finish() }
                ConnectedDevice(id, onBack = ::finish)
            }
        }
    }

    @Composable
    private fun ConnectedDevice(id: String, onBack: () -> Unit) {
        var attempt by remember { mutableIntStateOf(0) }
        var progress by remember { mutableStateOf("正在核对电脑身份") }
        var problem by remember { mutableStateOf<String?>(null) }
        var ready by remember { mutableStateOf<Pair<String, RelayGateway>?>(null) }
        var desktop by remember { mutableStateOf<DesktopConnection?>(null) }
        var slot by remember { mutableStateOf<DesktopResumeSlot?>(null) }
        val hosts = remember { PairedHosts(applicationContext) }
        val retry = remember(id) { DesktopRetry() }
        LaunchedEffect(attempt) {
            val generation = attempt
            desktop = null
            slot = null
            ready = null
            problem = null
            progress = "正在核对电脑身份"
            if (id.startsWith("desktop:")) {
                try {
                    val registry = desktopHosts()
                    registry.connect(id).use { connection ->
                        slot = registry.resumeSlot(connection)
                        desktop = connection
                        setResult(RESULT_OK)
                        // 打开电脑时只建立已验证的连接，用户选 DSH 后才交给原有聊天页。
                        snapshotFlow { ready?.second }.filterNotNull().first()
                        problem = connection.disconnected()
                    }
                } catch (_: TimeoutCancellationException) {
                    problem = "连接超时，请检查同一 Wi-Fi 下的电脑是否在线"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: PairProblem) {
                    problem = e.message
                } catch (_: Exception) {
                    problem = "未能连接电脑，请检查桌面端的配对状态"
                } finally {
                    if (attempt == generation) {
                        desktop = null
                        slot = null
                        ready = null
                    }
                }
                return@LaunchedEffect
            }
            val channel = RelayChannel()
            val invalidation = launch(start = CoroutineStart.UNDISPATCHED) {
                PairedHosts.invalidations.first { it == id }
                channel.close()
            }
            try {
                val credentials = authorizedPeer(hosts, id)
                try {
                    pairRequire(hosts.isCurrent(id, credentials), "配对已更改，请重新连接")
                    progress = "正在连接 ${credentials.hostName}"
                    channel.connect(credentials, BuildConfig.VERSION_NAME)
                } finally {
                    credentials.privateKey.fill(0)
                }
                progress = "正在打开电脑上的 DSH"
                val gateway = RelayGateway(channel)
                gateway.verify()
                pairRequire(hosts.isCurrent(id, credentials), "配对已更改，请重新连接")
                ready = credentials.hostName to gateway
                setResult(RESULT_OK)
                val watch = launch {
                    while (isActive) {
                        delay(45_000)
                        val current = try { hosts.isCurrent(id, credentials) } catch (_: Exception) { false }
                        if (!current) {
                            channel.close()
                            break
                        }
                    }
                }
                problem = channel.disconnected()
                watch.cancel()
            } catch (_: TimeoutCancellationException) {
                problem = "等待电脑超时，请确认电脑在线"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: PairProblem) {
                problem = e.message
            } catch (_: Exception) {
                problem = "连接失败，请检查网络和电脑上的 DSH Remote"
            } finally {
                ready = null
                invalidation.cancel()
                channel.close()
            }
        }

        Surface(Modifier.fillMaxSize()) {
            val current = ready
            val computer = desktop
            if (current == null && computer != null) key(computer) {
                DesktopSurface(this,computer,checkNotNull(slot),retry,
                    onChat = { if (desktop === computer) ready = computer.name to it },
                    onBack = onBack,
                    onRetry = { if (desktop === computer) attempt++ })
            } else if (current == null) {
                Column(Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    if (problem == null) CircularProgressIndicator()
                    Text(problem ?: progress, style = MaterialTheme.typography.titleMedium)
                    if (problem != null) Button(onClick = { attempt++ }) { Text("重新连接") }
                    TextButton(onClick = onBack) { Text("返回电脑列表") }
                }
            } else key(current.second) {
                RemoteChat(current.first, current.second, onBack)
            }
        }
    }

    @Composable
    private fun RemoteChat(host: String, gateway: RelayGateway, onBack: () -> Unit) {
        val scope = rememberCoroutineScope()
        val runtime = (application as TanukiApp).runtime
        val client = remember { DshNativeClient(gateway) }
        val pool = remember { AgentPool(runtime, null, relayOnly = true) }
        val hub = remember { WorkspaceHub(runtime, pool, client, this) }
        val controller = remember {
            val admin = DshSessionAdminClient(DshAdminTransportAdapter(client::call))
            DshNativeController(client, scope, renameRemote = admin::renameSession, createRemote = admin::createSession)
        }
        val approval = remember {
            DshApprovalController(endpointProvider = { null }, scope = scope,
                toolLookup = { session, call -> controller.tool(session, call) }, sessionFactory = gateway::approvals)
        }
        val composer = remember {
            DshComposerController(
                client = DshComposerClient(DshComposerSendRecorder(DshNativeComposerRemote(client))),
                drafts = MemoryDshDraftStore(), scope = scope, onSent = controller::onPromptAccepted
            )
        }
        LaunchedEffect(client) {
            approval.start()
            controller.refresh()
            approval.seedRunning(controller.state.first { it.sessions.isNotEmpty() }.sessions)
        }
        LaunchedEffect(composer) { bindDshComposerRunState(controller.state, composer) }
        DisposableEffect(client) {
            onDispose {
                approval.close()
                composer.close()
                controller.close()
                pool.close()
            }
        }
        var link by remember { mutableStateOf<String?>(null) }
        ChatSurface(this, client, controller, composer, approval, pool, Modifier.fillMaxSize(),
            host = host, online = true, sshOnly = false, installed = true, busy = false, agentReady = false,
            onBrowser = {}, onLink = { link = it }, onHosts = onBack, onStart = {}, hub = hub,
            overview = mapOf("simple" to true, "needsGuide" to false))
        link?.let { url ->
            val clipboard = LocalClipboardManager.current
            AlertDialog(onDismissRequest = { link = null }, title = { Text("电脑发来的链接") },
                text = { Text(url, maxLines = 6) },
                confirmButton = {
                    TextButton(onClick = { clipboard.setText(AnnotatedString(url)); link = null }) { Text("复制链接") }
                },
                dismissButton = { TextButton(onClick = { link = null }) { Text("取消") } })
        }
    }
}

/** 授权只在未打开连接、仅核对身份的阶段允许续期一次。连接建立之后从不重放写操作。 */
internal suspend fun authorizedPeer(
    hosts: PairedHosts, id: String, lookup: suspend (RelayCredentials) -> org.json.JSONObject = PairHttps::peer
): RelayCredentials {
    for (attempt in 0..1) {
        val credentials = hosts.credentials(id, refresh = attempt == 1)
        try {
            verifyPeer(credentials, lookup(credentials))
            return credentials
        } catch (e: Exception) {
            credentials.privateKey.fill(0)
            if (attempt != 0 || e !is PairProblem || e.code != "RELAY_UNAUTHORIZED") throw e
        }
    }
    throw PairProblem("请重新配对电脑")
}
