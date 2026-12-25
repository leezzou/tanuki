package com.tanuki.relay

import com.tanuki.runtime.ComputerTarget
import com.tanuki.runtime.RemoteAuthType
import org.junit.Assert.*
import org.junit.Test

/** 只解析合成连接信息。普通 SSH 地址不应取得中继或桌面配对的权限。 */
class DirectSshCodeTest {
    private fun direct(value: String) = (readComputerCode(value) as ComputerCode.DirectSsh).link

    @Test fun acceptsOnlyAddressAndLoginFieldsThenUsesTheOrdinaryLoginForm() {
        for (value in listOf(
            "ssh://guest@192.168.25.8:22", "ssh://build-user@10.0.0.2:2222",
            "ssh://user.name@172.16.0.1:1", "ssh://_dev@172.31.255.254:65535",
            "ssh://${"x".repeat(64)}@10.100.210.11:22"
        )) {
            assertEquals(value,direct(" $value\r\n"))
            val target=checkNotNull(ComputerTarget.parse(direct(value)))
            val config=target.config(checkNotNull(target.user),RemoteAuthType.PASSWORD,"","","")
            assertTrue(config.sshOnly)
            assertNull(config.relay)
            assertFalse(config.managed)
            assertTrue(config.password.isEmpty() && config.token.isEmpty() && config.privateKey.isEmpty())
            assertNotNull(config.validationError())
            assertFalse(readComputerCode(value).toString().contains(target.host))
        }
    }

    @Test fun noDnsCredentialsOrActiveCommandsInDirectCode() {
        val base="ssh://guest@192.168.25.8:22"
        for (invalid in listOf(
            "ssh://guest:synthetic@192.168.25.8:22", "ssh://guest%3Asynthetic@192.168.25.8:22",
            "ssh://guest@other@192.168.25.8:22", "ssh://@192.168.25.8:22",
            "ssh://guest@192.168.25.8", "ssh://192.168.25.8:22", "ssh guest@192.168.25.8",
            "ssh://${"g".repeat(65)}@192.168.25.8:22", "ssh://-o@192.168.25.8:22",
            "ssh://guest@192.168.25.8:022", "ssh://guest@192.168.25.8:65536", "ssh://guest@192.168.25.8:0",
            base+"/",base+"#synthetic",base+"?key=synthetic",base+";whoami",base+"\n"+base,
            base+"\u0000",base+"\t",base+"\u202e",base+"\u200b"
        ) + listOf(
            "localhost","127.0.0.1","0.0.0.0","169.254.1.2","224.1.1.1","computer.local",
            "172.15.10.1","172.32.10.1","203.0.113.7","192.168.1.255","192.168.2.0",
            "192.168.1.001","192.168.1.1.","3232235777","[::1]","[fd00::2]","[::ffff:192.168.1.1]"
        ).map { "ssh://guest@$it:22" }) {
            val failure=runCatching { readComputerCode(invalid) }.exceptionOrNull()
            assertTrue(failure is PairProblem)
            assertFalse(failure?.message.orEmpty().contains("synthetic"))
        }
    }

    @Test fun directAndRelayCannotBeSubstituted() {
        val relay="tanuki-relay://v1?relay=relay.example.test%3A8443" +
            "&room=ICEiIyQlJicoKSorLC0uLw&token=${ByteArray(32) { it.toByte() }.encoded()}" +
            "&host=303132333435363738393a3b3c3d3e3f"
        assertTrue(readComputerCode(relay) is ComputerCode.Ssh)
        assertTrue(readComputerCode("ssh://guest@192.168.1.9:22") is ComputerCode.DirectSsh)
        assertTrue(runCatching { readComputerCode("ssh://guest@192.168.1.9:22?$relay") }.exceptionOrNull() is PairProblem)
    }
}
