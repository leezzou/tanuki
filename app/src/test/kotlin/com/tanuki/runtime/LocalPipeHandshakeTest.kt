package com.tanuki.runtime

import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class LocalPipeHandshakeTest {
    private val identity = "TANUKI_IDENTITY pid=321 ppid=111 uid=10512 euid=10512 gid=10512 pgid=321"
    private val ready = "DOUYA_ROOT_V1 ready 777"
    private val denied = "DOUYA_ROOT_V1 denied"

    private fun consume(privileged: Boolean, vararg input: String): LocalPipeHandshake {
        val gate = LocalPipeHandshake(privileged)
        val protocol = SupervisorProtocol(111,10512)
        val bytes = ByteArrayInputStream((input.joinToString("\n")+"\n").toByteArray())
        AgentProcess.drain(bytes,privileged) { gate.observe(protocol.accept(it)) }
        gate.end()
        assertEquals(0,bytes.available())
        return gate
    }

    @Test fun ordinaryOwnerNeverWaitsForOrTrustsGuestLines() {
        consume(false,identity).await({ true },{ fail() })
        consume(false,identity,denied).await({ true },{ fail() })
        assertThrows(IllegalStateException::class.java) {
            consume(false,identity).await({ false },{ fail() })
        }
    }

    @Test fun rootRejectsMissingOwnerDenialDisconnectStageAndEarlyEof() {
        for (lines in listOf(listOf(identity),listOf(ready),listOf(identity,denied),
            listOf(identity,"DOUYA_ROOT_V1 disconnect"), listOf(identity,"DOUYA_ROOT_V1 stage 14"),
            listOf(identity,ready+" extra"),listOf(identity.replace("pgid=321","pgid=3"),ready))) {
            val gate = consume(true,*lines.toTypedArray())
            assertThrows(LaunchSelectionRequired::class.java) { gate.await({ true },{ fail() }) }
            gate.observe(SupervisorFrame.Ready(99))
            assertThrows(LaunchSelectionRequired::class.java) { gate.await({ true },{ fail() }) }
        }
    }

    @Test fun rootNeedsAnIdentifiedOwnerAndExactlyOneTrustedReady() {
        val entry = consume(true,identity,ready,"z".repeat(220_000),denied)
        entry.await({ true },{ fail() })
        assertThrows(LaunchSelectionRequired::class.java) {
            consume(true,identity,ready).await({ false },{ fail() })
        }
    }

    @Test fun ownerAndGuestTimeoutCannotBeRevivedByLateReplies() {
        for (first in listOf(false,true)) {
            val gate = LocalPipeHandshake(true)
            val protocol = SupervisorProtocol(111,10512)
            if (first) gate.observe(protocol.accept(identity))
            var timedOut = 0
            assertThrows(LaunchSelectionRequired::class.java) {
                gate.await({ true }, { if (protocol.abandonPendingRequest()) timedOut++ }, 15, 15)
            }
            assertEquals(if (first) 1 else 0,timedOut)
            gate.observe(protocol.accept(identity))
            gate.observe(protocol.accept(ready))
            assertThrows(LaunchSelectionRequired::class.java) { gate.await({ true },{ fail() }) }
        }
    }

    @Test fun ownerAloneDoesNotPublishAPrivilegedPipe() {
        val gate = LocalPipeHandshake(true)
        gate.observe(SupervisorFrame.Owner(3))
        val entered = CountDownLatch(1)
        val handedOff = CountDownLatch(1)
        val waiter = thread(isDaemon=true) {
            entered.countDown()
            gate.await({ true },{ fail() })
            handedOff.countDown()
        }
        try {
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            assertFalse(handedOff.await(35,TimeUnit.MILLISECONDS))
            gate.observe(SupervisorFrame.Ready(4))
            assertTrue(handedOff.await(2,TimeUnit.SECONDS))
        } finally {
            gate.end()
            waiter.join(1000)
        }
    }
}
