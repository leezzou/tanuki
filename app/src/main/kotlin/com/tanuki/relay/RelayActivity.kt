package com.tanuki.relay

import android.os.Bundle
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

/** 独立的连接生命周期。只从本机加密存储选取已配对的设备，不接收外部 Intent 参数。 */
class RelayActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TanukiTheme {
                TanukiSystemBars(window, workbench = true)
                var selected by remember { mutableStateOf<String?>(null) }
                val id = selected
                if (id == null) PairingPage(onBack = ::finish, onConnect = { selected = it })
                else key(id) {
                    BackHandler { selected = null }
                    ConnectedDevice(id, onBack = { selected = null })
                }
            }
        }
    }

    @Composable
    private fun ConnectedDevice(id: String, onBack: () -> Unit) {
        var attempt by remember { mutableIntStateOf(0) }
        var progress by remember { mutableStateOf("正在核对电脑身份") }
        var problem by remember { mutableStateOf<String?>(null) }
        var ready by remember { mutableStateOf<Pair<String, RelayGateway>?>(null) }
        val hosts = remember { PairedHosts(applicationContext) }
        LaunchedEffect(attempt) {
            problem = null
            progress = "正在核对电脑身份"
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
            if (current == null) {
                Column(Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    if (problem == null) CircularProgressIndicator()
                    Text(problem ?: progress, style = MaterialTheme.typography.titleMedium)
                    if (problem != null) Button(onClick = { attempt++ }) { Text("重新连接") }
                    TextButton(onClick = onBack) { Text("返回我的电脑") }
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
