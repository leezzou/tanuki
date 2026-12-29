package com.tanuki.ui

import android.app.Activity
import android.content.ContextWrapper
import android.content.pm.PackageManager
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.tanuki.relay.ComputerCode
import com.tanuki.relay.ComputerEntry
import com.tanuki.relay.ComputerEntryCard
import com.tanuki.relay.encoded
import com.tanuki.relay.ComputerScanSession
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import com.tanuki.ui.design.TanukiDesignTheme
import java.net.ConnectException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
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
        remoteCancellableId = cancellableAttemptId, remoteAttemptReceipt = attemptReceipt
    )

    private class Choices {
        var scanner by mutableStateOf(ComputerScanSession())
        var promoteGuide by mutableStateOf(true)
        var desktopReviews = 0
        var enabled by mutableStateOf(true)
        var address by mutableStateOf<String?>(null)
        var launches = 0
    }

    // 使用真实的入口、扫码页和表单。禁用实机相机，不创建配对存储，不接受外部 Intent。
    private fun choices(): Choices {
        val fixture = Choices()
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I,O> onLaunch(requestCode: Int, contract: ActivityResultContract<I,O>,
                    input: I, options: ActivityOptionsCompat?) {
                    fixture.launches++
                    error("帮助不应主动请求权限或打开外部程序")
                }
            }
        }
        val callbacks = TanukiUiCallbacks(
            command = { error("不执行命令") }, install = {}, checkUpdates = {}, importFiles = {},
            measureStorage = {}, showNotices = {}, updateWebView = {}, webViewSettings = {},
            appSettings = {}, notifications = {}, connectRemoteHost = { _, _ -> error("不应自动连接") }
        )
        compose.setContent {
            TanukiDesignTheme {
                val context = LocalContext.current
                val cameraOff = remember(context) {
                    object : ContextWrapper(context) {
                        override fun checkSelfPermission(permission: String) =
                            if (permission == android.Manifest.permission.CAMERA) PackageManager.PERMISSION_DENIED
                            else super.checkSelfPermission(permission)
                    }
                }
                CompositionLocalProvider(
                    LocalContext provides cameraOff,
                    LocalActivityResultRegistryOwner provides owner,
                    LocalDensity provides Density(LocalDensity.current.density, 1.5f)
                ) {
                    Column(Modifier.width(260.dp).height(240.dp).verticalScroll(rememberScrollState())) {
                        ComputerEntryCard(
                            enabled = fixture.enabled && fixture.address == null,
                            promoteGuide = fixture.promoteGuide,
                            scanner = fixture.scanner,
                            onAddress = { fixture.address = "" }
                        ) { code ->
                            when (code) {
                                is ComputerCode.DirectSsh -> fixture.address = code.link
                                is ComputerCode.Desktop -> code.link.use { fixture.desktopReviews++ }
                                else -> error("未预期的配对类型")
                            }
                        }
                    }
                    fixture.address?.let { address ->
                        ComputerDialog(address, RemoteHostUiState().render(), callbacks,
                            onClose = { fixture.address = null },
                            onConnected = { error("不应自动连接") },
                            onScan = { fixture.address = null; fixture.scanner.open() },
                            onPaste = { fixture.address = null; fixture.scanner.open(ComputerEntry.PASTE) })
                    }
                }
            }
        }
        return fixture
    }

    private fun choose(label: String) {
        compose.onNode(hasText(label) and hasClickAction() and isEnabled())
            .performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
    }

    private class CheckForm {
        var visible by mutableStateOf(true)
        var initialAddress by mutableStateOf("")
        var remote by mutableStateOf(RemoteHostStatus())
        var response by mutableStateOf(RemoteHostUiState())
        val submitted = ConcurrentLinkedQueue<RemoteHostConfig>()
    }

    private fun checkForm(probe: ComputerHandshake, compact: Boolean = false): CheckForm {
        val form = CheckForm()
        val callbacks = TanukiUiCallbacks(
            command = { error("不执行本机命令") }, install = {}, checkUpdates = {}, importFiles = {},
            measureStorage = {}, showNotices = {}, updateWebView = {}, webViewSettings = {},
            appSettings = {}, notifications = {},
            connectRemoteHost = { config, _ -> form.submitted.add(config) },
            confirmRemoteAttempt = { error("检查不能确认指纹") },
            cancelRemoteAttempt = { error("检查不能取消其他连接") },
            disconnectRemoteHost = { error("检查不能断开旧主机") }
        )
        compose.setContent {
            TanukiDesignTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides if (compact) Density(density.density, 1.6f) else density) {
                    if (form.visible) ComputerDialog(form.initialAddress, form.response.copy(status = form.remote).render(), callbacks,
                        onClose = { form.visible = false }, onConnected = { error("检查不能自动登录") },
                        modifier = if (compact) Modifier.requiredSize(288.dp, 360.dp) else Modifier,
                        handshake = probe)
                }
            }
        }
        return form
    }

    private fun waitForCheck(result: ComputerCheckResult? = null) {
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("检查连接") and isEnabled()).fetchSemanticsNodes().isNotEmpty() &&
                (result == null || compose.onAllNodes(hasText(result.message)).fetchSemanticsNodes().isNotEmpty())
        }
        result?.let {
            val message = compose.onNodeWithText(it.message)
            if (!it.failed) message.performScrollTo()
            message.assertIsDisplayed()
        }
    }

    private class LastLogin {
        val config = RemoteHostConfig("fixture.invalid", 2222, "tester", RemoteAuthType.PASSWORD,
            password = "previous-example", sshOnly = true)
        var model by mutableStateOf<TanukiUiModel?>(null)
        var available by mutableStateOf(true)
        var changes = 0
    }

    private fun lastLogin(): LastLogin {
        val login = LastLogin()
        login.model = RemoteHostUiState(saved = login.config).render()
        compose.setContent {
            TanukiDesignTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, 1.4f)) {
                    Column(Modifier.width(300.dp).verticalScroll(rememberScrollState())) {
                        ComputerStatusCard(checkNotNull(login.model),
                            onOpen = { error("修改登录不能进入电脑") }, onCancel = { error("不能取消连接") },
                            onDisconnect = { error("不能断开旧连接") }, onStopManaged = { error("不能停止服务") },
                            onEdit = if (login.available) ({ login.changes += 1 }) else null,
                            onForget = { error("不能清除配置") }, onConnectSaved = { error("不能发起连接") })
                    }
                }
            }
        }
        return login
    }

    @Test fun quickLoginIsEditableWithoutExpandingDetailsWhenConnectedOrDisconnected() {
        val login = lastLogin()
        val action = compose.onNodeWithText("修改登录")
        action.performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, login.changes)
            login.model = checkNotNull(login.model).copy(remote = RemoteHostStatus(
                RemotePhase.SSH_ONLY, host = "合成电脑", agentConnectionId = 7))
        }
        action.performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("连接详情").performScrollTo().performClick()
        compose.onNodeWithText("编辑配置").assertDoesNotExist()
        compose.onNodeWithText("清除配置与主机密钥").assertExists()
        compose.runOnIdle { assertEquals(2, login.changes) }
    }

    @Test fun quickLoginHonorsPendingConsentAndNamedOrManagedHostsKeepTheirOwnEditor() {
        val login = lastLogin()
        val initial = checkNotNull(login.model)
        val action = compose.onNodeWithText("修改登录")
        compose.runOnIdle { login.model = initial.copy(remotePendingFingerprint = "合成指纹") }
        action.assertIsNotEnabled()
        compose.runOnIdle { login.model = initial.copy(remoteBusy = true) }
        action.assertIsNotEnabled()
        compose.runOnIdle { login.model = initial.copy(remoteSourceProfileId = "saved") }
        action.assertDoesNotExist()
        compose.runOnIdle { login.model = initial.copy(remoteHost = login.config.copy(sshOnly = false, managed = true)) }
        action.assertDoesNotExist()
        compose.onNodeWithText("连接详情").performScrollTo().performClick()
        compose.onNodeWithText("编辑配置").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, login.changes)
            login.model = initial
            login.available = false
        }
        action.assertDoesNotExist()
        compose.onNodeWithText("编辑配置").assertDoesNotExist()
    }

    @Test fun savedSshUsesLoginCorrectionAndKeepsAdvancedEditingBehindMore() {
        val ssh = RemoteHostProfile("saved-b", "电脑 B", RemoteHostConfig("fixture.invalid", 2222, "second",
            RemoteAuthType.PASSWORD, password = "previous-example", sshOnly = true))
        val managed = RemoteHostProfile("saved-a", "电脑 A", ssh.config.copy(
            host = "managed.invalid", sshOnly = false, managed = true))
        val view = RemoteHostUiState().render().copy(remoteProfiles = listOf(managed, ssh),
            remoteActiveProfileId = managed.id)
        val changed = ConcurrentLinkedQueue<RemoteHostProfile>()
        val edited = ConcurrentLinkedQueue<RemoteHostProfile>()
        compose.setContent {
            TanukiDesignTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, 1.4f)) {
                    Column(Modifier.width(300.dp).verticalScroll(rememberScrollState())) {
                        SavedProfilesCard(view, onConnect = { error("不能发起连接") },
                            onCorrect = { changed.add(it) }, onEdit = { edited.add(it) },
                            onDelete = { error("不能删除未确认的连接") })
                    }
                }
            }
        }
        compose.onNodeWithText("修改登录").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(ssh, changed.single())
        assertTrue(edited.isEmpty())
        compose.onNodeWithText("高级编辑").assertDoesNotExist()
        compose.onNodeWithText("更多").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("高级编辑").assertIsDisplayed().performClick()
        compose.onNodeWithText("编辑").performScrollTo().performClick()
        assertEquals(listOf(ssh, managed), edited.toList())
    }

    @Test fun directCorrectionStartsWithAddressAndUserButNeverAnOldPassword() {
        val target = RemoteHostConfig("fixture.invalid", 2222, "first", RemoteAuthType.PASSWORD,
            password = "initial-fixture", sshOnly = true)
        val submitted = ConcurrentLinkedQueue<RemoteHostConfig>()
        val fix = checkNotNull(RemoteRecoveryTarget(target, "memory", "电脑 A", false, false)
            .correction { updated, confirmed -> check(confirmed == null); submitted.add(updated); false })
        val hooks = TanukiUiCallbacks(
            command = { error("不执行本机命令") }, install = {}, checkUpdates = {}, importFiles = {},
            measureStorage = {}, showNotices = {}, updateWebView = {}, webViewSettings = {},
            appSettings = {}, notifications = {}, connectRemoteHost = { _, _ -> error("不能绕过原连接") }
        )
        compose.setContent {
            TanukiDesignTheme {
                ComputerDialog(fix.address, RemoteHostUiState().render(), hooks,
                    onClose = {}, onConnected = { error("连接已失效") }, correction = fix)
            }
        }
        compose.onNodeWithText("电脑上的服务").assertDoesNotExist()
        compose.onNode(hasText("fixture.invalid:2222") and hasSetTextAction()).assertExists()
        compose.onNode(hasText("first") and hasSetTextAction()).assertExists()
        compose.onNodeWithText("连接成功后更新「电脑 A」的登录信息。").assertExists()
        val password = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password) and hasSetTextAction())
        choose("连接")
        compose.onNodeWithText("请填写 SSH 密码", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(submitted.isEmpty())
        password.performTextReplacement("fixture-new")
        compose.onNodeWithText("电脑用户名").performScrollTo().performTextReplacement("second")
        choose("连接")
        assertTrue(submitted.isEmpty())
        password.performTextReplacement("fixture-last")
        choose("连接")
        val request = submitted.single()
        assertTrue(request == target.copy(user = "second", password = "fixture-last"))
        compose.onNodeWithText("连接已变化，请关闭此页后重新选择电脑", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun directKeyCorrectionKeepsMethodAndRequiresNewSelection() {
        val encoded = "-----BEGIN " + "PRIVATE KEY-----\nfixture\n-----END " + "PRIVATE KEY-----"
        val target = RemoteHostConfig("fixture.invalid", user = "tester", auth = RemoteAuthType.PRIVATE_KEY,
            privateKey = encoded, passphrase = "private-fixture", sshOnly = true)
        val fix = checkNotNull(RemoteRecoveryTarget(target, null, "", false, false)
            .correction { _, _ -> error("未重选文件不得提交") })
        val hooks = TanukiUiCallbacks(
            command = { error("不执行本机命令") }, install = {}, checkUpdates = {}, importFiles = {},
            measureStorage = {}, showNotices = {}, updateWebView = {}, webViewSettings = {},
            appSettings = {}, notifications = {}, connectRemoteHost = { _, _ -> error("不能使用之前的密钥") }
        )
        compose.setContent {
            TanukiDesignTheme {
                ComputerDialog(fix.address, RemoteHostUiState().render(), hooks,
                    onClose = {}, onConnected = { error("未登录") }, correction = fix)
            }
        }
        compose.onNodeWithText("选择私钥文件").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("私钥口令（可选）").assertIsNotEnabled()
        compose.onNodeWithText("连接").assertIsNotEnabled()
        choose("密码")
        choose("连接")
        compose.onNodeWithText("请填写 SSH 密码", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun narrowFormRevealsEachProblemWithoutScrollingOrResubmitting() {
        val form = checkForm(ComputerHandshake { _, _ -> error("不能自动探测") }, compact = true)
        val address = compose.onNodeWithText("电脑地址")
        val user = compose.onNodeWithText("电脑用户名")
        val password = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password) and hasSetTextAction())
        fun visibleError(text: String) = compose.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()

        choose("地址和用户名在哪？")
        choose("Linux")
        choose("去填写地址")
        address.assertIsDisplayed()
        // 同一处未修正，再次滑到底部点连接，仍要回到出错的输入框。
        repeat(2) {
            choose("连接")
            visibleError("请输入电脑 IP、主机名或 SSH 登录地址")
            address.assertIsDisplayed()
        }
        address.performTextReplacement("fixture.invalid")
        choose("连接")
        visibleError("请输入电脑的登录用户名")
        user.assertIsDisplayed().performTextReplacement("fixture")
        choose("连接")
        visibleError("请填写 SSH 密码")
        assertTrue(form.submitted.isEmpty())
        password.assertIsDisplayed().performTextReplacement("fixture-only")
        choose("连接")
        val request = form.submitted.single()
        compose.runOnIdle {
            form.response = RemoteHostUiState(busy = true, attemptConfig = request, attemptReceipt = 17)
        }
        // 等待认证期间用户在看地址。失败后不依赖测试代码主动滚到密码框。
        compose.onNodeWithText("地址和用户名在哪？").performScrollTo()
        password.assertIsNotDisplayed()
        compose.runOnIdle {
            form.response = form.response.copy(busy = false, failure = RemoteFailureInfo(
                RemoteConnectionStage.AUTHENTICATION, RemoteFailureKind.AUTHENTICATION,
                "SSH 用户认证失败", "请核对用户名和登录密码"
            ))
        }
        visibleError("SSH 用户认证失败")
        password.assertIsDisplayed().performTextReplacement("fixture-corrected")
        compose.onNodeWithText("SSH 用户认证失败").assertDoesNotExist()
        assertEquals(1, form.submitted.size)
        choose("连接")
        assertEquals(request.copy(password = "fixture-corrected"), form.submitted.last())
        assertEquals(2, form.submitted.size)
        compose.runOnIdle {
            form.response = RemoteHostUiState(
                attemptConfig = form.submitted.last(), attemptReceipt = 18,
                failure = RemoteConnectionErrors.from(ConnectException("fixture"), RemoteConnectionStage.TCP)
            )
        }
        visibleError("目标端口拒绝连接")
        address.assertIsDisplayed().performTextReplacement("changed.invalid")
        assertTrue(password.fetchSemanticsNode().config[SemanticsProperties.EditableText].isEmpty())
        assertEquals(2, form.submitted.size)
    }

    @Test fun checkBeforeLoginLeavesCurrentComputerAndConfirmationUntouched() {
        val observed = ConcurrentLinkedQueue<RemoteHostConfig>()
        val form = checkForm(ComputerHandshake { target, _ -> observed.add(target) })
        compose.runOnIdle {
            form.remote = RemoteHostStatus(RemotePhase.SSH_ONLY, host = "合成旧电脑", agentConnectionId = 41)
        }
        compose.onNodeWithText("检查连接").assertIsNotEnabled()
        val address = compose.onNodeWithText("电脑地址")
        address.performTextReplacement("ssh fixture@fixture.invalid -p 2222")
        compose.waitForIdle()
        assertTrue(observed.isEmpty())
        repeat(3) { index ->
            choose("检查连接")
            compose.waitUntil(5_000) { observed.size == index + 1 }
            waitForCheck(ComputerCheckResult.RESPONDED)
            assertEquals(RemoteHostConfig(host = "fixture.invalid", sshPort = 2222, sshOnly = true), observed.last())
        }
        compose.onNodeWithText("确认电脑身份").assertDoesNotExist()
        compose.onNodeWithText("切换电脑？").assertDoesNotExist()
        address.performScrollTo().performTextReplacement("ssh fixture@fixture.invalid -p 2223")
        compose.onNodeWithText(ComputerCheckResult.RESPONDED.message).assertDoesNotExist()
        assertEquals(3, observed.size)
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password) and hasSetTextAction())
            .performScrollTo().performTextReplacement("fixture-only")
        choose("连接")
        compose.onNodeWithText("切换电脑？").assertIsDisplayed()
        assertTrue(form.submitted.isEmpty())
        compose.onNodeWithText("继续连接").performClick()
        compose.runOnIdle {
            assertEquals(41, form.remote.agentConnectionId)
            assertEquals(2223, form.submitted.single().sshPort)
            assertEquals("fixture", form.submitted.single().user)
            assertEquals("fixture-only", form.submitted.single().password)
        }
    }

    @Test fun refusedCheckOpensPreparationWithoutTakingDraftCredentials() {
        val observed = ConcurrentLinkedQueue<RemoteHostConfig>()
        val form = checkForm(ComputerHandshake { target, _ ->
            observed.add(target)
            throw ConnectException("hidden-fixture-data")
        }, compact = true)
        compose.onNodeWithText("电脑地址").performTextReplacement("fixture.invalid")
        compose.onNodeWithText("电脑用户名").performScrollTo().performTextReplacement("fixture")
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password) and hasSetTextAction())
            .performScrollTo().performTextReplacement("fixture-only")
        choose("检查连接")
        waitForCheck(ComputerCheckResult.REFUSED)
        assertEquals(RemoteHostConfig(host = "fixture.invalid", sshOnly = true), observed.single())
        compose.onNodeWithText("hidden-fixture-data", substring = true).assertDoesNotExist()
        choose("如何开启远程登录？")
        choose("Mac")
        compose.onNodeWithText("远程登录", substring = true).assertExists()
        choose("去填写地址")
        assertEquals(1, observed.size)
        assertTrue(form.submitted.isEmpty())
        choose("连接")
        assertEquals("fixture", form.submitted.single().user)
        assertEquals("fixture-only", form.submitted.single().password)
    }

    @Test fun cancelledCheckCannotOutliveEditsSwitchOrDismissal() {
        val releases = List(5) { CompletableDeferred<Unit>() }
        val started = AtomicInteger()
        val finished = AtomicInteger()
        val attempts = ConcurrentHashMap<Int, SshPendingDial>()
        val form = checkForm(ComputerHandshake { _, _ ->
            val index = started.getAndIncrement()
            attempts[index] = checkNotNull(currentCoroutineContext()[SshPendingDial])
            try { withContext(NonCancellable) { releases[index].await() } }
            finally { finished.incrementAndGet() }
        })
        try {
            compose.onNodeWithText("电脑地址").performTextReplacement("fixture.invalid")
            for (index in releases.indices) {
                choose("检查连接")
                compose.waitUntil(5_000) { attempts.containsKey(index) }
                compose.onNodeWithText("连接").assertIsNotEnabled()
                when (index) {
                    0 -> choose("取消检查")
                    1 -> compose.onNodeWithText("电脑地址").performTextReplacement("fixture.invalid:2222")
                    2 -> compose.runOnIdle {
                        form.remote = RemoteHostStatus(RemotePhase.SSH_ONLY, agentConnectionId = 42)
                    }
                    // 模拟表单收到另一张扫码地址卡片。无需相机，也不实际连接。
                    3 -> compose.runOnIdle { form.initialAddress = "ssh://other@fixture.invalid:2223" }
                    4 -> compose.onNodeWithText("取消").performClick()
                }
                compose.waitForIdle()
                assertThrows(kotlinx.coroutines.CancellationException::class.java) { attempts.getValue(index).ensureOpen() }
                if (index != releases.lastIndex) compose.onNodeWithText("检查连接").assertIsNotEnabled()
                releases[index].complete(Unit)
                compose.waitUntil(5_000) { finished.get() == index + 1 }
                if (index != releases.lastIndex) waitForCheck()
                compose.onNodeWithText(ComputerCheckResult.RESPONDED.message).assertDoesNotExist()
            }
            compose.onNodeWithText("电脑地址").assertDoesNotExist()
            assertTrue(form.submitted.isEmpty())
            assertEquals(releases.size, started.get())
        } finally { releases.forEach { it.complete(Unit) } }
    }

    @Test fun pasteOnFirstPagePrefillsSshOnlyAfterRecognitionWithoutCameraOrLogin() {
        val fixture = choices()
        choose("粘贴连接信息")
        val field = compose.onNodeWithText("SSH 地址或电脑配对链接")
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        compose.onNodeWithText("打开相机扫码").assertDoesNotExist()
        compose.onNodeWithText("识别链接").assertIsNotEnabled()
        field.performTextReplacement("ssh -p 2200 fixture@example.invalid")
        compose.runOnIdle { assertNull(fixture.address) }
        choose("识别链接")
        compose.runOnIdle {
            assertEquals("fixture@example.invalid:2200", fixture.address)
            assertNull(fixture.scanner.request)
            assertEquals(0, fixture.launches)
        }
        compose.onNodeWithText("电脑登录密码").assertExists()
    }

    @Test fun pairingMisplacedInAddressClearsOldTargetAndNeverTransfersOldPassword() {
        val fixture = choices()
        val key = ByteArray(32) { it.toByte() }.encoded()
        val secret = ByteArray(16) { (it + 12).toByte() }.encoded()
        val link = "dshgo://pair?v=1&n=Lab&k=$key&s=$secret&a=192.168.1.9%3A8245"
        choose("输入电脑地址")
        val target = compose.onNodeWithText("电脑地址")
        target.performTextReplacement("test@example.invalid")
        val password = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password) and hasSetTextAction())
        password.performScrollTo().performTextReplacement("fixture-only")
        target.performScrollTo().performTextReplacement(link)
        for (field in listOf(target, password)) {
            assertTrue(field.fetchSemanticsNode().config[SemanticsProperties.EditableText].isEmpty())
        }
        compose.onNodeWithText(secret, substring = true).assertDoesNotExist()
        compose.onNodeWithText("检查连接").assertIsNotEnabled()
        choose("去粘贴连接信息")
        compose.onNodeWithText("识别链接").assertIsNotEnabled()
        compose.onNodeWithText("SSH 地址或电脑配对链接").performTextReplacement(link)
        compose.runOnIdle { assertEquals(0, fixture.desktopReviews) }
        choose("识别链接")
        compose.runOnIdle {
            assertEquals(1, fixture.desktopReviews)
            assertEquals(0, fixture.launches)
            assertNull(fixture.scanner.request)
            assertNull(fixture.address)
        }
    }

    @Test fun wrongUserKeepsComputerButDiscardsLoginAndNeverConnects() {
        val observed = ConcurrentLinkedQueue<RemoteHostConfig>()
        val form = checkForm(ComputerHandshake { target, _ -> observed.add(target) })
        val address = compose.onNodeWithText("电脑地址")
        val user = compose.onNodeWithText("电脑用户名")
        val password = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password) and hasSetTextAction())
        address.performTextReplacement("fixture.invalid:2200")
        for (input in listOf("名字", "test name", "domain\\name", "u".repeat(65))) {
            user.performScrollTo().performTextReplacement("fixture")
            password.performScrollTo().performTextReplacement("fixture-only")
            user.performScrollTo().performTextReplacement(input)
            compose.onNodeWithText("请填电脑的短用户名", substring = true).performScrollTo().assertIsDisplayed()
            assertEquals("fixture.invalid:2200", address.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            for (field in listOf(user, password)) {
                assertTrue(field.fetchSemanticsNode().config[SemanticsProperties.EditableText].isEmpty())
            }
            assertTrue(observed.isEmpty() && form.submitted.isEmpty())
        }
        user.performScrollTo().performTextReplacement("short-name")
        compose.onNodeWithText("请填电脑的短用户名", substring = true).assertDoesNotExist()
        user.performTextReplacement("dshgo://pair?v=1&secret=fixture-only")
        for (field in listOf(address,user,password)) {
            assertTrue(field.fetchSemanticsNode().config[SemanticsProperties.EditableText].isEmpty())
        }
        compose.onNodeWithText("fixture-only", substring = true).assertDoesNotExist()
        assertTrue(observed.isEmpty() && form.submitted.isEmpty())
    }

    @Test fun rejectedPasteCancelAndSwitchInvalidateOldRequestsAndEraseDraft() {
        val fixture = choices()
        choose("粘贴连接信息")
        fun input() = compose.onNodeWithText("SSH 地址或电脑配对链接")
        for (text in listOf("https://site.invalid/login?token=fixture-only", "ssh user@host && date")) {
            input().performTextReplacement(text)
            choose("识别链接")
            compose.onNodeWithText("识别链接").assertIsNotEnabled()
            assertTrue(input().fetchSemanticsNode().config[SemanticsProperties.EditableText].isEmpty())
            compose.onNodeWithText("fixture-only", substring = true).assertDoesNotExist()
        }
        input().performTextReplacement("fixture@earlier.example")
        choose("改用扫码")
        choose("二维码在哪？")
        choose("返回扫码")
        choose("粘贴配对链接")
        compose.onNodeWithText("识别链接").assertIsNotEnabled()
        input().performTextReplacement("fixture@old.example")
        val stale = checkNotNull(compose.onNodeWithText("识别链接")
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        choose("取消")
        choose("粘贴连接信息")
        compose.onNodeWithText("识别链接").assertIsNotEnabled()
        input().performTextReplacement("fixture@new.example")
        compose.runOnIdle { stale.invoke() }
        compose.runOnIdle {
            assertNull(fixture.address)
            assertNotNull(fixture.scanner.request)
            fixture.scanner = ComputerScanSession()
        }
        compose.waitForIdle()
        input().assertDoesNotExist()
        choose("粘贴连接信息")
        compose.onNodeWithText("识别链接").assertIsNotEnabled()
        compose.runOnIdle { fixture.enabled = false }
        compose.waitForIdle()
        input().assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, fixture.launches)
            assertNull(fixture.address)
            assertNull(fixture.scanner.request)
        }
    }

    @Test fun scanFirstWithPreparationBeforeAdvancedSetupOnANarrowScreen() {
        val fixture = choices()
        val scan = compose.onNodeWithText("扫码连接电脑")
        val guide = compose.onNodeWithText("电脑怎么准备？")
        val address = compose.onNodeWithText("输入电脑地址")
        scan.assertIsDisplayed().assertHasClickAction()
        guide.assertExists()
        assertTrue(scan.fetchSemanticsNode().positionInRoot.y < guide.fetchSemanticsNode().positionInRoot.y)
        assertTrue(guide.fetchSemanticsNode().positionInRoot.y < address.fetchSemanticsNode().positionInRoot.y)
        val paste = compose.onNodeWithText("粘贴连接信息")
        assertTrue(guide.fetchSemanticsNode().positionInRoot.y < paste.fetchSemanticsNode().positionInRoot.y)
        compose.runOnIdle { fixture.promoteGuide = false }
        scan.assertIsDisplayed()
        guide.assertIsNotDisplayed()
        assertTrue(address.fetchSemanticsNode().positionInRoot.y < guide.fetchSemanticsNode().positionInRoot.y)
        compose.runOnIdle {
            assertNull(fixture.scanner.request)
            assertEquals(0, fixture.launches)
        }
    }

    @Test fun acrossNetworksFromFirstVisitCanPasteWithoutScanningOrTransmitting() {
        val fixture = choices()
        choose("电脑怎么准备？")
        choose("不在同一网络")
        compose.onNodeWithText("电脑终端和助手").assertExists()
        compose.onNodeWithText("DSH Remote 对话").assertExists()
        compose.onNodeWithText("去填写地址").assertDoesNotExist()
        compose.onNodeWithText("从图片识别").assertDoesNotExist()
        choose("粘贴配对链接")
        val input = compose.onNodeWithText("SSH 地址或电脑配对链接")
        input.performScrollTo().assertIsDisplayed()
        assertTrue(input.fetchSemanticsNode().config[SemanticsProperties.EditableText].isEmpty())
        compose.onNodeWithText("从图片识别").assertExists()
        compose.onNodeWithText("打开相机扫码").assertDoesNotExist()
        compose.onNodeWithText("二维码在哪？").assertDoesNotExist()
        compose.onNodeWithText("改用扫码").assertHasClickAction()
        compose.runOnIdle {
            assertEquals(0, fixture.launches)
            assertNull(fixture.address)
        }
    }

    @Test fun acrossNetworksChatUsesScannerOnlyAfterExplicitTap() {
        val fixture = choices()
        choose("电脑怎么准备？")
        choose("不在同一网络")
        compose.onNodeWithText("DSH Remote 对话").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("从图片识别").assertDoesNotExist()
        choose("扫描配对码")
        compose.onNodeWithText("从图片识别").assertExists()
        choose("二维码在哪？")
        choose("不在同一网络")
        val oldPaste = checkNotNull(compose.onNodeWithText("粘贴配对链接")
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        choose("返回扫码")
        choose("二维码在哪？")
        compose.runOnIdle { oldPaste.invoke() }
        compose.onNodeWithText("SSH 地址或电脑配对链接").assertDoesNotExist()
        choose("不在同一网络")
        choose("粘贴配对链接")
        compose.onNodeWithText("SSH 地址或电脑配对链接").assertExists()
        compose.onNodeWithText("从图片识别").assertExists()
        compose.onNodeWithText("打开相机扫码").assertDoesNotExist()
        compose.onNodeWithText("二维码在哪？").assertDoesNotExist()
        compose.onNodeWithText("改用扫码").assertHasClickAction()
        compose.runOnIdle {
            assertEquals(0, fixture.launches)
            assertNull(fixture.address)
        }
    }

    @Test fun timedOutProbeOpensBothNetworkOptionsAndNeverSubmitsDraft() {
        val seen = AtomicInteger()
        val form = checkForm(ComputerHandshake { _, _ ->
            seen.incrementAndGet()
            throw java.net.SocketTimeoutException("synthetic-timeout")
        }, compact = true)
        compose.onNodeWithText("电脑地址").performTextReplacement("fixture@192.0.2.10")
        choose("检查连接")
        waitForCheck(ComputerCheckResult.TIMEOUT)
        choose("跨网络怎么连？")
        compose.onNodeWithText("电脑终端和助手").assertExists()
        // 不能断定超时一定是跨网，用户也能回到同一局域网的准备步骤。
        choose("SSH 直连")
        choose("Linux")
        compose.onNodeWithText("电脑终端和助手").assertDoesNotExist()
        choose("去填写地址")
        assertEquals("fixture@192.0.2.10", compose.onNodeWithText("电脑地址")
            .fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertEquals(1, seen.get())
        assertTrue(form.submitted.isEmpty())
    }

    @Test fun switchingFromAddressHelpToLinkNeverCopiesLoginOrReturnsOldDraft() {
        val fixture = choices()
        choose("输入电脑地址")
        val secret = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password) and hasSetTextAction()
        compose.onNodeWithText("电脑地址").performTextReplacement("fixture@example.invalid")
        compose.onNode(secret).performScrollTo().performTextReplacement("fixture-login-only")
        choose("地址和用户名在哪？")
        choose("不在同一网络")
        val oldPaste = checkNotNull(compose.onNodeWithText("粘贴配对链接")
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        choose("SSH 直连")
        choose("Linux")
        compose.runOnIdle { oldPaste.invoke() }
        compose.onNodeWithText("SSH 地址或电脑配对链接").assertDoesNotExist()
        choose("不在同一网络")
        compose.runOnIdle { oldPaste.invoke() }
        compose.onNodeWithText("SSH 地址或电脑配对链接").assertDoesNotExist()
        choose("粘贴配对链接")
        val input = compose.onNodeWithText("SSH 地址或电脑配对链接")
        assertTrue(input.fetchSemanticsNode().config[SemanticsProperties.EditableText].isEmpty())
        choose("取消")
        choose("输入电脑地址")
        assertTrue(compose.onNode(secret).fetchSemanticsNode().config[SemanticsProperties.EditableText].isEmpty())
        assertTrue(compose.onNodeWithText("电脑地址")
            .fetchSemanticsNode().config[SemanticsProperties.EditableText].isEmpty())
        compose.runOnIdle { assertEquals(0, fixture.launches) }
    }

    @Test fun desktopDownloadsRequireTheComputerSystemAndItsProcessor() {
        val fixture = choices()
        choose("电脑怎么准备？")
        compose.onNodeWithText("复制电脑端下载链接").assertDoesNotExist()
        compose.onNodeWithText("去填写地址").assertDoesNotExist()
        compose.onNodeWithText("去扫码").assertHasClickAction()
        for (system in ComputerSystem.entries) {
            choose(system.label)
            // 切换系统后，必须重新选处理器，不能沿用手机或上一个系统的架构。
            compose.onNodeWithText("复制电脑端下载链接").assertDoesNotExist()
            for (cpu in system.processors) {
                choose(system.labelFor(cpu))
                val download = ComputerDownload(system, cpu)
                compose.onNodeWithText(download.file).performScrollTo().assertIsDisplayed()
                compose.onNodeWithText(system.launcher, substring = true).assertExists()
                compose.onNodeWithText("有 o 选项时", substring = true).assertExists()
                compose.onNodeWithText("输入完整路径", substring = true).assertExists()
                compose.onNodeWithText("核对项目、助手和网络", substring = true).assertExists()
                compose.onNodeWithText("Douya-Host 文件夹", substring = true).assertDoesNotExist()
                compose.onNodeWithText("复制电脑端下载链接").assertHasClickAction()
                compose.onNodeWithText("node ", substring = true).assertDoesNotExist()
                compose.onNodeWithText("ipconfig", substring = true).assertDoesNotExist()
                compose.onNodeWithText("从图片识别").assertDoesNotExist()
                choose("查看下载链接")
                val url = download.link(com.tanuki.BuildConfig.VERSION_NAME)
                compose.onNodeWithText(url).performScrollTo().assertIsDisplayed()
                choose("查看下载链接")
            }
        }
        compose.runOnIdle {
            assertNull(fixture.address)
            assertEquals(0, fixture.launches)
        }
        choose("去扫码")
        compose.onNodeWithText("从图片识别").assertExists()
        compose.onNodeWithText("复制电脑端下载链接").assertDoesNotExist()
    }

    @Test fun existingDesktopCanScanWithoutDownloadingOrGuessingAPackage() {
        val fixture = choices()
        choose("电脑怎么准备？")
        compose.onNodeWithText("输入 p 并回车", substring = true).assertExists()
        compose.onNodeWithText("复制电脑端下载链接").assertDoesNotExist()
        choose("去扫码")
        compose.onNodeWithText("从图片识别").assertExists()
        compose.runOnIdle {
            assertNull(fixture.address)
            assertEquals(0, fixture.launches)
        }
    }

    @Test fun preparingComputerCanShowQrInstructionsBeforeOpeningScanner() {
        val fixture = choices()
        choose("电脑怎么准备？")
        choose("SSH 直连")
        val target = "https://github.com/leezzou/tanuki/releases/download/v${com.tanuki.BuildConfig.VERSION_NAME}/douya-ssh.mjs"
        for (platform in listOf("Mac", "Windows", "Linux")) {
            choose(platform)
            compose.onNodeWithText("去填写地址").assertExists()
            compose.onNodeWithText(target).assertDoesNotExist()
            choose("用电脑生成二维码")
            compose.onNodeWithText(target).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("复制下载链接").assertHasClickAction()
            compose.onNodeWithText("node douya-ssh.mjs").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("从图片识别").assertDoesNotExist()
            choose("收起二维码说明")
            compose.onNodeWithText(target).assertDoesNotExist()
        }
        choose("用电脑生成二维码")
        choose("去扫码")
        compose.onNodeWithText("从图片识别").assertExists()
        compose.onNodeWithText(target).assertDoesNotExist()
        compose.runOnIdle {
            assertNull(fixture.address)
            assertEquals(0, fixture.launches)
        }
    }

    @Test fun preparationShowsOnePlatformAndEntersAddressWithoutScanning() {
        val fixture = choices()
        choose("电脑怎么准备？")
        compose.onNodeWithText("从图片识别").assertDoesNotExist()
        compose.onNodeWithText("电脑地址").assertDoesNotExist()
        choose("SSH 直连")
        choose("Mac")
        compose.onNodeWithText("远程登录", substring = true).assertExists()
        compose.onNodeWithText("ipconfig", substring = true).assertDoesNotExist()
        compose.onNodeWithText("ssh mei@", substring = true).assertDoesNotExist()
        choose("怎么分开填写？")
        compose.onNodeWithText("ssh mei@192.168.1.20", substring = true).performScrollTo().assertIsDisplayed()
        choose("Windows")
        compose.onNodeWithText("远程登录", substring = true).assertDoesNotExist()
        compose.onNodeWithText("ssh mei@", substring = true).assertDoesNotExist()
        compose.onNodeWithText("ipconfig", substring = true).assertExists()
        compose.onNodeWithText("echo %USERNAME%", substring = true).assertExists()
        compose.onNodeWithText("要使用 Windows 原生助手，请选「豆芽电脑端」", substring = true).assertExists()
        compose.onNodeWithText("WSL", substring = true).assertDoesNotExist()
        compose.onNodeWithText("OpenSSH SSH Server", substring = true).assertExists()
        choose("Windows 登录提示")
        compose.onNodeWithText("开机 PIN", substring = true).performScrollTo().assertIsDisplayed()
        choose("Linux")
        compose.onNodeWithText("hostname -I", substring = true).assertExists()
        compose.onNodeWithText("sudo apt install openssh-server", substring = true).assertExists()
        compose.onNodeWithText("sudo systemctl start ssh", substring = true).assertExists()
        compose.onNodeWithText("systemctl status ssh", substring = true).assertDoesNotExist()
        choose("怎么检查 SSH？")
        compose.onNodeWithText("systemctl status ssh", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("ipconfig", substring = true).assertDoesNotExist()
        choose("去填写地址")
        compose.onNodeWithText("电脑地址").assertExists()
        compose.runOnIdle {
            assertNull(fixture.scanner.request)
            assertEquals("", fixture.address)
            assertEquals(0, fixture.launches)
        }
    }

    @Test fun addressHelpKeepsDraftButNewScanDoesNotReuseCredentials() {
        val fixture = choices()
        choose("输入电脑地址")
        compose.onNodeWithText("电脑地址").performTextReplacement("fixture@example.invalid")
        val secret = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password) and hasSetTextAction()
        compose.onNode(secret).performScrollTo().performTextReplacement("test-only")
        choose("地址和用户名在哪？")
        compose.onNode(secret).assertDoesNotExist()
        choose("Mac")
        choose("用电脑生成二维码")
        compose.onNode(secret).assertDoesNotExist()
        choose("去填写地址")
        assertEquals("fixture@example.invalid", compose.onNodeWithText("电脑地址")
            .fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertTrue(compose.onNode(secret).fetchSemanticsNode().config[SemanticsProperties.EditableText].isNotEmpty())
        choose("地址和用户名在哪？")
        choose("豆芽电脑端")
        choose("Mac")
        choose("Apple 芯片")
        compose.onNodeWithText("复制电脑端下载链接").assertHasClickAction()
        choose("去扫码")
        compose.onNodeWithText("从图片识别").assertExists()
        compose.onNode(secret).assertDoesNotExist()
        choose("直接输入电脑地址")
        assertTrue(compose.onNodeWithText("电脑地址")
            .fetchSemanticsNode().config[SemanticsProperties.EditableText].isEmpty())
        assertTrue(compose.onNode(secret).fetchSemanticsNode().config[SemanticsProperties.EditableText].isEmpty())
        compose.runOnIdle { assertEquals(0, fixture.launches) }
    }

    @Test fun scanHelpReturnsToSameScannerAndOnlyPrefillsPastedAddress() {
        val fixture = choices()
        choose("扫码连接电脑")
        compose.onNodeWithText("从图片识别").assertExists()
        val visit = compose.runOnIdle { fixture.scanner.request }
        choose("二维码在哪？")
        compose.onNodeWithText("从图片识别").assertDoesNotExist()
        choose("SSH 直连")
        choose("Linux")
        compose.onNodeWithText("复制下载链接").assertHasClickAction()
        compose.onNodeWithText("node douya-ssh.mjs").performScrollTo().assertIsDisplayed()
        choose("豆芽电脑端")
        compose.onNodeWithText("node douya-ssh.mjs").assertDoesNotExist()
        choose("Linux")
        choose("ARM64")
        compose.onNodeWithText("复制电脑端下载链接").assertHasClickAction()
        compose.onNodeWithText("旧码随即失效", substring = true).assertExists()
        compose.onNodeWithText("DSH Go 电脑版").assertDoesNotExist()
        compose.onNodeWithText("核对电脑上的身份指纹", substring = true).assertExists()
        choose("返回扫码")
        compose.runOnIdle { assertSame(visit, fixture.scanner.request) }
        choose("粘贴配对链接")
        compose.onNodeWithText("SSH 地址或电脑配对链接").performTextReplacement("ssh -p 2200 fixture@example.invalid")
        choose("识别链接")
        compose.runOnIdle {
            assertEquals("fixture@example.invalid:2200", fixture.address)
            assertNull(fixture.scanner.request)
            assertEquals(0, fixture.launches)
        }
    }

    @Test fun staleScannerDismissCannotCloseNewComputerVisit() {
        val fixture = choices()
        choose("扫码连接电脑")
        val previous = compose.runOnIdle { checkNotNull(fixture.scanner.request) }
        choose("二维码在哪？")
        choose("SSH 直连")
        choose("Mac")
        compose.onNodeWithText("远程登录", substring = true).assertExists()
        compose.runOnIdle { fixture.enabled = false }
        compose.waitForIdle()
        compose.onNodeWithText("远程登录", substring = true).assertDoesNotExist()
        compose.runOnIdle { assertNull(fixture.scanner.request); fixture.enabled = true }
        choose("扫码连接电脑")
        compose.runOnIdle {
            fixture.scanner.close(previous)
            assertNotNull(fixture.scanner.request)
        }
        compose.onNodeWithText("从图片识别").assertExists()
        choose("取消")
        compose.runOnIdle {
            assertNull(fixture.scanner.request)
            assertNull(fixture.address)
            assertEquals(0, fixture.launches)
        }
    }

    @Test fun visitNeedsVerifiedResultAndDoesNotShareCredentials() {
        var verified = 0
        var result = Activity.RESULT_CANCELED
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I,O> onLaunch(requestCode: Int, contract: ActivityResultContract<I,O>,
                    input: I, options: ActivityOptionsCompat?) {
                    val intent = input as Intent
                    assertEquals(com.tanuki.relay.RelayActivity::class.java.name, intent.component?.className)
                    assertNull(intent.data)
                    assertEquals(1, intent.extras?.size())
                    assertEquals("desktop:fixture", intent.getStringExtra("pairedComputer"))
                    dispatchResult(requestCode, result, null)
                }
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                val visit = com.tanuki.relay.rememberComputerVisit { verified++ }
                Button(onClick = { visit("desktop:fixture") }) { Text("打开合成电脑") }
            }
        }
        compose.onNodeWithText("打开合成电脑").performClick()
        compose.runOnIdle { assertEquals(0, verified); result = Activity.RESULT_OK }
        compose.onNodeWithText("打开合成电脑").performClick()
        compose.runOnIdle { assertEquals(1, verified) }
    }

    @Test fun addressCardExplainsFingerprintBeforeManualCommands() {
        compose.setContent {
            TanukiDesignTheme {
                Column { HostKeyHelp(addressCard = true) }
            }
        }
        compose.onNodeWithText("请在电脑二维码下方找到 SHA256，逐字核对上面的完整指纹。").assertIsDisplayed()
        compose.onNodeWithText(HOST_KEY_COMMAND).assertDoesNotExist()
        compose.onNodeWithText("电脑没有显示指纹？").performClick()
        compose.onNodeWithText(HOST_KEY_COMMAND).assertIsDisplayed()
        compose.onNodeWithText("查看 Windows 命令").performClick()
        compose.onNodeWithText("Get-ChildItem", substring = true).assertIsDisplayed()
    }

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
        val observed = ConcurrentLinkedQueue<RemoteHostConfig>()
        val probe = ComputerHandshake { target, _ -> observed.add(target) }
        try {
            compose.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    TanukiDesignTheme {
                        ComputerDialog("fixture@example.invalid",RemoteHostUiState().render(),c,{},{}, handshake = probe)
                    }
                }
            }
            click("私钥")
            compose.onNodeWithText("连接").assertIsNotEnabled()
            choose(false,fixture("fixture-a"))
            val pass = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password) and hasSetTextAction())
            pass.performScrollTo().performTextReplacement("fixture-pass")
            click("检查连接")
            waitForCheck(ComputerCheckResult.RESPONDED)
            assertEquals(RemoteHostConfig(host = "example.invalid", sshOnly = true), observed.single())
            assertTrue(attempts.isEmpty())
            choose(true,null)
            click("连接")
            assertEquals(fixture("fixture-a"),attempts.single().privateKey)
            assertEquals("fixture-pass",attempts.single().passphrase)
            choose(true,"x".repeat(RemoteHostConfig.MAX_PRIVATE_KEY_BYTES + 1))
            compose.onNodeWithText("未能读取私钥",substring = true).assertIsDisplayed()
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

    @Test fun changedKeyNeedsExplicitReviewAndThenFreshTrust() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        val storage = RemoteHostStorage(Memory(), Memory(), AesGcmSecretVault(key, Memory()))
        val old = HostKeyFingerprint.of(byteArrayOf(1))
        val current = HostKeyFingerprint.of(byteArrayOf(2))
        val other = HostKeyFingerprint.of(byteArrayOf(3))
        storage.trustFingerprint("b.example", 2222, old)
        storage.trustFingerprint("b.example", 22, other)
        storage.trustFingerprint("a.example", 2222, other)
        val opens = AtomicInteger()
        val probes = AtomicInteger()
        val transport = object : SshTransport {
            override suspend fun probeHostKey(config: RemoteHostConfig): HostKeyProbe {
                probes.incrementAndGet()
                return HostKeyProbe(current)
            }
            override suspend fun open(config: RemoteHostConfig, expectedFingerprint: String): SshTunnel {
                opens.incrementAndGet()
                check(expectedFingerprint == old)
                throw RemoteHostKeyChangedException(current)
            }
        }
        val controller = RemoteHostController(storage, transport, scope, RemoteHostMachine())
        val c = TanukiUiCallbacks(
            command = {}, install = {}, checkUpdates = {}, importFiles = {},
            measureStorage = {}, showNotices = {}, updateWebView = {}, webViewSettings = {},
            appSettings = {}, notifications = {}, connectRemoteHost = controller::connect,
            confirmRemoteAttempt = controller::confirmAttempt, cancelRemoteAttempt = controller::cancelAttempt,
            forgetChangedHostKey = controller::forgetChangedHostKey
        )
        fun click(label: String) {
            compose.onNodeWithText(label).performScrollTo().assertIsEnabled().performClick()
        }
        try {
            compose.setContent {
                val state by controller.ui.collectAsState()
                TanukiDesignTheme {
                    ComputerDialog("fixture@b.example:2222", state.render(), c, {}, { error("不能自动切换") })
                }
            }
            compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password) and hasSetTextAction())
                .performScrollTo().performTextReplacement("synthetic")
            click("连接")
            compose.waitUntil(5_000) { controller.ui.value.failure?.changedKey != null }
            compose.onNodeWithText("重新连接").assertDoesNotExist()
            click("核对电脑身份")
            compose.onNodeWithText("b.example:2222").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(old).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(current).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("仅忘记旧指纹").assertIsNotEnabled()
            compose.onNode(isToggleable()).performScrollTo().assertIsOff().performClick()
            click("暂不处理")
            assertEquals(old, storage.knownFingerprint("b.example", 2222))
            click("核对电脑身份")
            compose.onNodeWithText("仅忘记旧指纹").assertIsNotEnabled()
            compose.onNode(isToggleable()).performScrollTo().assertIsOff().performClick()
            click("仅忘记旧指纹")
            compose.waitUntil(5_000) { !controller.ui.value.busy && controller.ui.value.failure == null }
            assertNull(storage.knownFingerprint("b.example", 2222))
            assertEquals(other, storage.knownFingerprint("b.example", 22))
            assertEquals(other, storage.knownFingerprint("a.example", 2222))
            assertEquals(1, opens.get())
            assertEquals(0, probes.get())
            click("连接")
            compose.waitUntil(5_000) { controller.ui.value.pendingFingerprint == current }
            compose.onNodeWithText("信任并连接").assertIsNotEnabled()
            assertEquals(1, opens.get())
            assertEquals(1, probes.get())
            assertNull(storage.knownFingerprint("b.example", 2222))
        } finally {
            controller.close()
            scope.cancel()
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
            compose.onNodeWithText("电脑地址").performTextReplacement("127.0.0.1:$port")
            click("检查连接")
            waitForCheck(ComputerCheckResult.RESPONDED)
            compose.onNodeWithText("确认电脑身份").assertDoesNotExist()
            assertNull(storage.load())
            assertNull(storage.knownFingerprint("127.0.0.1", port))
            assertNull(controller.ui.value.attemptConfig)
            compose.onNodeWithText("电脑地址").performScrollTo().performTextReplacement("ssh -p $port fixture@127.0.0.1")
            compose.onNodeWithText(ComputerCheckResult.RESPONDED.message).assertDoesNotExist()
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
            compose.onNodeWithText("SSH 用户认证失败", useUnmergedTree = true).assertIsDisplayed()
            compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password) and hasSetTextAction())
                .assertIsDisplayed()
            // 不改输入重试时，第二次请求值相等但身份不同，仍应能进入确认卡，不能卡在禁用按钮。
            click("重新连接")
            pending()
            check(!controller.confirmAttempt(previous) && !controller.cancelAttempt(previous))
            pending()
            compose.onNode(hasText("取消") and hasAnyAncestor(hasScrollAction())).performScrollTo().performClick()
            waitFor { !it.busy && it.pendingFingerprint == null && it.attemptConfig == null }
            assertEquals(0, returns.get())
            // 原样返回即可单独检查，不能把上次登录草稿交给检查或自动信任主机。
            compose.onNodeWithText("检查连接").assertIsEnabled()
            compose.onNodeWithText("已取消连接").performScrollTo().assertIsDisplayed()
            click("检查连接")
            waitForCheck(ComputerCheckResult.RESPONDED)
            compose.onNodeWithText("已取消连接").assertDoesNotExist()
            assertNull(controller.ui.value.attemptConfig)
            assertNull(storage.load())
            assertNull(storage.knownFingerprint("127.0.0.1", port))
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
