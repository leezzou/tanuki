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
