package com.tanuki.host

import java.io.Closeable
import org.junit.Assert.*
import org.junit.Test

class HostDirectoryTest {
    private class Pool : Closeable {
        var closed = 0
        var running = false
        val messages = mutableListOf<String>()
        override fun close() { closed++ }
    }

    private val phone = HostKey.Phone
    private fun remote(n: Int, who: String = "one") = HostKey.ssh(n, "remote:desktop:22:$who:9527", "SHA256:fixture-$who")
    private val pools = HostDirectory<Pool> { Pool() }

    @Test fun switchingDoesNotCloseOtherPoolsOrRerouteMessages() {
        val a = remote(1)
        val b = remote(2, "two")
        pools.reconcile(listOf(phone, a, b))
        val owners = listOf(phone, a, b).map { pools.require(it).apply { running = true } }
        val pages = listOf(phone, a, b).mapIndexed { i, key ->
            pools.select(key).also { page ->
                assertTrue(pools.current(page))
                pools.require(key).messages.add("任务$i")
            }
        }
        val again = pools.select(a)
        assertNotSame(again, pages[1])
        assertFalse(pools.current(pages[1]))
        assertTrue(pools.current(again))
        assertEquals(listOf("任务0", "任务1", "任务2"), owners.map { it.messages.single() })
        assertTrue(owners.all { it.running && it.closed == 0 })
        assertSame(owners[1], pools.require(a))
        pools.reconcile(listOf(phone, a))
        assertEquals(listOf(0, 0, 1), owners.map { it.closed })
        assertTrue(pools.current(again))
        pools.close()
        pools.close()
        assertTrue(owners.all { it.closed == 1 })
        assertFalse(pools.current(again))
    }

    @Test fun disconnectedHostDoesNotSelectPhoneUntilExplicitlyPublished() {
        val old = remote(1)
        val replacement = remote(3)
        pools.reconcile(listOf(phone, old))
        val page = pools.select(old)
        val prior = pools.require(old)
        pools.reconcile(listOf(phone, replacement))
        assertFalse(pools.current(page))
        assertEquals(1, prior.closed)
        assertEquals(old.archive, replacement.archive)
        assertNotEquals(old, replacement)
        assertNotSame(prior, pools.require(replacement))
        assertThrows(IllegalStateException::class.java) { pools.select(old) }
        assertFalse(pools.current(page))
        assertTrue(pools.current(pools.select(phone)))
    }

    @Test fun validationIsAtomicAndProfileNamesDoNotDefineIdentity() {
        val old = remote(2)
        val different = remote(2, "another")
        assertNotEquals(old.archive, different.archive)
        pools.reconcile(listOf(phone, old))
        val oldPool = pools.require(old)
        val before = pools.select(old)
        assertThrows(IllegalArgumentException::class.java) { pools.reconcile(listOf(phone, old, different)) }
        assertThrows(IllegalArgumentException::class.java) { pools.reconcile(listOf(phone, old, remote(9))) }
        assertEquals(0, oldPool.closed)
        assertTrue(pools.current(before))
        assertFalse(old.toString().contains("fixture"))
    }
}
