// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import com.tanuki.runtime.AesGcmSecretVault
import com.tanuki.runtime.KeyValueStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.spec.SecretKeySpec

class ChannelUsageAccessTest {
    private val files = object : KeyValueStore {
        val data = mutableMapOf<String, String>()
        override fun getString(key: String) = data[key]
        override fun putString(key: String, value: String) { data[key] = value }
        override fun remove(key: String) { data.remove(key) }
        override fun clear() = data.clear()
    }
    private val vault = AesGcmSecretVault(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"), files)
    private val profiles = AccountProfiles(vault)
    private val form = mapOf("name" to "实验", "provider" to "openai", "baseUrl" to "http://127.0.0.1:3425/v1",
        "model" to "lab/A", "models" to listOf("lab/A","lab/B"), "noAuth" to true,
        "agents" to listOf("CODEX","CLAUDE"))
    private val result = ChannelUsage(UsageOutcome.SUCCESS, 200, false, 18, 7, 25)

    @Test fun usageIsLocalVersionedAndDoesNotNeedAnInstalledAgent(): Unit = runBlocking {
        val id = profiles.saveFromEditor(form, false)
        val entry = profiles.list().single()
        val rev = entry["revision"] as String
        val edit = entry["editRevision"] as String
        assertEquals(true,entry["usageAvailable"])
        fun report(days: Int = 7) = profiles.usageSummary(id, rev, edit, days)
        assertEquals(0L,report()["requests"])
        profiles.recordUsage(id, rev, "lab/A", "CODEX", result)
        profiles.recordUsage(id, rev, "lab/B", "CLAUDE", result)
        profiles.recordUsage(id, "earlier", "lab/A", "CODEX", result)
        assertEquals(2L,report()["requests"])
        assertEquals(2,(report(1)["groups"] as List<*>).size)
        assertEquals(2L,report(30)["requests"])
        assertThrows(IllegalArgumentException::class.java) { report(3) }
        assertThrows(IllegalArgumentException::class.java) { profiles.usageSummary(id,rev,"earlier",1) }
        assertThrows(IllegalArgumentException::class.java) { profiles.usageSummary(id,"earlier",edit,1) }
        assertEquals(entry,profiles.list().single())
        profiles.remove(id,edit)
        profiles.recordUsage(id,rev,"lab/A","CODEX",result)
        assertFalse(files.data.keys.any { it.startsWith("channel_usage_") })
    }

    @Test fun damagedCiphertextIsNeitherZeroNorOverwritten(): Unit = runBlocking {
        val id = profiles.saveFromEditor(form,false)
        val row = profiles.get(id)
        val rev = row.getString("revision")
        val edit = ChannelAccess.editRevision(row)
        profiles.recordUsage(id,rev,"lab/A","CODEX",result)
        val key = files.data.keys.single { it.startsWith("channel_usage_") }
        val saved = files.getString(key)!!
        assertFalse(saved.contains("lab/A"))
        files.putString(key,"broken")
        assertNull(vault.get(key))
        assertEquals(true,profiles.usageSummary(id,rev,edit,7)["damaged"])
        assertThrows(IllegalStateException::class.java) {
            runBlocking { profiles.recordUsage(id,rev,"lab/A","CODEX",result) }
        }
        assertEquals("broken",files.getString(key))
        files.putString(key,saved)
        assertEquals(1L,profiles.usageSummary(id,rev,edit,7)["requests"])
    }

    @Test fun temporaryEmptyCatalogRetainsUsageButRejectsStaleResults(): Unit = runBlocking {
        val id = "deepseek-" + "c".repeat(32)
        val catalog = mapOf("lab/A" to "A")
        fun report(): Long {
            val row = profiles.get(id)
            return profiles.usageSummary(id, row.getString("revision"), ChannelAccess.editRevision(row), 1)["requests"] as Long
        }
        profiles.deepSeek(id, catalog)
        val old = profiles.get(id).getString("revision")
        profiles.recordUsage(id, old, "lab/A", "CODEX", result)
        assertEquals(1L, report())
        profiles.deepSeek(id, emptyMap(), "暂无可用模型")
        profiles.deepSeek(id, catalog)
        profiles.recordUsage(id, old, "lab/A", "CODEX", result)
        assertEquals(1L, report())
        profiles.recordUsage(id, profiles.get(id).getString("revision"), "lab/A", "CODEX", result)
        assertEquals(2L, report())
        profiles.deepSeek(id, catalog, renewed = true)
        assertEquals(0L, report())
    }
}
