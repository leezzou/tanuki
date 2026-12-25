package com.tanuki.chat

import com.tanuki.web.TlsJsonSocket

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import com.tanuki.web.DshWebSocketFrames

class RealtimeEndpointTest {
    private val row = mapOf("id" to "one", "name" to "演示", "provider" to "openai", "hasKey" to true,
        "revision" to "original")
    private fun selection(form: Frame) = RealtimeSelection.read(form + ("model" to "gpt-realtime-2.1"))
    private fun profile() = JSONObject(row).put("apiKey", "synthetic-secret")

    @Test fun onlyExplicitSelectedOriginAndTlsCanReceiveData() {
        val option = checkNotNull(realtimeOption(row))
        assertEquals("wss://api.openai.com/v1/realtime", option["endpoint"])
        val pick = selection(option)
        val secret = pick.authorize(profile())
        assertFalse(secret.toString().contains("synthetic-secret"))
        assertFalse(option.toString().contains("apiKey"))
        assertThrows(Exception::class.java) { pick.authorize(profile().put("baseUrl","https://other.example/v1")) }
        assertThrows(Exception::class.java) { pick.authorize(profile().put("id","two")) }
        assertThrows(Exception::class.java) { pick.authorize(profile().put("apiKey", "synthetic\r\nheader")) }
        assertThrows(Exception::class.java) { RealtimeSelection.read(option + ("model" to "demo&other=x")) }
    }
    @Test fun 语音确认只允许原密钥版本且不能复用暂停前的选择() {
        val option = checkNotNull(realtimeOption(row))
        assertNull(realtimeOption(row - "revision"))
        for (field in listOf("revision", "editRevision")) {
            assertThrows(Exception::class.java) { selection(option - field) }
            assertThrows(Exception::class.java) { selection(option + (field to " ")) }
        }
        val pick = selection(option)
        assertThrows(Exception::class.java) {
            pick.authorize(profile().put("apiKey", "second-fixture").put("revision", "replacement"))
        }
        assertThrows(Exception::class.java) { pick.authorize(profile().put("enabled", false)) }
        assertThrows(Exception::class.java) { pick.authorize(profile().put("editRevision", "resumed")) }
        val fresh = checkNotNull(realtimeOption(row + ("editRevision" to "resumed")))
        selection(fresh).authorize(profile().put("editRevision", "resumed"))
    }

    @Test fun customGatewayRequiresExplicitSecureAccountAndPreservesPath() {
        val details = row + mapOf("baseUrl" to "https://example.org:444/prefix/v1", "provider" to "magpie",
            "noAuth" to true, "hasKey" to false)
        val option = checkNotNull(realtimeOption(details))
        assertEquals("wss://example.org:444/prefix/v1/realtime", option["endpoint"])
        assertTrue(selection(option).authorize(JSONObject(details)).key.isEmpty())
        for (value in listOf("http://127.0.0.1:1234/v1", "https://key@service.example/v1", "https://api.example/v1?key=x",
            "https://api.example/../v1", "https://api.example/%2e%2e/v1", "https://api.example/v1#params")) {
            assertNull(realtimeOption(row + ("baseUrl" to value)))
        }
        assertNull(realtimeOption(row + ("provider" to "google")))
        assertNull(realtimeOption(row + ("hasKey" to false)))
    }

    @Test fun rejectsRedirectsExtensionsAndWrongHandshake() {
        val expected = DshWebSocketFrames.accept("example")
        val ok = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $expected\r\n\r\n"
        fun verify(header: String) = TlsJsonSocket.verifyUpgrade(ByteArrayInputStream(header.toByteArray()), "example")
        verify(ok)
        for (header in listOf(ok.replace("101", "302"), ok.replace(expected, "wrong"), ok.replace("Upgrade: websocket", "X: websocket"),
            ok.replace("Upgrade: websocket", "Upgrade: websocket\r\nSec-WebSocket-Extensions: permessage-deflate"))) {
            assertThrows(Exception::class.java) { verify(header) }
        }
    }

    @Test fun fragmentedTextWithInterleavedPingIsReadOnce() {
        val wire = byteArrayOf(1, 1, 123, 0x89.toByte(), 1, 37, 0x80.toByte(), 1, 125)
        var ping = -1
        assertEquals("{}", TlsJsonSocket.readMessage(wire.inputStream().buffered()) { ping = it.single().toInt() })
        assertEquals(37, ping)
    }

    @Test fun rejectsMalformedAndOutOfBoundsServerFrames() {
        for (wire in listOf(
            byteArrayOf(0x81.toByte(), 1, -1), // 非法 UTF-8
            byteArrayOf(0x82.toByte(), 0), // 二进制
            byteArrayOf(0x80.toByte(), 0), // 多余的续帧
            byteArrayOf(9, 0), // 分段控制帧
            byteArrayOf(0xc1.toByte(), 0), // 未协商压缩
            byteArrayOf(0x81.toByte(), 127, 0, 0, 0, 0, 0, 16, 0, 1), // 超过一兆字节
            DshWebSocketFrames.encode(1, "{}".toByteArray(), ByteArray(4), true)
        )) {
            assertThrows(Exception::class.java) { TlsJsonSocket.readMessage(wire.inputStream().buffered()) {} }
        }
    }
}
