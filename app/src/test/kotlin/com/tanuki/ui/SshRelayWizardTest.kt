package com.tanuki.ui

import com.tanuki.runtime.*
import org.junit.Assert.*
import org.junit.Test

/** 只测试内存中的向导和画面归属。模拟链接不对应实际电脑或中继服务。 */
class SshRelayWizardTest {
    private val first = RemoteRelayPairing("relay.example.test", 8443, "ICEiIyQlJicoKSorLC0uLw",
        "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8", "303132333435363738393a3b3c3d3e3f")
    private val other = first.copy(hostId = "303132333435363738393a3b3c3d3e30")

    @Test fun onlyDedicatedSshEntryGetsTheShortForm() {
        val entry = WizardSession.sshRelay()
        val wizard = entry.machine
        fun title() = entry.relayTitle(wizard.state.value)
        assertNotNull(title())
        assertTrue(wizard.back())
        assertNull(title())
        assertTrue(wizard.next())
        assertNotNull(title())
        wizard.updateDraft { it.copy(sshOnly = false, managed = false) }
        assertNull(title())
        wizard.updateDraft { it.copy(managed = true) }
        assertNull(title())
        val advanced = WizardSession(RemoteHostWizard.newSshRelay(first.toUri()))
        assertNull(advanced.relayTitle(advanced.machine.state.value))
    }

    @Test fun aDifferentClipboardLinkNeedsAnExplicitCurrentChoice() {
        for (replace in listOf(false, true)) {
            val entry = WizardSession.sshRelay(first.toUri())
            val wizard = entry.machine
            wizard.updateDraft { it.copy(user = "owner", auth = RemoteAuthType.PASSWORD, password = "synthetic") }
            val initial = wizard.state.value
            assertFalse(wizard.applyClipboardPairing(other.toUri(), initial.clipboardVisit))
            val choice = wizard.state.value
            assertFalse(entry.chooseLink(initial, replace))
            assertFalse(entry.advance(choice))
            assertEquals(RemoteWizardStep.HOST_ACCOUNT, wizard.state.value.step)
            assertTrue(entry.chooseLink(choice, replace))
            assertFalse(entry.chooseLink(choice, !replace))
            val resolved = wizard.state.value
            assertEquals(if (replace) other else first, resolved.pairingPreview?.pairing)
            assertEquals(replace, resolved.draft.password.isEmpty())
            assertTrue(resolved.pendingClipboardLink.isEmpty())
            assertTrue(entry.advance(resolved))
            assertFalse(wizard.state.value.pairingAcknowledged)
        }
    }

    @Test fun replacingALinkAfterFailureAlsoDiscardsThePreviousAttemptReceipt() {
        val entry = WizardSession.sshRelay(first.toUri())
        val wizard = entry.machine
        fun advance() = assertTrue(entry.advance(wizard.state.value))
        wizard.updateDraft { it.copy(user = "owner", auth = RemoteAuthType.PASSWORD) }
        advance()
        advance()
        wizard.updateDraft { it.copy(password = "synthetic") }
        advance()
        val old = checkNotNull(wizard.buildConfig())
        assertTrue(entry.attempt.submit(old, false, null) { entry.receipt = 24L; true })
        wizard.onFailure(RemoteConnectionErrors.from(RelayErrors.fromCode("expired"), RemoteConnectionStage.TCP))
        repeat(3) { assertTrue(wizard.back()) }
        assertTrue(entry.attempt.accepts(old))
        assertTrue(entry.replaceLink(wizard.state.value))
        assertFalse(entry.attempt.accepts(old))
        assertNull(entry.receipt)
        assertTrue(wizard.state.value.draft.password.isEmpty())
        assertFalse(wizard.state.value.pairingAcknowledged)
    }

    @Test fun doubleTapNeverConfirmsTheComputerAndAnOldConfirmationCannotApproveTheReplacement() {
        val entry = WizardSession.sshRelay(first.toUri())
        val wizard = entry.machine
        fun current() = wizard.state.value
        assertFalse(entry.advance(current()))
        assertNotNull(current().fieldErrors[RemoteWizardField.USER])
        wizard.updateDraft { it.copy(user = "fixture", auth = RemoteAuthType.PASSWORD) }
        val before = current()
        assertTrue(entry.advance(before))
        val confirm = current()
        assertFalse(entry.advance(before))
        assertSame(confirm, current())
        assertFalse(current().pairingAcknowledged)
        assertTrue(entry.advance(confirm))
        wizard.updateDraft { it.copy(password = "synthetic") }
        assertTrue(wizard.back())
        assertTrue(wizard.back())
        assertFalse(entry.replaceLink(before))
        assertTrue(entry.replaceLink(current()))
        assertTrue(current().draft.password.isEmpty())
        assertNull(current().pairingPreview)
        assertFalse(entry.advance(current()))
        assertNotNull(current().fieldErrors[RemoteWizardField.RELAY_LINK])
        wizard.updateRelayLink(other.toUri())
        assertTrue(entry.advance(current()))
        assertFalse(entry.advance(confirm))
        assertFalse(current().pairingAcknowledged)
        assertEquals(other, current().pairingPreview?.pairing)
        assertTrue(entry.advance(current()))
        assertEquals(RemoteWizardStep.AUTHENTICATION, current().step)
        assertFalse(entry.advance(current()))
        assertFalse(current().tested)
        assertFalse(current().hostKeyAcknowledged)
    }
}
