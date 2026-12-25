package com.tanuki.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import java.io.File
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

    @Test fun replacingPrivateKeyCannotReusePreviousFileOrPassphrase() {
        // 选择器只返回测试创建的临时文本文件。截取表单提交，不发起连接。
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("computer-test-", ".txt", context.cacheDir)
        var next: Uri? = null
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I,O> onLaunch(requestCode: Int, contract: ActivityResultContract<I,O>,
                    input: I, options: ActivityOptionsCompat?) {
                    check(contract is ActivityResultContracts.OpenDocument)
                    val item = next
                    if (item == null) dispatchResult(requestCode,Activity.RESULT_CANCELED,null)
                    else dispatchResult(requestCode,Activity.RESULT_OK,Intent().setData(item))
                }
            }
        }
        val attempts = mutableListOf<RemoteHostConfig>()
        val c = TanukiUiCallbacks(
            command = { error("不执行命令") }, install = {}, checkUpdates = {}, importFiles = {},
            measureStorage = {}, showNotices = {}, updateWebView = {}, webViewSettings = {},
            appSettings = {}, notifications = {}, connectRemoteHost = { target, _ -> attempts += target }
        )
        fun click(label: String) {
            compose.onNodeWithText(label).performScrollTo().assertIsEnabled().performClick()
            compose.waitForIdle()
        }
        fun fixture(label: String) = "-----BEGIN " + "PRIVATE KEY-----\n$label\n-----END " + "PRIVATE KEY-----"
        fun choose(previous: Boolean, contents: String?) {
            next = contents?.let { file.writeText(it); Uri.fromFile(file) }
            click(if (previous) "所选私钥文件" else "选择私钥文件")
            compose.waitUntil(5000) {
                compose.onAllNodesWithText("正在读取私钥").fetchSemanticsNodes().isEmpty()
            }
        }
        try {
            compose.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    TanukiDesignTheme {
                        ComputerDialog("fixture@example.invalid",RemoteHostUiState().render(),c,{},{})
                    }
                }
            }
            click("私钥")
            compose.onNodeWithText("连接").assertIsNotEnabled()
            choose(false,fixture("fixture-a"))
            val pass = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password) and hasSetTextAction())
            pass.performScrollTo().performTextReplacement("fixture-pass")
            choose(true,null)
            click("连接")
            assertEquals(fixture("fixture-a"),attempts.single().privateKey)
            assertEquals("fixture-pass",attempts.single().passphrase)
            choose(true,"x".repeat(RemoteHostConfig.MAX_PRIVATE_KEY_BYTES + 1))
            compose.onNodeWithText("未能读取私钥",substring = true).assertExists()
            compose.onNodeWithText("连接").assertIsNotEnabled()
            compose.onNodeWithText("所选私钥文件").assertDoesNotExist()
            assertEquals(1,attempts.size)
            choose(false,fixture("fixture-b"))
            click("连接")
            assertEquals(fixture("fixture-b"),attempts.last().privateKey)
            assertTrue(attempts.last().passphrase.isEmpty())
            pass.performScrollTo().performTextReplacement("second-pass")
            choose(true,fixture("fixture-c"))
            click("连接")
            assertEquals(fixture("fixture-c"),attempts.last().privateKey)
            assertTrue(attempts.last().passphrase.isEmpty())
            assertEquals(3,attempts.size)
        } finally {
            file.delete()
        }
    }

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
