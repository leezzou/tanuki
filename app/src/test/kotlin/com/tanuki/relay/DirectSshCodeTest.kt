package com.tanuki.relay

import com.tanuki.runtime.ComputerTarget
import com.tanuki.runtime.RemoteAuthType
import org.junit.Assert.*
import org.junit.Test

/** 只解析合成连接信息。普通 SSH 地址不应取得中继或桌面配对的权限。 */
class DirectSshCodeTest {
    private fun direct(value: String) = (readComputerCode(value) as ComputerCode.DirectSsh).link

    @Test fun publicAddressFieldAcceptsEachEditOfAnOrdinarySshTarget() {
        for (value in listOf(
            "ssh -p 2200 guest@workstation.example", "ssh user@10.0.1.2 -p 1234",
            "ssh://guest@10.22.33.44:22", "ssh user@[fd00::8] -p 2222",
            "  ssh mei@My-Mac.example ", "workstation.local", "10.22.33.44:22", "dev_name@mac"
        )) {
            for (n in 0..value.length) assertTrue("长度 $n", ComputerTarget.acceptsDraft(value.take(n)))
            assertNotNull(ComputerTarget.parse(value))
        }
    }

    @Test fun clearTextDraftRejectsCredentialsCommandsAndLinksBeforeParsing() {
        for (value in listOf(
            "ssh://user:synthetic@host", "ssh user:synthetic@host", "user:synthetic@example.com",
            "ssh://user:synthetic", "dshgo:synthetic",
            "ssh://user@host?password=synthetic", "ssh://user@host#secret", "ssh -oProxyCommand=bad user@host",
            "ssh user@host && date", "ssh user@host date", "ssh user@host\nsecond", "ssh -i keyfile user@host",
            "SSH://user:synthetic@example.com", "http://external.invalid", "{\"scanSecret\":\"synthetic\"}",
            "dshgo://pair?v=1&n=desktop&s=synthetic", "tanuki-relay://v1?token=synthetic",
            "https://synthetic.invalid/pair#v1.synthetic", "x".repeat(385), "user\u202e@host"
        )) {
            assertFalse(ComputerTarget.acceptsDraft(value))
            assertNull(ComputerTarget.parse(value))
        }
    }

    @Test fun typedCommandOnlyPrefillsAndCannotComeFromQrOrGallery() {
        for ((text, expected) in listOf(
            "  ssh mei@My-Mac.example " to "mei@my-mac.example",
            "ssh -p 2200 guest@192.168.3.9" to "guest@192.168.3.9:2200",
            "user@studio.example" to "user@studio.example",
            "ssh://dev@office.example:2202" to "dev@office.example:2202",
            "My-Mac.local" to "my-mac.local",
            "10.20.30.42:2222" to "10.20.30.42:2222",
            "ssh dev@[fd00::8] -p 2233" to "dev@[fd00::8]:2233"
        )) {
            val result = readPastedComputerCode(text) as ComputerCode.DirectSsh
            assertEquals(expected,result.link)
            assertTrue(runCatching { readComputerCode(text) }.exceptionOrNull() is PairProblem)
        }
        val addressCard = "ssh://user@192.168.20.8:22"
        assertEquals(addressCard,(readPastedComputerCode(addressCard) as ComputerCode.DirectSsh).link)
    }

    @Test fun pastedCommandRejectsSecretsAndOptionsWithoutEchoingThem() {
        for (value in listOf(
            "ssh user:synthetic@computer", "ssh://user:synthetic@computer",
            "ssh user@host date", "ssh -oProxyCommand=synthetic user@host",
            "ssh user@host\nwhoami", "ssh user@host && date", "ssh user@host;date",
            "ssh -i key.pem user@host", "ssh -p 22 guest@host:1234",
            "ssh://user@host?key=synthetic", "ssh://user@host#synthetic",
            "ssh -p 0 user@host", "ssh -p 65536 user@host", "ssh user@host\t",
            "https://example.test", "ssh user@host\u0000", "ssh user@host\u202e"
        )) {
            val failure=runCatching { readPastedComputerCode(value) }.exceptionOrNull()
            assertTrue(failure is PairProblem)
            assertFalse(failure?.message.orEmpty().contains("synthetic"))
        }
    }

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
