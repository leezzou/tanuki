// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import com.tanuki.host.net.HostWireFixture.DEVICE
import com.tanuki.host.net.HostWireFixture.HOST
import com.tanuki.host.net.HostWireFixture.credential
import com.tanuki.host.net.HostWireFixture.failure
import com.tanuki.host.net.HostWireFixture.secret
import com.tanuki.runtime.AesGcmSecretVault
import com.tanuki.runtime.SecretVault
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HostVaultTest {
    @Rule @JvmField val temp = TemporaryFolder()
    private val key = newKey()
    private val original = credential()
    private val other = credential(hostId = UUID.randomUUID().toString(), deviceId = UUID.randomUUID().toString())

    private fun newKey() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private fun open(key: SecretKey = this.key): HostVault =
        EncryptedHostVault({ temp.root }) { backing -> AesGcmSecretVault(key, backing) }

    private fun file(): File = temp.root.listFiles()!!.single { it.length() > 0 }

    @Test fun restartAndRemovalKeepTheOtherPairedComputerReadable() = runBlocking {
        val vault = open()
        assertTrue(vault.read().isEmpty())
        vault.write(listOf(original, other))
        val ciphertext = file().readText()
        assertFalse(listOf(secret, original.label, original.cwd, HOST, DEVICE, original.fingerprint)
            .any { it in ciphertext })
        val loaded = open().read()
        assertEquals(listOf(original.hostId, other.hostId), loaded.map { it.hostId })
        assertEquals(listOf(original.deviceId, other.deviceId), loaded.map { it.deviceId })
        assertEquals(original.permissions, loaded.first().permissions)
        val header = ByteArrayOutputStream()
        loaded.last().writeAuthorization(header)
        assertTrue(header.toString("US-ASCII") == "Authorization: Bearer ${other.deviceId}.$secret\r\n")
        vault.write(loaded.filterNot { it.hostId == original.hostId })
        assertEquals(listOf(other.hostId), open().read().map { it.hostId })
        vault.write(emptyList())
        assertTrue(open().read().isEmpty())
    }

    @Test fun duplicateIdentifiersAndStaleKeysCannotReplaceThePreviousSnapshot() = runBlocking {
        val previous = listOf(original, other)
        val vault = open()
        vault.write(previous)
        val saved = file().readBytes()
        for (duplicate in listOf(credential(deviceId = UUID.randomUUID().toString()),
            credential(hostId = UUID.randomUUID().toString()), original)) {
            failure("conflict") { vault.write(previous + duplicate) }
            assertArrayEquals(saved, file().readBytes())
        }
        val wrong = open(newKey())
        failure("storage") { wrong.read() }
        failure("storage") { wrong.write(emptyList()) }
        assertArrayEquals(saved, file().readBytes())
        assertEquals(2, open().read().size)
    }

    @Test fun malformedPreviousFilesAreNeverTreatedAsAnEmptyVault() = runBlocking {
        val vault = open()
        vault.write(listOf(original))
        val file = file()
        for (corrupt in listOf(byteArrayOf(), "sensitive-fixture".toByteArray(),
            ByteArray(2 * 1024 * 1024 + 1))) {
            file.writeBytes(corrupt)
            failure("storage") { vault.read() }
            failure("storage") { vault.write(listOf(other)) }
            assertArrayEquals(corrupt, file.readBytes())
        }
    }

    @Test fun encryptionFailureOrCancelledSaveLeaveOriginalBytesIntact() = runBlocking {
        open().write(listOf(original))
        val saved = file().readBytes()
        val sealed = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        fun wrapped(fail: Boolean): HostVault = EncryptedHostVault({ temp.root }) { backing ->
            val cipher = AesGcmSecretVault(key, backing)
            object : SecretVault by cipher {
                override fun put(name: String, value: String) {
                    cipher.put(name, value)
                    if (fail) error("sensitive-fixture")
                    sealed.complete(Unit)
                    check(release.await(4, TimeUnit.SECONDS))
                }
            }
        }
        failure("storage") { wrapped(true).write(listOf(other)) }
        assertArrayEquals(saved, file().readBytes())
        val write = launch { wrapped(false).write(listOf(other)) }
        try {
            withTimeout(3000) { sealed.await() }
            write.cancel()
        } finally {
            release.countDown()
            write.cancelAndJoin()
        }
        assertArrayEquals(saved, file().readBytes())
        assertEquals(original.hostId, open().read().single().hostId)
        assertTrue(temp.root.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test fun vaultDoesNotAccessTheStorageDirectoryOnTheCallerThread() = runBlocking {
        val caller = Thread.currentThread()
        val vault = EncryptedHostVault({
            assertTrue(Thread.currentThread() !== caller)
            temp.root
        }) { backing -> AesGcmSecretVault(key, backing) }
        vault.write(listOf(original))
        assertEquals(HOST, vault.read().single().hostId)
    }

    @Test fun explicitRemovalIsRequiredBeforeRebindingAnExistingIdentity() = runBlocking {
        val vault = open()
        vault.write(listOf(original))
        val saved = file().readBytes()
        val replacement = credential(deviceId = UUID.randomUUID().toString())
        for (mismatch in listOf(replacement, credential(hostId = UUID.randomUUID().toString()),
            credential(port = 1234), credential(agents = listOf("PI")))) {
            failure("conflict") { vault.write(listOf(mismatch)) }
            assertArrayEquals(saved, file().readBytes())
        }
        vault.write(emptyList())
        vault.write(listOf(replacement))
        assertEquals(replacement.deviceId, open().read().single().deviceId)
    }

    @Test fun verifiedMoveOnlyChangesTheExpectedEndpointAndRejectsStaleMoves() = runBlocking {
        val vault = open()
        vault.write(listOf(original, other))
        val stale = open()
        stale.read()
        val destination = DesktopAddress.parse("192.0.2.27:3030")
        val moved = original.atAddress(destination)
        failure("conflict") { vault.write(listOf(moved, other)) }
        vault.replaceAddress(original, destination)
        val loaded = open().read()
        assertTrue(loaded.first().sameBinding(moved))
        assertTrue(loaded.last().sameBinding(other))
        val saved = file().readBytes()
        val next = DesktopAddress.parse("192.0.2.27:4040")
        failure("stale") { vault.replaceAddress(original, next) }
        failure("stale") { stale.write(listOf(other)) }
        failure("stale") { open().replaceAddress(credential(agents = listOf("PI")).atAddress(destination), next) }
        assertArrayEquals(saved, file().readBytes())
        vault.replaceAddress(loaded.first(), next)
        assertTrue(open().read().first().sameBinding(original.atAddress(next)))
    }

    @Test fun staleReadersCannotDropAComputerAddedByAnotherInstance() = runBlocking {
        val first = open()
        val second = open()
        first.write(listOf(original))
        assertEquals(HOST, second.read().single().hostId)
        first.write(listOf(original, other))
        val saved = file().readBytes()
        failure("stale") { second.write(emptyList()) }
        assertArrayEquals(saved, file().readBytes())
        val current = second.read()
        second.write(current.filterNot { it.deviceId == DEVICE })
        assertEquals(other.hostId, first.read().single().hostId)
    }

    @Test fun rejectsSnapshotsThatTheConnectionManagerCannotRestore() = runBlocking {
        val vault = open()
        val devices = List(17) {
            credential(hostId = UUID.randomUUID().toString(), deviceId = UUID.randomUUID().toString())
        }
        vault.write(devices.take(16))
        val saved = file().readBytes()
        failure("capacity") { vault.write(devices) }
        assertArrayEquals(saved, file().readBytes())
        assertEquals(16, vault.read().size)
    }
}
