package com.tanuki.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class UbuntuInstallTest {
    private val identity = RuntimeCatalog.ubuntu.first().let { "${it.version} ${it.sha256}" }
    private val mib = 1024L * 1024

    private fun fixture(block: suspend (File, File, File) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("douya-ubuntu").toFile()
        try { block(root, File(root, ".base-uncommitted"), File(root, ".base-verified")) }
        finally { root.deleteRecursively() }
    }

    @Test fun interruptedAfterExtractionNeedsOnlyWorkingSpace() = fixture { root, pending, verified ->
        pending.writeText(identity)
        val origin = Files.createLink(File(root, "original").toPath(), pending.toPath())
        var finishes = 0
        assertTrue(resumeUbuntuBase(root, 700 * mib) {
            assertTrue(pending.isFile)
            assertFalse(verified.exists())
            finishes++
        })
        assertEquals(1, finishes)
        assertFalse(pending.exists())
        assertEquals(identity, verified.readText())
        assertTrue("只重命名完整标记，不能另写一个可能被截断的标记", Files.isSameFile(origin, verified.toPath()))
        assertTrue(resumeUbuntuBase(root, 700 * mib) { fail("已完成的提交不能再执行") })
    }

    @Test fun interruptedFinalizationRemainsPendingAndCanBeRetried() = fixture { root, pending, verified ->
        pending.writeText(identity)
        val stop = runCatching { resumeUbuntuBase(root, 2048 * mib) { throw CancellationException() } }
        assertTrue(stop.exceptionOrNull() is CancellationException)
        assertEquals(identity, pending.readText())
        assertFalse(verified.exists())
        assertTrue(resumeUbuntuBase(root, 2048 * mib) {})
        assertEquals(identity, verified.readText())
    }

    @Test fun aCompetingMarkerAppearingDuringFinalizationCannotBeReplaced() = fixture { root, pending, verified ->
        pending.writeText(identity)
        val failed = runCatching {
            resumeUbuntuBase(root, 2048 * mib) { verified.writeText("other") }
        }
        assertTrue(failed.exceptionOrNull() is IllegalStateException)
        assertEquals("other", verified.readText())
        assertEquals(identity, pending.readText())
    }

    @Test fun unknownOrChangedIdentityCannotBePublished() = fixture { root, pending, verified ->
        pending.writeText("unknown")
        assertTrue(runCatching { resumeUbuntuBase(root, 2048 * mib) { fail() } }.exceptionOrNull() is IllegalStateException)
        assertFalse(verified.exists())
        pending.writeText(identity)
        assertTrue(runCatching {
            resumeUbuntuBase(root, 2048 * mib) { pending.writeText("changed") }
        }.exceptionOrNull() is IllegalStateException)
        assertFalse(verified.exists())
        assertEquals("changed", pending.readText())
    }

    @Test fun redirectedOrConflictingMarkersAreNotConsumed() = fixture { root, pending, verified ->
        val other = File(root, "other").apply { writeText(identity) }
        Files.createSymbolicLink(pending.toPath(), other.toPath())
        assertTrue(runCatching { resumeUbuntuBase(root, 2048 * mib) {} }.exceptionOrNull() is IllegalStateException)
        assertFalse(verified.exists())
        Files.delete(pending.toPath())
        pending.writeText(identity)
        verified.writeText("older-unknown-install")
        assertTrue(runCatching { resumeUbuntuBase(root, 2048 * mib) {} }.exceptionOrNull() is IllegalStateException)
        assertEquals("older-unknown-install", verified.readText())
        assertEquals(identity, pending.readText())
    }

    @Test fun freshOrCriticallyLowStorageStillFailsBeforeAnyWork() = fixture { root, pending, verified ->
        assertTrue(runCatching { resumeUbuntuBase(root, 700 * mib) { fail() } }.exceptionOrNull() is IllegalStateException)
        assertFalse(resumeUbuntuBase(root, 1536 * mib) { fail() })
        pending.writeText(identity)
        assertTrue(runCatching { resumeUbuntuBase(root, 64 * mib) { fail() } }.exceptionOrNull() is IllegalStateException)
        assertEquals(identity, pending.readText())
        assertFalse(verified.exists())
    }
}
