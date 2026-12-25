package com.tanuki

import com.tanuki.runtime.*
import org.junit.Assert.*
import org.junit.Test

class QuickComputerTest {
    @Test fun simpleAddressesAndPastedLoginCommands() {
        for (text in listOf("mei@example.org:2200","ssh://mei@example.org:2200",
            "ssh -p 2200 mei@example.org","ssh mei@example.org -p 2200")) {
            val target = requireNotNull(ComputerTarget.parse(text))
            assertEquals("example.org",target.host)
            assertEquals("mei",target.user)
            assertEquals(2200,target.port)
        }
        assertEquals("build",ComputerTarget.parse("ssh build@192.168.10.5")?.user)
        assertEquals(22,ComputerTarget.parse("192.168.10.5")?.port)
        assertEquals("2001:db8::2",ComputerTarget.parse("[2001:db8::2]:3300")?.host)
        assertEquals(3300,ComputerTarget.parse("[2001:db8::2]:3300")?.port)
        assertEquals(22,ComputerTarget.parse("2001:db8::2")?.port)
        assertEquals("alice",ComputerTarget.parse("alice@mac")?.user)
    }

    @Test fun addressKeepsPortAndScopeWhenUserEditsAccount() {
        for ((input, expected) in listOf(
            "ssh name@example.net\r\n" to "example.net",
            "ssh -p 2022 user@192.168.1.22" to "192.168.1.22:2022",
            "user@[2001:db8::3]:2200" to "[2001:db8::3]:2200"
        )) {
            val target = requireNotNull(ComputerTarget.parse(input))
            assertEquals(expected, target.address)
            val editable = requireNotNull(ComputerTarget.parse(target.address))
            assertNull(editable.user)
            assertEquals(target.host, editable.host)
            assertEquals(target.port, editable.port)
        }
        assertNull(ComputerTarget.parse("ssh x@y\nssh z@d"))
    }

    @Test fun neverAcceptRawCommandsSecretsOrConflictingTargetFields() {
        for (bad in listOf("", "user:password@host", "https://host/path", "ssh -p 20 x@y:22", "ssh -p 29 -p 20 x@y",
            "ssh -i key x@y","x@host\ncmd","ssh host ls","x@a@b","user@host?foo","[::1]:70000","[::1]abc",
            "ftp://example.com","x@y:0","a@","@local","-option", "x@a;pwd","a\\b","ssh:////","ssh://u:p@a","ssh://me@host#secret")) {
            assertNull(bad,ComputerTarget.parse(bad))
        }
    }

    @Test fun directConnectionNeverStartsOrInstallsDsh() {
        val hello=requireNotNull(ComputerTarget.parse("ssh -p 5022 mei@desk"))
        val config=hello.config("mei",RemoteAuthType.PASSWORD,"fixture","discard","discard")
        assertNull(config.validationError())
        assertTrue(config.sshOnly)
        assertFalse(config.installLatest || config.managed)
        assertTrue(config.token.isEmpty() && config.privateKey.isEmpty() && config.passphrase.isEmpty())
        assertEquals(5022,config.sshPort)
        assertFalse("fixture" in config.toString())
        val byKey=hello.config("mei",RemoteAuthType.PRIVATE_KEY,"discard","fixture","pass")
        assertEquals("",byKey.password)
        assertEquals("fixture",byKey.privateKey)
        assertThrows(IllegalArgumentException::class.java) {
            hello.config("other",RemoteAuthType.PASSWORD,"fixture","","")
        }
    }
}
