package com.tanuki.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import com.tanuki.ui.design.TanukiDesignTheme
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** 使用实际连接表单与控制器。合成会话页不读取配对资料、不发现附近主机、不请求模型或启动 Agent。 */
class ComputerConnectionDeviceTest {
    @get:Rule val compose = createComposeRule()

    private class Memory : KeyValueStore {
        private val data = ConcurrentHashMap<String, String>()
        override fun getString(key: String) = data[key]
        override fun putString(key: String, value: String) { data[key] = value }
        override fun remove(key: String) { data.remove(key) }
        override fun clear() { data.clear() }
    }

    private fun RemoteHostUiState.render() = TanukiUiModel(
        snapshot = Snapshot(), versions = emptyList(), recentLogs = emptyList(), storageUsage = "",
        deviceInfo = "", backgroundResult = null, versionName = "fixture", freeBytes = 0,
        remoteHost = saved, remote = status, remoteBusy = busy, remoteMessage = message, remoteError = error,
        remotePendingFingerprint = pendingFingerprint, remotePendingHost = pendingHost,
        remoteStage = stage, remoteCompletedStages = completedStages, remoteFailure = failure,
        remoteAttemptSucceeded = attemptSucceeded, remoteLocalPort = localPort,
        remoteAttemptConfig = attemptConfig, remoteAttemptProfileId = attemptProfileId,
        remoteCancellableId = cancellableAttemptId
    )

    @Test fun confirmRejectCorrectAndReturn() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "isolated" && args.getString("sshFixtureUi") == "true")
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName.endsWith(".rewrite.workspacecheck"))
        val port = requireNotNull(args.getString("sshFixturePort")).toInt()
        val code = requireNotNull(args.getString("sshFixtureFingerprint"))
        require(port in 1024..65535 && code.matches(Regex("[a-zA-Z0-9_-]{43}")))
        val expected = "SHA256:" + code.replace('-', '+').replace('_', '/')
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val storage = RemoteHostStorage(Memory(), Memory(), AesGcmSecretVault(key, Memory()))
        val controller = RemoteHostController(
            storage, JschSshTransport(timeoutMs = 6500), scope, RemoteHostMachine(),
            httpProbe = { error("仅 SSH 不应探测 DSH") }
        )
        val returns = AtomicInteger(0)
        val c = TanukiUiCallbacks(
            command = { error("不应执行本机命令") }, install = {}, checkUpdates = {}, importFiles = {},
            measureStorage = {}, showNotices = {}, updateWebView = {}, webViewSettings = {},
            appSettings = {}, notifications = {},
            connectRemoteHost = { target, profile ->
                check(target.host == "127.0.0.1" && target.sshPort == port && target.user == "fixture")
                check(target.sshOnly && !target.managed && target.relay == null && profile == null)
                controller.connect(target, null)
            },
            confirmRemoteAttempt = controller::confirmAttempt,
            cancelRemoteAttempt = controller::cancelAttempt,
            disconnectRemoteHost = controller::disconnect
        )
        fun waitFor(condition: (RemoteHostUiState) -> Boolean) {
            compose.waitUntil(timeoutMillis = 15_000) { condition(controller.ui.value) }
            compose.waitForIdle()
        }
        fun click(label: String) {
            compose.onNodeWithText(label).performScrollTo().assertIsEnabled().performClick()
        }
        fun password(value: String) {
            compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password) and hasSetTextAction())
                .performScrollTo().performTextReplacement(value)
        }
        fun pending() {
            waitFor { it.pendingFingerprint != null && !it.busy }
            assertEquals(expected, controller.ui.value.pendingFingerprint)
            assertNull(storage.load())
            assertNull(storage.knownFingerprint("127.0.0.1", port))
            compose.onNodeWithText("确认电脑身份").assertIsDisplayed()
            compose.onNodeWithText(expected).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("信任并连接").assertIsNotEnabled()
        }
        fun trust() {
            compose.onNode(isToggleable()).performScrollTo().assertIsOff().performClick()
            click("信任并连接")
        }
        try {
            compose.setContent {
                val state by controller.ui.collectAsState()
                var show by remember { mutableStateOf(true) }
                TanukiDesignTheme {
                    if (show) {
                        ComputerDialog("", state.render(), c, onClose = { show = false }, onConnected = {
                            returns.incrementAndGet()
                            show = false
                        })
                    } else {
                        Column {
                            Text(if (state.status.sshConnected) "已返回电脑会话" else "已返回手机会话")
                            if (state.status.sshConnected) {
                                Button(onClick = c.disconnectRemoteHost) { Text("断开连接") }
                            }
                        }
                    }
                }
            }
            compose.onNodeWithText("电脑地址").performTextReplacement("ssh -p $port fixture@127.0.0.1")
            compose.onNodeWithText("127.0.0.1 · SSH $port").assertExists()
            click("修改")
            compose.onNodeWithText("电脑用户名").performTextReplacement("fixture")
            compose.onNodeWithText("127.0.0.1 · SSH $port").assertExists()
            password("isolated-denied")
            click("连接")
            pending()
            val previous = checkNotNull(controller.ui.value.cancellableAttemptId)
            click("查看 Windows 命令")
            compose.onNodeWithText("Get-ChildItem", substring = true).performScrollTo().assertIsDisplayed()
            click("查看 Mac / Linux 命令")
            trust()
            waitFor { !it.busy && it.failure?.kind == RemoteFailureKind.AUTHENTICATION }
            assertNull(storage.load())
            assertNull(storage.knownFingerprint("127.0.0.1", port))
            compose.onNodeWithText("SSH 用户认证失败").performScrollTo().assertIsDisplayed()
            // 不改输入重试时，第二次请求值相等但身份不同，仍应能进入确认卡，不能卡在禁用按钮。
            click("重新连接")
            pending()
            check(!controller.confirmAttempt(previous) && !controller.cancelAttempt(previous))
            pending()
            compose.onNode(hasText("取消") and hasAnyAncestor(hasScrollAction())).performScrollTo().performClick()
            waitFor { !it.busy && it.pendingFingerprint == null && it.attemptConfig == null }
            assertEquals(0, returns.get())
            password("isolated-test-only")
            click("连接")
            pending()
            trust()
            waitFor { it.status.phase == RemotePhase.SSH_ONLY && it.attemptSucceeded && returns.get() == 1 }
            assertEquals(expected, storage.knownFingerprint("127.0.0.1", port))
            assertTrue(storage.load()?.let { it.password == "isolated-test-only" && it.sshOnly } == true)
            compose.onNodeWithText("已返回电脑会话").assertIsDisplayed()
            compose.onNodeWithText("确认电脑身份").assertDoesNotExist()
            compose.onNodeWithText("断开连接").performClick()
            waitFor { !it.status.sshConnected && it.status.phase == RemotePhase.LOCAL }
            compose.onNodeWithText("已返回手机会话").assertIsDisplayed()
            assertEquals(1, returns.get())
        } finally {
            controller.close()
            scope.cancel()
        }
    }
}
