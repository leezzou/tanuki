package com.tanuki

import com.tanuki.runtime.*
import org.junit.Test
import org.junit.Assert.*
import org.json.JSONObject

class LocalPreparationTest {
    private fun metadata(version: String) = JSONObject().put("ready", true).put("ubuntu", "24.04.5").put("node", RuntimeManager.NODE).put("dsh", version)

    @Test fun newInstallRequiresOfficialLatestAndCanRepairMissingBundledProgram() {
        assertNull(initializationDshVersion(null, emptySet(), RuntimeManager.DSH))
        assertEquals(RuntimeManager.DSH, initializationDshVersion(metadata(RuntimeManager.DSH), emptySet(), RuntimeManager.DSH))
    }

    @Test fun existingNonDefaultVersionIsPreservedWhenOnlyOtherComponentsNeedPreparation() {
        assertEquals("0.3.0", initializationDshVersion(metadata("0.3.0"), setOf("0.3.0", RuntimeManager.DSH), RuntimeManager.DSH))
    }

    @Test fun missingSelectedProgramCannotFallBackToAnotherInstalledVersion() {
        try {
            initializationDshVersion(metadata("0.3.0"), setOf(RuntimeManager.DSH), RuntimeManager.DSH)
            fail("missing selected version silently replaced")
        } catch (error: IllegalStateException) {
            assertTrue(error.message.orEmpty().contains("0.3.0"))
            assertTrue(error.message.orEmpty().contains("不会改装默认版本"))
        }
    }

    @Test fun incompleteMetadataAndInvalidVersionRemainRejected() {
        for (invalid in listOf(metadata("0.3.0").put("ready", false), metadata("0.3.0").apply { remove("node") }, metadata("../outside"))) {
            try { initializationDshVersion(invalid, setOf("0.3.0"), RuntimeManager.DSH); fail("invalid metadata accepted") }
            catch (_: IllegalStateException) { }
        }
    }
    private val components = ComponentInventory(true, true, true, ubuntuVersion = "24.04.5")
    private val tools = RequiredToolsStatus(true, emptyList(), "24.04.5 ${RuntimeManager.UBUNTU_SHA}", 123)
    private val ready = Snapshot(environment = EnvironmentState.READY)

    @Test fun baseInstallCanFinishWithNoAgentAndNoDshMetadata() {
        val noDsh = components.copy(dshInstalled = false)
        assertEquals(LocalPreparationAction.CHOOSE_AGENT, localPreparationAction(ready, noDsh, tools))
        assertEquals(LocalPreparationAction.TOOLS, localPreparationAction(ready, noDsh, RequiredToolsStatus()))
        assertEquals(LocalPreparationAction.CHOOSE_AGENT,
            localPreparationAction(ready.copy(service = ServiceState.FAILED), noDsh, tools))
        assertTrue(RuntimeRequirements.packages.containsAll(listOf("python3-pip", "python3-venv", "build-essential", "git", "curl")))
        assertFalse(RuntimeRequirements.packages.any { "dsh" in it || "codex" in it })
    }

    @Test fun remoteSessionsCannotEnterLocalChatFromGuide() {
        val running = ready.copy(service = ServiceState.RUNNING, webHealthy = true)
        for (phase in RemotePhase.entries) {
            val expected = if (phase == RemotePhase.LOCAL || phase == RemotePhase.FALLBACK)
                LocalPreparationAction.OPEN_CHAT else LocalPreparationAction.BUSY
            assertEquals(expected, localPreparationAction(running.copy(remote = RemoteHostStatus(phase = phase)), components, tools))
        }
        val pending = running.copy(remote = RemoteHostStatus(agentConnectionId = 2))
        assertEquals(LocalPreparationAction.BUSY, localPreparationAction(pending, components, tools))
    }

    @Test fun ubuntuReadyAloneCannotStartOrOpenChat() {
        assertEquals(LocalPreparationAction.INITIALIZE,
            localPreparationAction(ready, ComponentInventory(ubuntuInstalled = true), tools))
    }

    @Test fun toolsFromAnotherImageWithTheSameVersionDoNotAuthorizePreparation() {
        for (entry in listOf(components, components.copy(dshInstalled = false))) {
            val other = tools.copy(ubuntuMarker = "24.04.5 " + "0".repeat(64))
            assertEquals(LocalPreparationAction.TOOLS, localPreparationAction(ready, entry, other))
        }
    }

    @Test fun completeProgramsWithoutMatchingToolsRequireToolPreparation() {
        assertEquals(LocalPreparationAction.TOOLS, localPreparationAction(ready, components, RequiredToolsStatus()))
        assertEquals(LocalPreparationAction.TOOLS, localPreparationAction(ready, components, tools.copy(ubuntuMarker = "22.04.5 old")))
        assertEquals(LocalPreparationAction.TOOLS, localPreparationAction(ready, components, tools.copy(missing = listOf("git"))))
    }

    @Test fun installedProgramsWithoutReadyMetadataCannotSkipPreparation() {
        assertEquals(LocalPreparationAction.INITIALIZE,
            localPreparationAction(ready.copy(environment = EnvironmentState.REPAIR), components, tools))
    }

    @Test fun currentOperationWinsOverHistoricalFailure() {
        assertEquals(LocalPreparationAction.BUSY,
            localPreparationAction(ready.copy(service = ServiceState.STARTING, error = "synthetic previous failure"), components, tools))
        assertEquals(LocalPreparationAction.BUSY,
            localPreparationAction(ready.copy(operation = "runtime-recovery"), components, tools))
    }

    @Test fun recoveryJournalCannotBeBypassedByReadyComponents() {
        assertEquals(LocalPreparationAction.RECOVERY,
            localPreparationAction(ready.copy(update = UpdateState.RECOVERY_REQUIRED), components, tools))
    }

    @Test fun fullyInstalledStoppedRuntimeStartsWithoutReinstallationOrNetworkCheck() {
        assertEquals(LocalPreparationAction.START, localPreparationAction(ready, components, tools))
    }

    @Test fun navigationNeedsRunningAndActualLocalHttpHealth() {
        assertEquals(LocalPreparationAction.HEALTH,
            localPreparationAction(ready.copy(service = ServiceState.RUNNING), components, tools))
        assertEquals(LocalPreparationAction.OPEN_CHAT,
            localPreparationAction(ready.copy(service = ServiceState.RUNNING, webHealthy = true), components, tools))
    }
}
