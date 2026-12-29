// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ChannelUsageLedgerTest {
    private class Memory : SecretVault {
        val rows = mutableMapOf<String,String>()
        var unavailable = false
        @Synchronized override fun get(name: String): String? {
            if (unavailable) error("private-synthetic-path")
            return rows[name].also { Thread.yield() }
        }
        @Synchronized override fun put(name: String, value: String) {
            check(name.matches(Regex("[a-z0-9_-]{1,160}")))
            rows[name] = value
        }
        @Synchronized override fun remove(name: String) { rows.remove(name) }
    }

    private val vault = Memory()
    private val day = 86_400_000L
    private var time = 1000 * day
    private fun open() = ChannelUsageLedger(vault) { time }
    private val ledger = open()
    private val good = ChannelUsage(UsageOutcome.SUCCESS,200,false,7,3,10,1,2,4)
    private val id = "test-channel-007"
    private val revision = "test-connection-009"
    private fun add(
        usage: ChannelUsage = good, model: String = "deepseek/deepseek-flash", client: String = "CODEX",
        rev: String = revision, channel: String = id
    ) = ledger.record(channel,rev,model,client,usage)
    private fun read(days: Int = 30, rev: String = revision, channel: String = id) = open().summary(channel,rev,days)
    private fun groups() = (read()["groups"] as List<*>).map { it as Map<*,*> }

    @Test fun knownZeroPartialCountsAndLatestNonCancelledHealth() {
        val empty = read()
        assertEquals(0L,empty["requests"])
        assertNull(empty["inputTokens"])
        assertNull(empty["lastOutcome"])
        assertNull(empty["health"])
        add(good.copy(inputTokens = 0,outputTokens = null,totalTokens = null))
        assertEquals(0L,read()["inputTokens"])
        assertNull(read()["outputTokens"])
        time++
        add(ChannelUsage(UsageOutcome.FORBIDDEN,403,false,outputTokens = 5))
        time++
        add(ChannelUsage(UsageOutcome.CANCELLED,null,false,2,1,3))
        val actual = read()
        for ((name,value) in mapOf("requests" to 3L,"success" to 1L,"failed" to 1L,"cancelled" to 1L,
            "inputTokens" to 2L,"outputTokens" to 6L,"totalTokens" to 3L,
            "inputMissing" to 1L,"outputMissing" to 1L,"totalMissing" to 2L)) {
            assertEquals(name,value,actual[name])
        }
        assertEquals("CANCELLED",actual["lastOutcome"])
        assertNull(actual["lastStatus"])
        assertEquals(time,actual["lastAt"])
        assertEquals("FORBIDDEN",actual["health"])
        assertEquals(403,actual["healthStatus"])
        assertEquals(time-1,actual["healthAt"])
        assertEquals(false,actual["damaged"])
        assertEquals(false,actual["truncated"])
        assertEquals(false,actual["overflow"])
        assertEquals(3L,groups().single()["requests"])
    }

    @Test fun separateModelsAssistantsAndTestTrafficWithoutDoubleCountingDetails() {
        add()
        time++
        add(client = "CLAUDE")
        time++
        add(model = "custom/model@1:fast")
        time++
        add(good.copy(test = true))
        time++
        add(client = "PROBE")
        val actual = read()
        assertEquals(5L,actual["requests"])
        assertEquals(2L,actual["tests"])
        assertEquals(35L,actual["inputTokens"])
        assertEquals(15L,actual["outputTokens"])
        assertEquals(50L,actual["totalTokens"])
        assertEquals(true,actual["lastTest"])
        assertEquals(true,actual["healthTest"])
        val entries = groups()
        assertEquals(listOf("PROBE","CODEX","CODEX","CLAUDE","CODEX"),entries.map { it["client"] })
        assertEquals(listOf(true,true,false,false,false),entries.map { it["test"] })
        assertEquals("custom/model@1:fast",entries[2]["model"])
        assertTrue(entries.all { it["requests"] == 1L && it["totalTokens"] == 10L })
        assertFalse(actual.keys.any { it.contains("balance",ignoreCase = true) })
    }

    @Test fun utcCalendarWindowsPruneAndDeleteExpiredStorage() {
        val today = time
        for (offset in listOf(30,29,7,6,1,0)) {
            time = today - day * offset
            add()
        }
        assertEquals(1L,read(1)["requests"])
        assertEquals(3L,read(7)["requests"])
        assertEquals(5L,read(30)["requests"])
        time = today + day - 1
        assertEquals(1L,read(1)["requests"])
        time++
        assertEquals(0L,read(1)["requests"])
        assertEquals(2L,read(7)["requests"])
        assertEquals(4L,read(30)["requests"])
        time = today + day * 30
        assertEquals(0L,read()["requests"])
        assertTrue(vault.rows.isEmpty())
    }

    @Test fun perChannelRevisionClearAndForgetAreIndependent() {
        add()
        add(rev = "rotated")
        add(rev = "rotated")
        add(channel = "other")
        assertEquals(2,vault.rows.size)
        assertEquals(1L,read()["requests"])
        assertEquals(2L,read(rev = "rotated")["requests"])
        open().clear(id,revision)
        assertEquals(0L,read()["requests"])
        assertEquals(2L,read(rev = "rotated")["requests"])
        open().forget(id)
        assertEquals(1,vault.rows.size)
        assertEquals(0L,read(rev = "rotated")["requests"])
        assertEquals(1L,read(channel = "other")["requests"])
        open().clear("other",revision)
        assertTrue(vault.rows.isEmpty())
    }

    @Test fun overflowDoesNotWrapOrInvalidateOtherFields() {
        val huge = good.copy(inputTokens = Long.MAX_VALUE,outputTokens = 0,totalTokens = Long.MAX_VALUE)
        add(huge)
        assertEquals(Long.MAX_VALUE,read()["totalTokens"])
        time += day
        add()
        assertNull(read()["inputTokens"])
        assertNull(read()["totalTokens"])
        assertEquals(true,read()["overflow"])
        assertEquals(0L,read()["inputMissing"])
        assertEquals(3L,read()["outputTokens"])
        assertEquals(10L,read(1)["totalTokens"])
        add(huge)
        assertEquals(true,read(1)["overflow"])
        assertNull(groups().single()["totalTokens"])
        assertEquals(3L,read()["requests"])
    }

    @Test fun highCardinalityPreservesDailyTotalsAndBoundsProjection() {
        repeat(274) {
            time++
            add(model = "m" + it.toString().padStart(179,'0'))
        }
        assertEquals(274L,read()["requests"])
        assertEquals(2740L,read()["totalTokens"])
        assertEquals(true,read()["truncated"])
        val rows = groups()
        assertEquals(64,rows.size)
        assertEquals(time,rows.first()["lastAt"])
        assertTrue(vault.rows.values.single().length <= 160 * 1024)
        time += day
        add()
        assertEquals(false,read(1)["truncated"])
        assertEquals(true,read(7)["truncated"])
    }

    @Test fun damagedOrWrongChannelPayloadFailsClosedWithoutOverwritingOtherData() {
        add()
        val key = vault.rows.keys.single()
        val original = vault.rows.getValue(key)
        val changed = Base64.getDecoder().decode(original)
        val plain = String(changed,Charsets.ISO_8859_1)
        assertFalse(id in plain || revision in plain || id in key)
        changed[changed.lastIndex] = (changed.last().toInt() xor 1).toByte()
        add(channel = "other")
        val other = vault.rows.values.last()
        for (bad in listOf("private-synthetic-path", "X".repeat(164000),other,Base64.getEncoder().encodeToString(changed))) {
            vault.rows[key] = bad
            val result = read()
            assertEquals(true,result["damaged"])
            assertNull(result["totalTokens"])
            assertEquals(0L,result["requests"])
            assertFalse("private-synthetic-path" in result.toString())
            assertThrows(IllegalStateException::class.java) { add() }
            assertThrows(IllegalStateException::class.java) { open().clear(id,revision) }
            assertEquals(bad,vault.rows[key])
        }
        vault.unavailable = true
        assertEquals(true,read()["damaged"])
        val error = assertThrows(IllegalStateException::class.java) { add() }
        assertNull(error.cause)
        assertFalse("private-synthetic-path" in error.toString())
        ledger.forget(id)
        assertFalse(key in vault.rows)
    }

    @Test fun rejectUnexpectedFieldsAndInvalidWindowsBeforeStorage() {
        for (bad in listOf("", "https://example.invalid/a", "a/../b", "model\nvalue", "m".repeat(181),
            "token:fixture", "provider/sk-synthetic-only")) {
            assertThrows(IllegalArgumentException::class.java) { add(model = bad) }
        }
        for (name in listOf("", "dsh", "unknown", "codex")) {
            assertThrows(IllegalArgumentException::class.java) { add(client = name) }
        }
        for (days in listOf(-1,0,2,31,Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { read(days) }
        }
        assertThrows(IllegalArgumentException::class.java) { add(rev = "") }
        assertThrows(IllegalArgumentException::class.java) { add(channel = "bad\nrow") }
        assertThrows(IllegalArgumentException::class.java) { add(good.copy(inputTokens = -1L)) }
        assertThrows(IllegalArgumentException::class.java) { add(good.copy(httpStatus = 999)) }
        assertTrue(vault.rows.isEmpty())
    }

    @Test fun rotatedVersionsKeepTheirOwnTruncationMarkerAndCanBeCleared() {
        repeat(129) {
            time++
            add(rev = "v$it")
        }
        assertEquals(0L,read(rev = "v0")["requests"])
        assertEquals(true,read(rev = "v0")["truncated"])
        assertEquals(false,read(rev = "v128")["truncated"])
        assertEquals(1L,read(rev = "v128")["requests"])
        ledger.clear(id,"v0")
        assertEquals(false,read(rev = "v0")["truncated"])
        assertEquals(1L,read(rev = "v128")["requests"])
    }

    @Test fun excessiveRotationsCannotSilentlyClaimAnUntrackedVersionHadZeroUse() {
        repeat(260) {
            time++
            add(rev = "r$it")
        }
        assertEquals(true,read(rev = "r0")["truncated"])
        assertEquals(false,read(rev = "r259")["truncated"])
        time += day * 30
        assertEquals(false,read(rev = "r0")["truncated"])
        assertTrue(vault.rows.isEmpty())
    }

    @Test fun cancellationAloneDoesNotClaimModelHealthOrRepairEarlierFailure() {
        add(ChannelUsage(UsageOutcome.CANCELLED,null,true))
        assertNull(read()["health"])
        assertEquals(0L,read()["failed"])
        assertEquals(1L,read()["tests"])
        add(ChannelUsage(UsageOutcome.AUTH,401,false))
        add(ChannelUsage(UsageOutcome.CANCELLED,200,true))
        assertEquals("AUTH",read()["health"])
        assertEquals(401,read()["healthStatus"])
        assertEquals(false,read()["healthTest"])
        assertEquals("CANCELLED",read()["lastOutcome"])
        assertEquals(3L,read()["totalMissing"])
    }

    @Test fun concurrentInstancesPublishEachRequestExactlyOnce() {
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val jobs = List(8) {
                pool.submit {
                    val other = open()
                    start.await()
                    repeat(40) { other.record(id,revision,"m","CODEX",good) }
                }
            }
            start.countDown()
            jobs.forEach { it.get(20,TimeUnit.SECONDS) }
        } finally { pool.shutdownNow() }
        assertEquals(320L,read()["requests"])
        assertEquals(3200L,groups().single()["totalTokens"])
        assertEquals(false,read()["truncated"])
    }
}
