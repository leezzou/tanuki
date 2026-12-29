package com.tanuki.relay

import org.junit.Assert.*
import org.junit.Test

class ComputerCodeTest {
    private val synthetic = ByteArray(32) { it.toByte() }.encoded()
    private val ssh = "tanuki-relay://v1?relay=relay.example.test%3A8443" +
        "&room=ICEiIyQlJicoKSorLC0uLw&token=$synthetic&host=303132333435363738393a3b3c3d3e3f"
    private val remote = "https://synthetic.invalid/pair#v1.$synthetic"
    private val desktop = "dshgo://pair?v=1&n=Lab&k=$synthetic&s=ICEiIyQlJicoKSorLC0uLw&a=192.168.1.9%3A8245"

    @Test fun recoveryTakesOnlyTheOriginalHostProtocol() {
        val fixture = com.tanuki.host.net.HostWireFixture
        val link = fixture.link("192.0.2.8", 4040)
        assertEquals(fixture.HOST, readRecoveryCode("  $link\n").invitation.hostId)
        for (text in listOf(ssh, remote, desktop, "ssh://test@192.0.2.8:22", "192.0.2.8:4040", link.dropLast(4))) {
            val error = assertThrows(PairProblem::class.java) { readRecoveryCode(text) }
            assertFalse(error.message.orEmpty().contains(synthetic))
            assertFalse(error.message.orEmpty().contains(fixture.pin))
        }
    }

    @Test fun threeFormatsNoNetworkOrPlaintextLogging() {
        assertEquals(ssh, (readComputerCode(ssh) as ComputerCode.Ssh).link)
        assertEquals("https://synthetic.invalid", (readComputerCode(remote) as ComputerCode.Remote).code.origin)
        val go = readComputerCode(desktop) as ComputerCode.Desktop
        go.link.use { assertEquals(listOf("192.168.1.9:8245"),it.addresses) }
        for (value in listOf(readComputerCode(ssh), readComputerCode(remote), go)) {
            assertFalse(value.toString().contains(synthetic))
        }
    }

    @Test fun pasteRoutesOnlyRecognizedPairingFormatsAndNeverTreatsThemAsAnAddress() {
        assertEquals(ssh, (readPastedComputerCode(ssh) as ComputerCode.Ssh).link)
        assertEquals("https://synthetic.invalid", (readPastedComputerCode(remote) as ComputerCode.Remote).code.origin)
        (readPastedComputerCode(desktop) as ComputerCode.Desktop).link.use {
            assertEquals(listOf("192.168.1.9:8245"), it.addresses)
        }
        for (text in listOf("file:///tmp/example", "http://external.invalid", "https://example.invalid/login",
            "https://user:synthetic@example.invalid", desktop.replace("192.168.1.9", "127.0.0.1"),
            remote + "?unsupported", ssh.dropLast(5), "$desktop\n$remote")) {
            val failure = runCatching { readPastedComputerCode(text) }.exceptionOrNull()
            assertTrue(failure is PairProblem)
            assertFalse(failure?.message.orEmpty().contains(synthetic))
        }
    }

    @Test fun malformedCodesAndArbitraryUrlsCannotBecomeConnections() {
        for (text in listOf("https://example.invalid", "ssh user@host", ssh.dropLast(4),
                desktop.replace("192.168.1.9","127.0.0.1"), remote + "#leak", "$remote\n$remote",
                "a".repeat(8200))) {
            val error = runCatching { readComputerCode(text) }.exceptionOrNull()
            assertTrue(error is PairProblem)
            assertFalse(error?.message.orEmpty().contains(synthetic))
        }
    }
}
