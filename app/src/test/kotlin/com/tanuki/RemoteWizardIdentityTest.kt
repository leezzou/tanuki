package com.tanuki

import com.tanuki.runtime.*
import org.junit.Assert.*
import org.junit.Test

/** 所有内容均为内存合成数据，测试不创建 SSH 连接。 */
class RemoteWizardIdentityTest {
    private val saved = RemoteHostConfig("alpha.example.test", user = "owner",
        auth = RemoteAuthType.PASSWORD, password = "synthetic-a", token = "synthetic-service")
    private val key = "-----BEGIN " + "PRIVATE KEY-----\nfixture-a\n-----END " + "PRIVATE KEY-----"
    private val withKey = saved.copy(auth = RemoteAuthType.PRIVATE_KEY, password = "",
        privateKey = key, passphrase = "synthetic-phrase")
    private val pairing = RemoteRelayPairing("relay.example.test", 8443, "ICEiIyQlJicoKSorLC0uLw",
        "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8", "303132333435363738393a3b3c3d3e3f")
    private val other = pairing.copy(hostId = "303132333435363738393a3b3c3d3e30").toUri()

    private fun cleared(wizard: RemoteHostWizard) {
        val state = wizard.state.value
        val draft = state.draft
        assertTrue(draft.password.isEmpty() && draft.privateKey.isEmpty() && draft.passphrase.isEmpty())
        assertTrue(draft.privateKeyFileName.isEmpty() && draft.token.isEmpty() && !draft.installLatest)
        assertFalse(state.hostKeyAcknowledged || state.tested)
        assertNull(state.hostKeyFingerprint)
        assertNull(wizard.buildConfig())
    }

    @Test fun onlyTheExactSubmittedAttemptOwnsConfirmationOrCancellation() {
        val guard = RemoteWizardAttemptGuard()
        assertTrue(guard.submit(saved, false, null) { true })
        val retry = saved.copy()
        assertTrue(guard.accepts(saved))
        assertFalse(guard.accepts(retry))
        assertTrue(guard.submit(retry, false, null) { true })
        assertFalse(guard.accepts(saved))
        assertTrue(guard.accepts(retry))
    }

    @Test fun editingSavedAccountOrTargetClearsEveryCredentialAndOldApproval() {
        val edits: List<(RemoteHostDraft) -> RemoteHostDraft> = listOf(
            { it.copy(host = "beta.example.test") }, { it.copy(sshPort = "2222") }, { it.copy(user = "another") }
        )
        for (value in listOf(saved,withKey)) for (edit in edits) {
            val wizard = RemoteHostWizard(value, "A", "saved-a")
            wizard.onHostKeyRequired("synthetic")
            wizard.acknowledgeHostKey(true)
            wizard.updateDraft(edit)
            cleared(wizard)
            assertEquals("saved-a",wizard.state.value.editingProfileId)
        }
    }

    @Test fun oldCredentialsDoNotReappearAfterRestoringAddressOrAuthMode() {
        val wizard = RemoteHostWizard(saved)
        wizard.updateDraft { it.copy(host = "beta.example.test") }
        wizard.updateDraft { it.copy(host = saved.host) }
        cleared(wizard)
        wizard.updateDraft { it.copy(password = "synthetic-new") }
        assertTrue(wizard.buildConfig()?.password == "synthetic-new")
        wizard.setAuth(RemoteAuthType.PRIVATE_KEY)
        assertTrue(wizard.state.value.draft.password.isEmpty())
        wizard.setAuth(RemoteAuthType.PASSWORD)
        assertNull(wizard.buildConfig())
    }

    @Test fun latePrivateKeyCannotBeAssignedToAnotherUserOrOverwriteManualInput() {
        val wizard = RemoteHostWizard(withKey)
        assertTrue(wizard.next())
        val first = wizard.beginPrivateKeyRead()
        wizard.updateDraft { it.copy(user = "another") }
        assertFalse(wizard.applyPrivateKeyRead(first,"stale",key))
        cleared(wizard)
        val second = wizard.beginPrivateKeyRead()
        wizard.updateDraft { it.copy(privateKey = key) }
        assertFalse(wizard.applyPrivateKeyRead(second,"stale",key))
        wizard.updateDraft { it.copy(passphrase = "synthetic") }
        val third = wizard.beginPrivateKeyRead()
        assertTrue(wizard.applyPrivateKeyRead(third,"replacement",key.replace("fixture-a","fixture-b")))
        assertTrue(wizard.state.value.draft.passphrase.isEmpty())
    }

    @Test fun editingServiceOnlyKeepsSshButNotPriorServiceToken() {
        val changes: List<(RemoteHostDraft) -> RemoteHostDraft> = listOf(
            { it.copy(remoteDshPort = "3001") }, { it.copy(sshOnly = true) }, { it.copy(managed = true) }
        )
        for (edit in changes) {
            val wizard = RemoteHostWizard(saved)
            wizard.updateDraft(edit)
            val result = checkNotNull(wizard.buildConfig())
            assertTrue(result.password == saved.password && result.token.isEmpty())
            wizard.updateDraft { it.copy(sshOnly=false, managed=false, remoteDshPort="3080") }
            assertTrue(wizard.buildConfig()?.token?.isEmpty() == true)
        }
    }

    @Test fun manualRelayClipboardAndConnectionMethodChangesDoNotReuseSshLogin() {
        val config = saved.copy(relay = pairing)
        val manual = RemoteHostWizard(config)
        manual.updateRelayLink(other)
        cleared(manual)
        val clipboard = RemoteHostWizard(config)
        assertFalse(clipboard.applyClipboardPairing(other,clipboard.state.value.clipboardVisit))
        assertTrue(clipboard.buildConfig()?.password == saved.password)
        assertTrue(clipboard.usePendingClipboardLink())
        cleared(clipboard)
        val auto = RemoteHostWizard(config)
        val visit = auto.state.value.clipboardVisit
        assertTrue(auto.applyClipboardPairing(pairing.toUri(),visit))
        assertTrue(auto.applyClipboardPairing(other,visit))
        cleared(auto)
        val changed = RemoteHostWizard(config)
        changed.selectMethod(RemoteConnectionMethod.DIRECT_SSH)
        cleared(changed)
        assertTrue(changed.state.value.draft.relayUri.isEmpty())
    }

    @Test fun changingOnlyTheNameOrRelayDisplayNamePreservesTheVerifiedTarget() {
        for (source in listOf(saved,withKey,saved.copy(relay = pairing))) {
            val wizard = RemoteHostWizard(source)
            assertEquals(source,wizard.buildConfig())
            wizard.setName("新名称")
            assertEquals(source,wizard.buildConfig())
            if (source.relay != null) {
                wizard.updateDraft { it.copy(host = "我的电脑") }
                assertEquals(source.copy(host = "我的电脑"),wizard.buildConfig())
            }
        }
    }

    @Test fun onlyTheSelectedCredentialIsIncludedInNewRequests() {
        val inconsistent = saved.copy(privateKey=key, passphrase="synthetic")
        val wizard = RemoteHostWizard(inconsistent)
        assertTrue(wizard.state.value.draft.privateKey.isEmpty())
        assertEquals(saved,wizard.buildConfig())
        wizard.updateDraft { it.copy(auth=RemoteAuthType.PRIVATE_KEY,privateKey=key,passphrase="new") }
        assertTrue(wizard.buildConfig()?.password?.isEmpty() == true)
        wizard.updateDraft { it.copy(auth=RemoteAuthType.PASSWORD,password="updated") }
        val updated = checkNotNull(wizard.buildConfig())
        assertTrue(updated.privateKey.isEmpty() && updated.passphrase.isEmpty())
    }
}
