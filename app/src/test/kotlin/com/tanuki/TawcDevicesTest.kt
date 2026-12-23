package com.tanuki

import com.tanuki.runtime.TawcDevices
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Paths

class TawcDevicesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun everyLaunchCanReopenTheSameViewAndFillMissingEntries() {
        val base = temporary.root
        val dev = TawcDevices.directory(base).toPath()
        TawcDevices.prepare(base)
        Files.delete(dev.resolve("ptmx"))
        TawcDevices.prepare(base)
        assertTrue(Files.isDirectory(dev.resolve("shm"), NOFOLLOW_LINKS))
        for ((name, target) in mapOf(
            "null" to "/dev/null", "random" to "/dev/urandom", "ptmx" to "/dev/ptmx", "pts" to "/dev/pts",
            "fd" to "/proc/self/fd", "stdin" to "/proc/self/fd/0", "stdout" to "/proc/self/fd/1",
            "stderr" to "/proc/self/fd/2"
        )) assertEquals(Paths.get(target), Files.readSymbolicLink(dev.resolve(name)))
    }

    @Test fun neverCreatesDeviceLinksThroughRedirectedDirectory() {
        val base = temporary.root
        val other = temporary.newFolder().toPath()
        Files.createSymbolicLink(TawcDevices.directory(base).toPath(), other)
        assertThrows(IllegalStateException::class.java) { TawcDevices.prepare(base) }
        assertTrue(other.toFile().list()!!.isEmpty())
    }

    @Test fun neverOverwritesForeignEntriesOrFollowsShmLink() {
        val base = temporary.root
        val dev = Files.createDirectory(TawcDevices.directory(base).toPath())
        val file = dev.resolve("null").toFile().apply { writeText("test") }
        assertThrows(IllegalStateException::class.java) { TawcDevices.prepare(base) }
        assertEquals("test", file.readText())
        Files.delete(file.toPath())
        Files.deleteIfExists(dev.resolve("shm"))
        Files.createSymbolicLink(dev.resolve("shm"), base.toPath())
        assertThrows(IllegalStateException::class.java) { TawcDevices.prepare(base) }
    }
}
