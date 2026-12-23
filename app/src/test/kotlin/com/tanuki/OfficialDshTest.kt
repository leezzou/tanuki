package com.tanuki

import com.tanuki.runtime.*
import com.tanuki.update.OfficialDsh
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class OfficialDshTest {
    private val digest = "sha512-" + Base64.getEncoder().encodeToString(ByteArray(64) { 7 })
    private fun release(version: String = "9.1.0-rc.4") = JSONObject()
        .put("name", "@deepseek-ai/dsh")
        .put("version", version)
        .put("engines", JSONObject().put("node", "^24.22.3 || >=26.13.1"))
        .put("dist", JSONObject().put("integrity", digest)
            .put("tarball", "https://registry.npmjs.org/@deepseek-ai/dsh/-/dsh-$version.tgz"))

    @Test fun futureOfficialLatestIsNotTiedToBundledVersionAndCannotDowngradeData() {
        val latest = OfficialDsh.parse(release())
        assertEquals("9.1.0-rc.4", latest.version)
        assertEquals(digest, latest.integrity)
        assertEquals("^24.22.3 || >=26.13.1", latest.node)
        assertTrue(OfficialDsh.newer(latest, "0.2.1-rc.5"))
        assertTrue(OfficialDsh.newer(latest, "9.1.0-rc.3"))
        assertFalse(OfficialDsh.newer(latest, "9.1.0-rc.4"))
        assertFalse(OfficialDsh.newer(latest, "9.1.0-rc.10"))
        assertFalse(OfficialDsh.newer(latest, "9.1.0"))
    }

    @Test fun rejectsSwappedPackagePathVersionAndIntegrity() {
        val bad = listOf(
            release().put("name", "other"), release("1.2.3-rc..4"), release("../wrong"),
            release().apply { getJSONObject("dist").put("tarball", "https://untrusted.invalid/dsh.tgz") },
            release().apply { getJSONObject("dist").put("tarball", release("1.0.0").getJSONObject("dist").getString("tarball")) },
            release().apply { getJSONObject("dist").put("integrity", "sha1-unverified") },
            release(RuntimeManager.DSH)
        )
        for (item in bad) assertThrows(IllegalArgumentException::class.java) { OfficialDsh.parse(item) }
        val known = release(RuntimeManager.DSH)
        known.getJSONObject("dist").put("integrity", RuntimeManager.DSH_INTEGRITY)
        assertEquals(BundledDshLock.VERSION, OfficialDsh.parse(known).version)
    }

    @Test fun checksDuringStartupStillPublishTheCandidateAndPreserveOperationProgress() {
        val latest = OfficialDsh.parse(release())
        val starting = Snapshot(dsh = "1.0.0", service = ServiceState.STARTING, stage = "正在启动")
        val published = OfficialDsh.publish(starting, starting.dsh, latest)
        assertEquals(latest.version, published.candidate)
        assertEquals(UpdateState.AVAILABLE, published.update)
        assertEquals(starting.stage, published.stage)
        assertEquals(UpdateState.CHECK_FAILED, OfficialDsh.publish(starting, starting.dsh, null).update)
        assertSame(starting, OfficialDsh.publish(starting, "2.0.0", latest))
        val restoring = starting.copy(update = UpdateState.RESTORED_PENDING_CHECK)
        assertSame(restoring, OfficialDsh.publish(restoring, restoring.dsh, latest))
    }

    @Test fun onlyFinishedRestoresAllowLaterAutomaticUpdates() {
        assertTrue(OfficialDsh.canUseJournals(null, null))
        assertTrue(OfficialDsh.canUseJournals(null, """{"phase":"verified"}"""))
        assertFalse(OfficialDsh.canUseJournals("pending", null))
        assertFalse(OfficialDsh.canUseJournals(null, """{"phase":"switched"}"""))
        assertFalse(OfficialDsh.canUseJournals(null, "invalid"))
    }

    @Test fun updatesOnlyWhenNoServiceAgentTransferOrRecoveryIsActive() {
        val ready = Snapshot(environment = EnvironmentState.READY, dsh = "0.2.1-rc.5", node = "24.22.2")
        fun idle(snapshot: Snapshot) = OfficialDsh.idle(snapshot, false, false, false)
        assertTrue(idle(ready))
        for (status in ServiceState.entries - ServiceState.STOPPED) assertFalse(idle(ready.copy(service = status)))
        for (update in listOf(UpdateState.RECOVERY_REQUIRED, UpdateState.RESTORED_PENDING_CHECK,
            UpdateState.RESTORING, UpdateState.STAGING, UpdateState.BACKUP)) assertFalse(idle(ready.copy(update = update)))
        assertFalse(idle(ready.copy(recovery = RuntimeRecoveryState(mode = RecoveryMode.SAFE))))
        assertFalse(idle(ready.copy(operation = "initialize")))
        assertFalse(idle(ready.copy(remote = RemoteHostStatus(agentConnectionId = 42))))
        assertFalse(OfficialDsh.idle(ready, true, false, false))
        assertFalse(OfficialDsh.idle(ready, false, true, false))
        assertFalse(OfficialDsh.idle(ready, false, false, true))
    }
}
