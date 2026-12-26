package com.tanuki.runtime

import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume

/** 手动推进现有五秒隧道检查。传输、主机和凭据均为内存夹具，不打开任何端口。 */
class RemoteRetryTest {
    @OptIn(InternalCoroutinesApi::class)
    private class Clock : CoroutineDispatcher(), Delay {
        private val pending = mutableListOf<CancellableContinuation<Unit>>()
        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
            pending.add(continuation)
        }
        fun tick() {
            val batch = pending.toList()
            pending.clear()
            batch.filter { it.isActive }.forEach { it.resume(Unit) }
        }
    }
    private class Memory : SelectionStore {
        private val values = mutableMapOf<String, String>()
        var changed: () -> Unit = {}
        var failSelection = false
        override fun putSelections(key: String, value: String, other: String, selected: String) {
            values.putAll(mapOf(key to value, other to selected))
            changed()
            if (failSelection) {
                failSelection = false
                error("模拟索引提交失败但内存已改变")
            }
        }
        fun forgetValue(value: String) { values.entries.removeAll { it.value == value } }
        fun snapshot() = Memory().also { it.values.putAll(values) }
        override fun getString(key: String) = values[key]
        override fun putString(key: String, value: String) { values[key] = value; changed() }
        override fun remove(key: String) { values.remove(key); changed() }
        override fun clear() = values.clear()
    }
    private class Vault(val memory: Memory = Memory()) : SecretVault {
        fun snapshot() = Vault(memory.snapshot())
        override fun get(name: String) = memory.getString(name)
        override fun put(name: String, value: String) = memory.putString(name, value)
        override fun remove(name: String) = memory.remove(name)
    }
    private class Tunnel : SshTunnel {
        override val localPort = 0
        var live = true
        override fun isAlive() = live
        override fun close() { live = false }
        override suspend fun checkManagedPrerequisites() = Unit
    }

    private val clock = Clock()
    private val scope = CoroutineScope(SupervisorJob() + clock)
    private val last = Memory()
    private val names = Memory()
    private val recentSecrets = Vault()
    private val namedSecrets = Vault()
    private val profiles = RemoteHostProfileStore(names, namedSecrets)
    private val storage = RemoteHostStorage(last, Memory(), recentSecrets, profiles)
    private val a = RemoteHostConfig("a.example", user = "first", auth = RemoteAuthType.PASSWORD,
        password = "synthetic-one", sshOnly = true)
    private val b = a.copy(host = "b.example", user = "second", password = "synthetic-two")
    private val managed = b.copy(sshOnly = false, managed = true, installLatest = true)
    private val first = profiles.save("电脑 A", a)
    private val second = profiles.save("电脑 B", b)
    private val active = Tunnel()
    private var reject = false
    private var changedKey = false
    private val opened = mutableListOf<RemoteHostConfig>()
    private val transport = object : SshTransport {
        override suspend fun probeHostKey(config: RemoteHostConfig) = HostKeyProbe("fixture")
        override suspend fun open(config: RemoteHostConfig, expectedFingerprint: String): SshTunnel {
            opened.add(config)
            if (changedKey) throw RemoteHostKeyChangedException("SHA256:mock")
            if (reject) throw IOException("Auth fail")
            return if (opened.size == 1) active else Tunnel()
        }
    }
    private val controller = RemoteHostController(storage, transport, scope, RemoteHostMachine(),
        httpProbe = { error("仅 SSH 的测试不允许探测 DSH") }, profileStore = profiles)
    private val ui get() = controller.ui.value

    @After fun close() {
        controller.close()
        scope.cancel()
    }

    private fun ready() {
        storage.trustFingerprint(a.host, a.sshPort, "fixture")
        controller.connectProfile(first)
        assertTrue(ui.status.sshConnected)
        assertEquals(first.id, ui.sourceProfileId)
    }

    private fun lose() {
        active.live = false
        clock.tick()
        assertEquals(RemotePhase.FALLBACK, ui.status.phase)
        assertEquals(RemoteFailureKind.NETWORK, ui.failure?.kind)
        assertNull(ui.attemptConfig)
        assertNull(ui.attemptProfileId)
        assertNull(ui.attemptReceipt)
        assertNull(ui.cancellableAttemptId)
        assertNull(ui.pendingFingerprint)
    }

    @Test fun directFailureCanBeCorrectedWithoutRestoringSecretsOrChangingHostTrust() {
        reject = true
        controller.connect(a)
        assertNotNull(ui.pendingFingerprint)
        controller.confirmHostKey()
        val failed = ui
        val edit = checkNotNull(controller.computerCorrection(failed, RemoteRecoverySource.FAILED))
        assertEquals("a.example", edit.address)
        assertEquals("first", edit.user)
        assertEquals(RemoteAuthType.PASSWORD, edit.auth)
        assertNull(edit.profileName)
        assertFalse(edit.toString().contains(a.password))
        assertFalse(edit.connect(a.copy(sshOnly = false), null))
        assertFalse(edit.connect(managed, null))
        assertFalse(edit.connect(a.copy(privateKey = "unused"), null))
        assertSame(failed, ui)
        reject = false
        assertTrue(edit.connect(b, null))
        assertNotNull(ui.pendingFingerprint)
        assertEquals(1, opened.size)
        assertFalse(edit.connect(b, null))
        assertTrue(controller.cancelAttempt(checkNotNull(ui.cancellableAttemptId)))
        assertTrue(edit.connect(b, null))
        controller.confirmHostKey()
        assertEquals(b, storage.load())
        assertNull(storage.sourceProfileId())
        assertTrue(ui.status.sshConnected)
        assertTrue(ui.attemptSucceeded)
        assertFalse(edit.connect(a, ui.status.agentConnectionId))
        assertNull(controller.computerCorrection(failed, RemoteRecoverySource.FAILED))
        assertEquals(listOf(a,b), opened)
    }

    @Test fun correctionPreservesSavedComputerUntilItsNewCredentialsSucceed() {
        ready()
        reject = true
        controller.connectProfile(second)
        controller.confirmHostKey()
        val edit = checkNotNull(controller.computerCorrection(ui, RemoteRecoverySource.FAILED))
        assertEquals(second.name, edit.profileName)
        val oldId = checkNotNull(ui.status.agentConnectionId)
        val replacement = b.copy(password = "changed-test-value")
        assertFalse(edit.connect(replacement, null))
        assertFalse(edit.connect(replacement, oldId+1))
        assertTrue(edit.connect(replacement, oldId))
        if (ui.pendingFingerprint != null) controller.confirmHostKey()
        assertNotNull(ui.failure)
        assertEquals(second, profiles.load(second.id))
        assertEquals(first.config, storage.load())
        assertTrue(active.live)
        val edited = checkNotNull(controller.computerCorrection(ui, RemoteRecoverySource.FAILED))
        reject = false
        assertTrue(edited.connect(replacement, oldId))
        if (ui.pendingFingerprint != null) controller.confirmHostKey()
        assertTrue(active.live)
        assertTrue(controller.activeHosts.value.any { it.agentConnectionId == oldId })
        assertEquals(2, profiles.list().size)
        assertEquals(first, profiles.load(first.id))
        assertEquals(second.copy(config = replacement), profiles.load(second.id))
        assertEquals(second.id, storage.sourceProfileId())
        assertEquals(replacement, storage.load())
        assertEquals(second.id, ui.sourceProfileId)
        assertTrue(ui.attemptSucceeded)
        assertFalse(edit.connect(b, ui.status.agentConnectionId))
    }

    @Test fun correctionCannotOverwriteAChangedNamedProfileOrClaimATest() {
        ready()
        lose()
        val edit = checkNotNull(controller.computerCorrection(ui, RemoteRecoverySource.SAVED))
        val replaced = profiles.save("编辑过的连接", b, first.id)
        val before = opened.size
        assertTrue(edit.connect(a.copy(password = "edited"), null))
        assertEquals(before, opened.size)
        assertEquals(replaced, profiles.load(first.id))
        assertFalse(ui.attemptSucceeded)
        assertFalse(edit.connect(a, null))
        controller.test(b)
        if (ui.pendingFingerprint != null) controller.confirmHostKey()
        assertNull(controller.computerCorrection(ui, RemoteRecoverySource.FAILED))
        reject = true
        controller.test(b)
        if (ui.pendingFingerprint != null) controller.confirmHostKey()
        assertNotNull(ui.failure)
        assertNull(controller.computerCorrection(ui, RemoteRecoverySource.FAILED))
    }

    @Test fun replacementRollsBackNamedProfileWhenFinalConnectionIsRejected() {
        val next = b.copy(password = "corrected")
        assertThrows(IllegalStateException::class.java) {
            profiles.replaceAndAccept(second, next, storage) {
                assertEquals(next, profiles.load(second.id)?.config)
                error("模拟接替连接时已断开")
            }
        }
        assertEquals(second, profiles.load(second.id))
        assertEquals(first, profiles.load(first.id))
        assertEquals(2, profiles.list().size)
    }


    @Test fun interruptionAtEveryWriteKeepsSavedLoginAndShortcutTogether() = verifyAllWrites(first)
    @Test fun interruptionDuringSwitchAlwaysMarksTheSameComputerAsTheShortcut() = verifyAllWrites(second)

    private fun verifyAllWrites(chosenProfile: RemoteHostProfile) {
        ready()
        storage.trustFingerprint(b.host, b.sshPort, "fixture")
        val before = a
        val after = chosenProfile.config.copy(password = "synthetic-replacement")
        val correction = checkNotNull(controller.profileCorrection(ui, chosenProfile))
        val copies = mutableListOf<Pair<RemoteHostStorage, RemoteHostProfileStore>>()
        // 模拟每次落盘后立即退出，恢复时只用当时两份本地存储和合成凭据。
        val snapshot = {
            val records = RemoteHostProfileStore(names.snapshot(), namedSecrets.snapshot())
            val activeStore = RemoteHostStorage(last.snapshot(), Memory(), recentSecrets.snapshot(), records)
            copies.add(activeStore to records)
            Unit
        }
        listOf(names, last, recentSecrets.memory, namedSecrets.memory).forEach { it.changed = snapshot }
        assertTrue(correction.connect(after, checkNotNull(ui.status.agentConnectionId)))
        assertEquals(after, ui.saved)
        assertTrue(copies.size > 4)
        val seen = mutableSetOf<RemoteHostConfig>()
        for ((position, stores) in copies.withIndex()) {
            val restored = RemoteHostController(stores.first, transport, scope, RemoteHostMachine(),
                httpProbe = { error("仅 SSH 的测试不允许探测 DSH") }, profileStore = stores.second)
            try {
                val state = restored.ui.value
                val chosen = checkNotNull(state.saved)
                seen.add(chosen)
                val selected = if (chosen == before) first.id else chosenProfile.id
                assertEquals("第 ${position+1} 次写入后必须恢复同一条配置", chosen, stores.second.load(selected)?.config)
                assertEquals(selected, state.recovery(RemoteRecoverySource.SAVED)?.profileId)
                assertEquals(selected, state.activeProfileId)
                val unselected = if (selected == second.id) first else second
                assertEquals(unselected, stores.second.load(unselected.id))
            } finally {
                restored.close()
            }
        }
        assertEquals(setOf(before, after), seen)
    }

    @Test fun directCorrectionOfOtherComputerDoesNotReplaceAnythingBeforeLogin() {
        ready()
        val initial = ui
        assertNull(controller.profileCorrection(initial, second.copy(name = "另一条记录")))
        assertNull(controller.profileCorrection(initial, second.copy(config = managed)))
        val change = checkNotNull(controller.profileCorrection(initial, second))
        assertEquals(second.name, change.profileName)
        assertEquals(second.config.user, change.user)
        assertEquals(second.config.host, change.address)
        val current = checkNotNull(initial.status.agentConnectionId)
        val next = b.copy(password = "synthetic-change")
        assertFalse(change.connect(next, null))
        assertFalse(change.connect(next, current + 1))
        reject = true
        assertTrue(change.connect(next, current))
        assertNotNull(ui.pendingFingerprint)
        controller.confirmHostKey()
        assertNotNull(ui.failure)
        assertTrue(active.live)
        assertEquals(first.config, storage.load())
        assertEquals(first.id, profiles.activeId())
        assertEquals(second, profiles.load(second.id))
        assertNull(controller.profileCorrection(initial, second))
        reject = false
        assertTrue(change.connect(next, current))
        if (ui.pendingFingerprint != null) controller.confirmHostKey()
        assertTrue(ui.attemptSucceeded)
        assertEquals(second.copy(config = next), profiles.load(second.id))
        assertEquals(second.id, profiles.activeId())
        assertEquals(first, profiles.load(first.id))
        assertEquals(next, storage.load())
        assertTrue(active.live)
        assertTrue(controller.keeps(initial.status))
        assertFalse(change.connect(b, ui.status.agentConnectionId))
    }

    @Test fun changingAnotherLoginUsesTheSavedSnapshotAndNeverRecreatesDeletedProfiles() {
        ready()
        val change = checkNotNull(controller.profileCorrection(ui, second))
        val current = checkNotNull(ui.status.agentConnectionId)
        val initialCalls = opened.size
        profiles.delete(second.id)
        assertTrue(change.connect(b.copy(password = "synthetic-change"), current))
        assertEquals(initialCalls, opened.size)
        assertNull(profiles.load(second.id))
        assertTrue(active.live)
        assertEquals(first.config, storage.load())
    }

    @Test fun atomicSelectionMigratesOldLastComputerAndPreservesNamedComputersAfterClear() {
        val saved = Memory()
        val vault = Vault()
        val old = RemoteHostStorage(saved, Memory(), vault)
        old.save(a, first.id)
        old.save(b, second.id)
        val activeStore = RemoteHostStorage(saved, Memory(), vault, profiles)
        assertEquals(b, activeStore.load())
        val changed = b.copy(password = "new-synthetic-value")
        profiles.replaceAndAccept(second, changed, activeStore) {}
        assertEquals(changed, activeStore.load())
        activeStore.clearConfig()
        assertNull(activeStore.load())
        assertNull(activeStore.sourceProfileId())
        assertEquals(first, profiles.load(first.id))
        assertEquals(second.copy(config = changed), profiles.load(second.id))
    }

    @Test fun interruptedSelectionWriteRestoresBothRecordsWithoutKeepingTheWrongComputer() {
        ready()
        val next = b.copy(password = "synthetic-next")
        names.failSelection = true
        assertThrows(IllegalStateException::class.java) {
            profiles.replaceAndAccept(second, next, storage) { fail("提交失败不能接替活动连接") }
        }
        assertEquals(second, profiles.load(second.id))
        assertEquals(a, storage.load())
        assertEquals(first.id, storage.sourceProfileId())
        assertEquals(first, profiles.load(first.id))
    }

    @Test fun onlyLastDirectSshCanBeEditedWithMissingCredentials() {
        val missing = a.copy(auth = RemoteAuthType.PRIVATE_KEY, password = "", privateKey = "")
        val saved = RemoteRecoverySource.SAVED
        val state = RemoteHostUiState(saved = missing)
        assertNull(state.recovery(saved))
        val target = checkNotNull(state.recovery(saved, forEdit = true))
        assertNotNull(target.correction { _, _ -> false })
        for (blocked in listOf(state.copy(busy = true), state.copy(pendingFingerprint = "fixture"),
            state.copy(cancellableAttemptId = 12L), state.copy(sourceProfileId = first.id),
            state.copy(saved = missing.copy(sshPort = 0)), state.copy(saved = missing.copy(sshOnly = false)),
            state.copy(saved = missing.copy(user = "bad user")), state.copy(saved = managed.copy(password = "")))) {
            assertNull(blocked.recovery(saved, forEdit = true))
        }
    }

    @Test fun lastDirectLoginCanBeRepairedWithoutReusingUnverifiedCredentials() {
        storage.save(a)
        recentSecrets.memory.forgetValue(a.password)
        storage.trustFingerprint(a.host, a.sshPort, "fixture")
        val unreadable = checkNotNull(storage.load())
        assertEquals("", unreadable.password)
        val other = RemoteHostController(storage, transport, scope, RemoteHostMachine(),
            httpProbe = { error("仅 SSH 不探测 DSH") }, profileStore = profiles)
        try {
            val state = other.ui.value
            val saved = RemoteRecoverySource.SAVED
            assertNull(other.recoveryTarget(state, saved))
            assertFalse(other.reconnect(state, saved))
            val form = checkNotNull(other.computerCorrection(state, saved))
            assertNull(form.profileName)
            assertEquals(a.user, form.user)
            assertFalse(form.connect(unreadable, null))
            assertTrue(opened.isEmpty())
            reject = true
            val replacement = a.copy(user = "replacement", password = "synthetic-replacement")
            assertTrue(form.connect(replacement, null))
            assertNotNull(other.ui.value.failure)
            assertNull(other.computerCorrection(state, saved))
            assertEquals(unreadable, storage.load())
            assertFalse(other.reconnect(other.ui.value, saved))
            reject = false
            assertTrue(form.connect(replacement, null))
            assertTrue(other.ui.value.status.sshConnected)
            assertEquals(replacement, storage.load())
            assertNull(storage.sourceProfileId())
            assertEquals(first, profiles.load(first.id))
            assertEquals(second, profiles.load(second.id))
            assertFalse(form.connect(a, null))
        } finally { other.close() }
    }

    @Test fun savedComputerCanReplaceAnUnreadableLoginOnlyAfterSuccessfulVerification() {
        val missingKey = b.copy(auth = RemoteAuthType.PRIVATE_KEY, password = "", privateKey = "")
        val keyTarget = RemoteRecoveryTarget(missingKey, second.id, "电脑 B", false, false)
        assertNotNull(keyTarget.correction { _, _ -> false })
        assertNull(keyTarget.copy(config = missingKey.copy(user = "bad user")).correction { _, _ -> false })
        assertNull(keyTarget.copy(config = missingKey.copy(sshPort = 0)).correction { _, _ -> false })
        // 只丢弃合成 B 的旧密码。重开后列表仍有 B，不能把空密码用于连接。
        namedSecrets.memory.forgetValue(b.password)
        val old = checkNotNull(profiles.load(second.id))
        assertEquals("", old.config.password)
        val other = RemoteHostController(storage, transport, scope, RemoteHostMachine(),
            httpProbe = { error("仅 SSH 的测试不允许探测 DSH") }, profileStore = profiles)
        try {
            storage.trustFingerprint(a.host, a.sshPort, "fixture")
            other.connectProfile(first)
            val state = other.ui.value
            val change = checkNotNull(other.profileCorrection(state, old))
            val current = checkNotNull(state.status.agentConnectionId)
            assertFalse(change.connect(old.config, current))
            assertEquals(1, opened.size)
            reject = true
            val next = b.copy(password = "synthetic-fixed")
            assertTrue(change.connect(next, current))
            if (other.ui.value.pendingFingerprint != null) other.confirmHostKey()
            assertNotNull(other.ui.value.failure)
            assertTrue(active.live)
            assertEquals(first.config, storage.load())
            assertEquals(old, profiles.load(second.id))
            reject = false
            assertTrue(change.connect(next, current))
            if (other.ui.value.pendingFingerprint != null) other.confirmHostKey()
            assertEquals(next, storage.load())
            assertEquals(next, profiles.load(second.id)?.config)
            assertEquals(first, profiles.load(first.id))
        } finally {
            other.close()
        }
    }

    @Test fun correctionChoosesOnlyOrdinarySshAndPreservesAddressFields() {
        val direct = a.copy(host = "::1", sshPort = 2202)
        val target = RemoteRecoveryTarget(direct, null, "", testOnly = false, switching = false)
        val form = checkNotNull(target.correction { _, _ -> false })
        assertEquals("[::1]:2202", form.address)
        assertEquals("first", form.user)
        for (other in listOf(target.copy(testOnly = true), target.copy(config = managed),
                target.copy(config = a.copy(sshOnly = false)), target.copy(config = a.copy(host = "https://invalid.example")))) {
            assertNull(other.correction { _, _ -> error("不得提交") })
        }
    }

    @Test fun failedSwitchDoesNotTurnTunnelLossIntoRetryOnAnotherComputer() {
        ready()
        reject = true
        controller.connectProfile(second)
        controller.confirmHostKey()
        assertNotNull(ui.failure)
        assertEquals(b, ui.attemptConfig)
        lose()
        assertEquals(a, ui.saved)
        assertEquals(first.id, ui.sourceProfileId)
    }

    @Test fun aCompletedInstallCheckCannotBecomeAnInstallButtonOnDisconnect() {
        ready()
        controller.test(managed)
        controller.confirmHostKey()
        assertTrue(ui.attemptSucceeded)
        assertEquals(managed, ui.attemptConfig)
        assertTrue(opened.last().sshOnly)
        lose()
        assertEquals(listOf(a, b), opened)
    }

    @Test fun cancelledConfirmationCannotOwnTheNextFailure() {
        ready()
        controller.connectProfile(second)
        assertTrue(controller.cancelAttempt(requireNotNull(ui.cancellableAttemptId)))
        lose()
        assertEquals(listOf(a), opened)
    }

    @Test fun losingTheCurrentTunnelRetiresTheOtherPendingFingerprint() {
        ready()
        controller.connectProfile(second)
        val ticket = requireNotNull(ui.cancellableAttemptId)
        lose()
        assertFalse(controller.confirmAttempt(ticket))
        assertEquals(listOf(a), opened)
    }

    private val saved = RemoteRecoverySource.SAVED
    private val failed = RemoteRecoverySource.FAILED

    private fun failB(): RemoteHostUiState {
        ready()
        reject = true
        storage.trustFingerprint(b.host, b.sshPort, "fixture")
        controller.connectProfile(second)
        assertTrue(ui.status.sshConnected)
        assertEquals(b, ui.attemptConfig)
        assertNotNull(ui.failure)
        return ui
    }

    @Test fun aFailedSwitchShowsItsOwnEndpointAndNeedsANewConfirmation() {
        val expected = failB()
        val target = requireNotNull(controller.recoveryTarget(expected, failed))
        assertEquals("second@b.example:22", target.endpoint)
        assertEquals("电脑 B", target.name)
        assertEquals(second.id, target.profileId)
        assertTrue(target.switching)
        assertTrue(target.needsConfirmation)
        assertEquals(a.host, ui.status.host)
        reject = false
        assertFalse(controller.reconnect(expected, failed))
        assertFalse(controller.reconnect(expected, saved, confirmed = true))
        assertEquals(listOf(a, b), opened)
        assertTrue(controller.reconnect(expected, failed, confirmed = true))
        assertEquals(b, ui.saved)
        assertEquals(second.id, ui.sourceProfileId)
        assertEquals(listOf(a, b, b), opened)
        assertFalse(controller.reconnect(expected, failed, confirmed = true))
    }

    @Test fun lateSwitchConfirmationCannotClaimReconnectAfterLoss() {
        val expected = failB()
        lose()
        reject = false
        assertNull(controller.recoveryTarget(expected, failed))
        assertNull(controller.recoveryTarget(ui, failed))
        assertFalse(controller.reconnect(expected, failed, confirmed = true))
        assertFalse(controller.reconnect(ui, failed, confirmed = true))
        assertEquals(first.id, controller.recoveryTarget(ui, saved)?.profileId)
        assertTrue(controller.reconnect(ui, saved))
        assertEquals(listOf(a, b, a), opened)
        assertEquals(a, ui.saved)
        assertEquals(first.id, storage.sourceProfileId())
    }

    @Test fun anIdenticalButNewAttemptInvalidatesTheOldRetryAndEdit() {
        val old = failB()
        controller.connectProfile(second)
        assertNotEquals(old.attemptReceipt, ui.attemptReceipt)
        assertNull(controller.recoveryTarget(old, failed))
        assertFalse(controller.reconnect(old, failed, confirmed = true))
        assertFalse(controller.reconnect(ui.copy(), failed, confirmed = true))
        assertEquals(3, opened.size)
    }

    @Test fun retryingATestNeverTurnsTheInstallCheckIntoAConnection() {
        ready()
        val previous = ui.status
        storage.trustFingerprint(b.host, b.sshPort, "fixture")
        reject = true
        controller.test(managed)
        val check = requireNotNull(ui.recovery(failed))
        assertTrue(check.testOnly)
        assertFalse(check.needsConfirmation)
        reject = false
        assertTrue(controller.reconnect(ui, failed))
        assertTrue(ui.attemptSucceeded)
        assertTrue(ui.attemptTestOnly)
        assertEquals(previous, ui.status)
        assertEquals(a, storage.load())
        assertEquals(listOf(a, b, b), opened)
        assertTrue(active.live)
        lose()
        assertNull(ui.recovery(failed))
        assertTrue(controller.reconnect(ui, saved))
        assertEquals(a, opened.last())
    }

    @Test fun managedActionsStillRequireApprovalWhileDisconnected() {
        storage.trustFingerprint(b.host, b.sshPort, "fixture")
        reject = true
        controller.connect(managed, null)
        assertTrue(requireNotNull(ui.recovery(failed)).needsConfirmation)
        assertFalse(controller.reconnect(ui, failed))
        assertEquals(listOf(managed), opened)
    }

    @Test fun aChangedSecretOrDeletedSourceCannotResurfaceAsAManualTarget() {
        val old = failB()
        controller.saveProfile("电脑 B", b.copy(password = "synthetic-new"), second.id, false)
        assertNull(ui.recovery(failed))
        assertNull(controller.recoveryTarget(old, failed))
        assertFalse(controller.reconnect(ui, failed, confirmed = true))
        controller.deleteProfile(first.id)
        lose()
        assertNull(ui.recovery(saved))
        assertFalse(controller.reconnect(ui, saved))
        assertEquals(listOf(a, b), opened)
    }

    @Test fun retargetedActiveProfileIsNotEligibleForEditOrReconnect() {
        ready()
        controller.saveProfile("电脑 A", managed, first.id, false)
        assertEquals(a, ui.saved)
        lose()
        assertNull(ui.recovery(saved))
        assertFalse(controller.reconnect(ui, saved, confirmed = true))
        assertEquals(listOf(a), opened)
    }

    @Test fun theStoredSourceIsRecheckedBeforeDialAndAfterTheScreenWasDrawn() {
        val old = failB()
        profiles.save("电脑 B", managed, second.id)
        reject = false
        assertTrue(controller.reconnect(old, failed, confirmed = true))
        assertNull(ui.attemptConfig)
        assertNull(ui.recovery(failed))
        assertEquals(RemoteFailureKind.VALIDATION, ui.failure?.kind)
        assertEquals(listOf(a, b), opened)
        assertTrue(active.live)
        assertEquals(a, ui.saved)
    }

    @Test fun replacingAManualSavedConfigDoesNotDialEitherHostFromTheStalePage() {
        storage.trustFingerprint(a.host, a.sshPort, "fixture")
        controller.connect(a, null)
        lose()
        val disconnected = ui
        storage.save(b)
        assertTrue(controller.reconnect(disconnected, saved))
        assertNull(ui.recovery(saved))
        assertEquals(listOf(a), opened)
        assertEquals(b, storage.load())
    }

    @Test fun hostKeyConflictNeverOffersAnotherAutomaticTry() {
        ready()
        storage.trustFingerprint(b.host, b.sshPort, "old")
        changedKey = true
        controller.connectProfile(second)
        assertEquals(RemoteFailureKind.HOST_KEY, ui.failure?.kind)
        assertFalse(requireNotNull(ui.failure).retryable)
        assertNotNull(ui.recovery(failed))
        assertFalse(controller.reconnect(ui, failed, confirmed = true))
        assertEquals(listOf(a, b), opened)
    }

    @Test fun displayTargetUsesOnlyLoginEndpointAndNeverAuthenticationMaterial() {
        val row = b.copy(host = "2001:db8::42", sshPort = 2202, sshOnly = false, token = "synthetic-token")
        val state = RemoteHostUiState(saved = row)
        val target = requireNotNull(state.recovery(saved))
        assertEquals("second@[2001:db8::42]:2202", target.endpoint)
        assertNull(state.copy(saved = row.copy(password = "")).recovery(saved))
        assertNull(state.copy(saved = row.copy(host = "https://example.test")).recovery(saved))
        assertNull(state.copy(saved = row, sourceProfileId = first.id).recovery(saved))
    }

    @Test fun retryWhileDisconnectedKeepsTheExactFailedAccount() {
        storage.trustFingerprint(b.host, b.sshPort, "fixture")
        reject = true
        controller.connectProfile(second)
        val target = requireNotNull(ui.recovery(failed))
        assertFalse(target.needsConfirmation)
        assertFalse(target.testOnly)
        reject = false
        assertTrue(controller.reconnect(ui, failed))
        assertEquals(b, storage.load())
        assertEquals(second.id, storage.sourceProfileId())
        assertEquals(listOf(b, b), opened)
    }
}
