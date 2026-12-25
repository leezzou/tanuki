package com.tanuki.runtime

import org.junit.Assert.*
import org.junit.Test

class SupervisorProtocolTest {
    private val identity = "TANUKI_IDENTITY pid=321 ppid=111 uid=10512 euid=10512 gid=10512 pgid=321"
    private val denied = "DOUYA_ROOT_V1 denied"
    private val ready = "DOUYA_ROOT_V1 ready 777"

    @Test fun fastDenialDoesNotDependOnAReadableProcessStartTime() {
        for (second in listOf(denied, "DOUYA_ROOT_V1 disconnect")) {
            val protocol = SupervisorProtocol(111, 10512)
            assertEquals(SupervisorFrame.Owner(321), protocol.accept(identity))
            assertSame(SupervisorFrame.Denied, protocol.accept(second))
            assertNull(protocol.accept(second))
        }
    }

    @Test fun invalidIdentityOrLaterAgentOutputCannotAffectTheGrant() {
        for (first in listOf("untrusted", identity + " uid=10512", identity.replace("321", "1"),
            identity.replace("pgid=321", "pgid=111"), identity.replace("ppid=111", "ppid=112"),
            identity.replace("euid=10512", "euid=0"), identity.replace(" uid=10512", " uid=10513"))) {
            val protocol = SupervisorProtocol(111, 10512)
            assertNull(protocol.accept(first))
            assertNull(protocol.accept(identity))
            assertNull(protocol.accept(denied))
        }
        for (second in listOf("DOUYA_ROOT_V1 stage 14", denied + " extra", "", identity, ready)) {
            val protocol = SupervisorProtocol(111, 10512)
            assertNotNull(protocol.accept(identity))
            if (second == ready) assertEquals(SupervisorFrame.Ready(777), protocol.accept(second))
            else assertNull(protocol.accept(second))
            assertNull(protocol.accept(denied))
            assertNull(protocol.accept(identity))
            assertNull(protocol.accept("DOUYA_ROOT_V1 disconnect"))
        }
    }

    @Test fun timeoutOfAConfirmedPendingRequestEndsThisAttemptOnly() {
        val protocol = SupervisorProtocol(111, 10512)
        val root = RootSession().apply { complete(RootKernel(8179)) }
        val grant = root.kernel!!
        assertFalse(protocol.abandonPendingRequest())
        assertNotNull(protocol.accept(identity))
        if (protocol.abandonPendingRequest()) assertTrue(root.lost(grant))
        assertFalse(root.allowed)
        assertFalse(protocol.abandonPendingRequest())
        assertNull(protocol.accept(ready))
        root.complete(RootKernel(8179))
        assertFalse(root.lost(grant))
        assertTrue(root.allowed)
    }

    @Test fun timeoutAfterReadyOrStageFailureCannotMasqueradeAsARevocation() {
        for (line in listOf(ready, "DOUYA_ROOT_V1 stage 14", denied, "unexpected")) {
            val protocol = SupervisorProtocol(111, 10512)
            protocol.accept(identity)
            protocol.accept(line)
            assertFalse(protocol.abandonPendingRequest())
            assertNull(protocol.accept(denied))
        }
        val bad = SupervisorProtocol(111, 10512)
        bad.accept("no owner")
        assertFalse(bad.abandonPendingRequest())
    }

    @Test fun staleNotificationCannotCancelANewGrantWithTheSameCapabilities() {
        val session = RootSession()
        val old = RootKernel(8179)
        val fresh = RootKernel(8179)
        session.complete(old)
        session.disable()
        session.complete(fresh)
        assertFalse(session.lost(old))
        assertTrue(session.allowed)
        assertTrue(session.lost(fresh))
        assertFalse(session.lost(fresh))
        assertEquals(RootSession.Status.REVOKED, session.status)
        assertFalse(session.allowed)
    }
}
