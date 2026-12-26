package com.tanuki.ui

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import com.tanuki.runtime.*
import com.tanuki.ui.design.TanukiDesignTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** 实际配对向导配合内存回执。无网络、相机、剪贴板、私钥或持久化操作。 */
class SshRelayWizardDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val computer = RemoteRelayPairing("relay.example.test", 8443, "ICEiIyQlJicoKSorLC0uLw",
        "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8", "303132333435363738393a3b3c3d3e3f",
        RelayTlsPin.fingerprint("synthetic-relay-cert".toByteArray()))
    private var attempts = 0
    private var trusted = 0
    private val fingerprint = "SHA256:syntheticComputer"

    private fun show(session: WizardSession, expired: Boolean = false) {
        var model by mutableStateOf(TanukiUiModel(
            snapshot = Snapshot(), versions = emptyList(), recentLogs = emptyList(), storageUsage = "",
            deviceInfo = "", backgroundResult = null, versionName = "fixture", freeBytes = 0))
        val callbacks = TanukiUiCallbacks(
            command = { error("不执行命令") }, install = {}, checkUpdates = {}, importFiles = {},
            measureStorage = {}, showNotices = {}, updateWebView = {}, webViewSettings = {},
            appSettings = {}, notifications = {}, connectRemoteHost = { _, _ -> error("不连接电脑") },
            saveRemoteProfile = { _, _, _, _ -> error("不保存合成连接") },
            testRemoteHost = { config, profile ->
                check(profile == null && config.sshOnly && !config.managed && config.relay == computer)
                attempts++
                model = if (expired) model.copy(
                    remoteAttemptReceipt = 7L, remoteAttemptConfig = config,
                    remoteFailure = RemoteConnectionErrors.from(RelayErrors.fromCode("expired"), RemoteConnectionStage.TCP)
                ) else model.copy(remoteAttemptReceipt = 7L, remoteCancellableId = 7L,
                    remotePendingFingerprint = fingerprint, remoteAttemptConfig = config)
                7L
            },
            confirmRemoteAttempt = { id ->
                check(id == 7L)
                trusted++
                model = model.copy(remoteAttemptSucceeded = true, remotePendingFingerprint = null,
                    remoteCancellableId = null)
                true
            })
        compose.setContent {
            TanukiDesignTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                    RemoteWizardDialog(model, callbacks, session, onDismiss = { error("不应离开向导") })
                }
            }
        }
    }

    private fun text(label: String) = compose.onNodeWithText(label)
    private fun action(label: String) = text(label).assertIsDisplayed().performClick()
    private fun field(label: String, value: String) =
        text(label).performScrollTo().performTextReplacement(value)

    @Test fun scannedLinkStartsAtUserAndHasSeparatePairingAndFingerprintApprovals() {
        val session = WizardSession.sshRelay(computer.toUri())
        show(session)
        text("通过中继连接电脑").assertIsDisplayed()
        compose.onNodeWithText("第 2/7 步", substring = true).assertDoesNotExist()
        text("电脑用户名").assertIsDisplayed()
        text("SSH 端口").assertDoesNotExist()
        text("配对链接").assertDoesNotExist()
        text("6 位配对码（可选校对）").assertDoesNotExist()
        val code = RemotePairingCode.of(computer)
        text(code).assertDoesNotExist()
        action("核对电脑")
        text("请输入电脑的登录用户名").assertIsDisplayed()
        text("电脑用户名").performClick().performTextReplacement("fixture")
        val previous = checkNotNull(text("核对电脑").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        action("核对电脑")
        compose.runOnIdle { previous() }
        text(code).assertIsDisplayed()
        compose.onAllNodesWithText(code, substring = true).assertCountEquals(1)
        text(computer.endpointLabel()).performScrollTo().assertIsDisplayed()
        text("展开完整指纹").performScrollTo().performClick()
        text(computer.certPin).performScrollTo().assertIsDisplayed()
        text("SSH 密码").assertDoesNotExist()
        compose.runOnIdle { assertFalse(session.machine.state.value.pairingAcknowledged) }
        action("一致，继续登录")
        text("密码").performScrollTo().performClick()
        field("SSH 密码", "synthetic")
        compose.runOnIdle { assertEquals(0, attempts) }
        action("验证登录")
        text(fingerprint).performScrollTo().assertIsDisplayed()
        text("核对无误，继续测试").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(1, attempts); assertEquals(0, trusted) }
        compose.onNode(isToggleable()).performScrollTo().performClick()
        action("核对无误，继续测试")
        text("保存并连接").assertExists()
        compose.runOnIdle { assertEquals(1, trusted) }
    }

    @Test fun manualLinkCanBeReplacedAndInvalidAdvancedOptionsRemainEditable() {
        val session = WizardSession.sshRelay()
        show(session)
        text("电脑用户名").assertIsDisplayed()
        action("核对电脑")
        compose.runOnIdle { assertTrue(RemoteWizardField.RELAY_LINK in session.machine.state.value.fieldErrors) }
        field("配对链接", computer.toUri())
        field("电脑用户名", "fixture")
        text("高级设置").performScrollTo().performClick()
        field("SSH 端口", "0")
        text("收起高级设置").performScrollTo().performClick()
        action("核对电脑")
        text("SSH 端口").performScrollTo().assertIsDisplayed()
        field("SSH 端口", "2222")
        action("核对电脑")
        text("fixture · SSH 端口 2222").performScrollTo().assertIsDisplayed()
        val target = text("fixture@127.0.0.1:2222（经中继转发）")
        target.assertDoesNotExist()
        text("SSH 转发详情").performScrollTo().performClick()
        target.performScrollTo().assertIsDisplayed()
        action("一致，继续登录")
        text("密码").performScrollTo().performClick()
        field("SSH 密码", "synthetic")
        action("上一步")
        action("返回修改")
        action("更换链接")
        text("配对链接").assertIsDisplayed()
        compose.runOnIdle {
            val state = session.machine.state.value
            assertTrue(state.draft.password.isEmpty() && state.draft.relayUri.isEmpty())
            assertFalse(state.pairingAcknowledged || state.hostKeyAcknowledged)
            assertEquals(0, attempts)
        }
    }

    @Test fun pendingLinkCannotChangeTheTargetOrAdvanceBeforeSelection() {
        val session = WizardSession.sshRelay(computer.toUri())
        val other = computer.copy(hostId = "303132333435363738393a3b3c3d3e30")
        val wizard = session.machine
        wizard.updateDraft { it.copy(user = "owner") }
        assertFalse(wizard.applyClipboardPairing(other.toUri(), wizard.state.value.clipboardVisit))
        show(session)
        text("核对电脑").assertIsNotEnabled()
        text("保留当前链接").assertIsDisplayed()
        action("改用新链接")
        action("核对电脑")
        text(RemotePairingCode.of(other)).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, attempts) }
    }

    @Test fun expiredAttemptCanOnlyReturnToAnEmptyLinkAndRequiresFreshConsent() {
        val session = WizardSession.sshRelay(computer.toUri())
        val wizard = session.machine
        wizard.updateDraft { it.copy(user = "owner", auth = RemoteAuthType.PASSWORD) }
        show(session, expired = true)
        action("核对电脑")
        action("一致，继续登录")
        field("SSH 密码", "synthetic")
        action("验证登录")
        action("更换配对链接")
        text("配对链接").assertIsDisplayed()
        text("电脑用户名").assertIsDisplayed()
        compose.runOnIdle {
            val state = wizard.state.value
            assertTrue(state.draft.sshOnly && state.draft.relayUri.isBlank() && state.draft.password.isEmpty())
            assertFalse(state.pairingAcknowledged || state.hostKeyAcknowledged)
            assertNull(session.receipt)
            assertEquals(1, attempts)
        }
    }

    @Test fun serviceChoiceStillOpensExistingDshFields() {
        show(WizardSession.sshRelay(computer.toUri()))
        text("高级设置").performScrollTo().performClick()
        text("已有 DSH").performScrollTo().performClick()
        text("远程连接向导").assertIsDisplayed()
        text("远程 DSH 端口").performScrollTo().assertIsDisplayed()
        text("托管 DSH").performScrollTo().performClick()
        text("使用已安装版本").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, attempts) }
    }
}
