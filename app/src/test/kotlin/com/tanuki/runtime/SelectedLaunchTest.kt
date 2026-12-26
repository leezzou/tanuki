package com.tanuki.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SelectedLaunchTest {
    private val plain = listOf(BackendProbe("TAWCROOT",true,33,privileged=false),
        BackendProbe("DIRECT",true,44,privileged=false), BackendProbe("PROOT",true,83,privileged=false))
    private val roots = listOf(RootLaunch.CONTAINER, RootLaunch.COMPAT)
    private val options = roots.map { BackendProbe(it,true,10,privileged=true) } + plain
    private fun selected(id: String, manual: Boolean, generation: Long = 9) =
        runtimePicker(options,id,manual,true).launchTarget(generation)

    @Test fun autoBatchStaysOnTheVerifiedLoaderUntilItsLastPipeCloses() = runBlocking {
        val gate = FilesystemLeases()
        fun picker() = runtimePicker(plain,"TAWCROOT",false,false,gate.activeWork("phone"))
        fun next() = picker().launchTarget(20)
        assertEquals("TAWCROOT", next().id)
        val fallback = next().checked("TAWCROOT","PROOT",null,{20}) { false }
        val batch = gate.acquire("phone",RuntimeWriter(fallback),work=true)
        assertEquals("PROOT", next().id)
        assertFalse(next().mayFallback)
        assertEquals("TAWCROOT", picker().decision.recommended)
        assertEquals("PROOT", dshLaunch(false,false,true,false,::next)?.id)
        val other = gate.acquire("phone",RuntimeWriter(next().id),work=true)
        batch.close()
        assertEquals("PROOT",next().id)
        assertThrows(IllegalStateException::class.java) { gate.acquire("phone",RuntimeWriter("DIRECT")).close() }
        other.close()
        assertEquals("TAWCROOT",next().id)
        gate.acquire("phone",RuntimeWriter("DIRECT")).use { assertEquals("TAWCROOT",next().id) }
    }

    @Test fun leaseCannotBypassARevokedChoiceOrGrantRoot() {
        val plainWriter = RuntimeWriter("PROOT")
        val lost = runtimePicker(plain,roots.first(),true,false,plainWriter)
        assertThrows(LaunchSelectionRequired::class.java) { lost.launchTarget(1) }
        val manual = runtimePicker(plain,"DIRECT",true,false,plainWriter)
        assertEquals("DIRECT",manual.launchTarget(1).id)
        for (writer in listOf(RuntimeWriter(roots.first()),RuntimeWriter(roots.first(),RuntimeSupervisor.privileged(5)),
            RuntimeWriter(roots.first(),compatibilityLoader="PROOT"))) {
            assertEquals("DIRECT",runtimePicker(options,"DIRECT",false,true,writer).launchTarget(2).id)
        }
        val unverified = runtimePicker(plain.filterNot { it.id == "PROOT" },"DIRECT",false,false,plainWriter)
        assertThrows(LaunchSelectionRequired::class.java) { unverified.launchTarget(1) }
    }

    @Test fun clientAndInventoryMustKeepTheirSelectionFromBeforeLoadingTheInstaller() = runBlocking {
        for (kind in listOf(CommandKind.CLIENT, CommandKind.INVENTORY, CommandKind.ONLINE_INVENTORY)) {
            val active = selected("DIRECT",false)
            val value = active.forAgent(kind,"DIRECT","PROOT",null,{9}) { fail("维护不应执行会话探测"); false }
            assertEquals("DIRECT",value)
            for (invalid in listOf(true,false)) {
                val failure = runCatching {
                    active.forAgent(kind,"DIRECT","PROOT",if (invalid) "已撤销" else null,
                        { if (invalid) 9 else 10 }) { true }
                }.exceptionOrNull()
                assertTrue(failure is LaunchSelectionRequired)
            }
        }
        assertEquals("PROOT",selected("DIRECT",false).forAgent(CommandKind.BRIDGE,
            "DIRECT","PROOT",null,{9}) { false })
    }

    @Test fun failedPreferenceWritesRestoreBothKeysAndNeverPublishTheTransientChoice() {
        for (previous in listOf(LaunchChoice(null,null), LaunchChoice(null,true),
            LaunchChoice("DIRECT",null),LaunchChoice("TAWCROOT",true),LaunchChoice("PROOT",false))) {
            for (throws in listOf(true,false)) {
                var memory = previous
                val store = LaunchChoiceStore()
                val next = LaunchChoice("PROOT",true)
                var calls = 0
                val error = assertThrows(LaunchSaveFailed::class.java) {
                    store.publish(next,{ memory }) { changed ->
                        memory = changed
                        assertEquals(previous,store.read { memory })
                        if (++calls == 1 && throws) throw java.io.IOException()
                        calls == 2
                    }
                }
                assertFalse(error.uncertain)
                assertEquals(2,calls)
                assertEquals(previous,memory)
                assertEquals(previous,store.read { memory })
            }
        }
    }

    @Test fun uncertainRollbackBlocksAdmissionUntilAnotherConfirmedSave() {
        var memory = LaunchChoice("DIRECT",false)
        val store = LaunchChoiceStore()
        val next = LaunchChoice("PROOT",true)
        val error = assertThrows(LaunchSaveFailed::class.java) {
            store.publish(next,{ memory }) { if (it == next) memory = it; false }
        }
        assertTrue(error.uncertain)
        val pending = store.read { memory }
        assertEquals("DIRECT",pending.id)
        assertTrue(pending.uncertain)
        val picker = pending.picker(plain,false,null)
        assertNull(picker.decision.active)
        assertThrows(LaunchSelectionRequired::class.java) { picker.launchTarget(3) }
        store.publish(next,{ memory }) { memory = it; true }
        assertEquals(next,store.read { memory })
        assertEquals("PROOT",store.read { memory }.picker(plain,false,null).launchTarget(4).id)
    }

    @Test fun automaticRootlessKeepsPreflightFallback() = runBlocking {
        for (id in listOf("TAWCROOT", "DIRECT")) {
            val plan = selected(id,false)
            assertEquals(id,plan.checked(id,"PROOT",null,{ 9 }) { true })
            assertEquals("PROOT",plan.checked(id,"PROOT",null,{ 9 }) { false })
            assertEquals("PROOT",plan.checked(id,"PROOT",null,{ 9 }) { error("failed") })
            assertEquals("PROOT",plan.checked(id,"PROOT","受限",{ 9 }) { error("不得探测") })
            assertTrue(plan.mayFallback)
        }
    }

    @Test fun handpickedAndPrivilegedNeverCrossToCompatible() = runBlocking {
        for (id in roots + listOf("TAWCROOT","DIRECT")) for (manual in listOf(true,false)) {
            if (id !in roots && !manual) continue
            val plan = selected(id, manual)
            assertEquals(id,plan.checked(id,"PROOT",null,{ 9 }) { true })
            assertFalse(plan.mayFallback)
            for (probe in listOf<() -> Boolean>({ false }, { error("private details") })) {
                val failure = runCatching { plan.checked(id,"PROOT",null,{ 9 }) { probe() } }.exceptionOrNull()
                assertTrue(failure is LaunchSelectionRequired)
                assertEquals(LAUNCH_SELECTION_REQUIRED, failure?.message)
            }
            var probes = 0
            val blocked = runCatching { plan.checked(id,"PROOT","不可用",{ 9 }) { probes++; true } }
            assertTrue(blocked.exceptionOrNull() is LaunchSelectionRequired)
            assertEquals(0,probes)
        }
        assertEquals("PROOT",selected("PROOT",true).checked("PROOT","PROOT",null,{ 9 }) { false })
    }

    @Test fun revokedManualChoiceNeedsATapButDoesNotRequestRoot() {
        for (id in roots + "DIRECT") {
            val available = plain.filter { it.id != id }
            val picker = runtimePicker(available,id,true,false)
            assertTrue(picker.fallback)
            assertThrows(LaunchSelectionRequired::class.java) { picker.launchTarget(9) }
            for (target in available) {
                val accepted = runtimePicker(available,target.id,true,false).launchTarget(10)
                assertEquals(target.id,accepted.id)
                assertFalse(accepted.privileged)
            }
            assertEquals("TAWCROOT",runtimePicker(available,id,false,false).launchTarget(11).id)
        }
        assertThrows(LaunchSelectionRequired::class.java) {
            runtimePicker(emptyList(),null,false,false).launchTarget(1)
        }
    }

    @Test fun changedGenerationCannotReopenOrFallback() = runBlocking {
        for (id in roots + listOf("TAWCROOT","PROOT")) {
            val plan = selected(id,false)
            var epoch = 10L
            var probes = 0
            val stale = runCatching { plan.checked(id,"PROOT",null,{ epoch }) { probes++; true } }
            assertTrue(stale.exceptionOrNull() is LaunchSelectionRequired)
            assertEquals(0,probes)
            if (id == "PROOT") continue
            for (pass in listOf(true,false)) {
                epoch = 9
                val changed = runCatching { plan.checked(id,"PROOT",null,{ epoch }) { epoch++; pass } }
                assertTrue(changed.exceptionOrNull() is LaunchSelectionRequired)
            }
            for (error in listOf(CancellationException(),EngineProbeCleanupFailure(Exception()))) {
                val failed = runCatching { plan.checked(id,"PROOT",null,{ 9 }) { throw error } }
                assertSame(error,failed.exceptionOrNull())
            }
        }
    }

    @Test fun dshNormalChoiceAndSeparateRescue() {
        for (id in roots + listOf("DIRECT","TAWCROOT","PROOT")) {
            val selection = selected(id,true)
            assertSame(selection,dshLaunch(false,false,false,false) { selection })
            assertFalse(selection.mayFallback)
            if (selection.privileged) {
                assertThrows(LaunchSelectionRequired::class.java) {
                    dshLaunch(false,false,true,false) { selection }
                }
                assertThrows(LaunchSelectionRequired::class.java) {
                    dshLaunch(false,false,false,true) { selection }
                }
            } else assertSame(selection,dshLaunch(false,false,true,false) { selection })
        }
        assertNull(dshLaunch(true,false,false,false) { error("安全模式不申请授权") })
        assertNull(dshLaunch(false,true,false,false) { error("恢复检查不申请授权") })
        assertNull(dshLaunch(false,false,true,false) { selected("DIRECT",false) })
    }

    @Test fun ordinaryDshFailureDoesNotScheduleSilentRetryOnPinnedHost() {
        val recovery = RecoveryDecision(RuntimeRecoveryState(),true,1,"将自动重启")
        val rescue = recovery.copy(state = RuntimeRecoveryState(mode = RecoveryMode.SAFE))
        for (plan in listOf(selected("DIRECT",true),selected(RootLaunch.CONTAINER,false))) {
            assertFalse(recovery.forLaunch(plan).autoRestart)
            assertFalse("自动重启" in recovery.forLaunch(plan).summary)
            assertSame(rescue,rescue.forLaunch(plan))
        }
        assertSame(recovery,recovery.forLaunch(selected("DIRECT",false)))
        assertSame(recovery,recovery.forLaunch(null))
    }
}
