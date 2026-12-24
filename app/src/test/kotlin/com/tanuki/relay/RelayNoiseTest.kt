package com.tanuki.relay

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RelayNoiseTest {
    // DSH Remote 项目的公开合成互操作样例，只用于核对两端的线格式。
    @Test fun officialV1Fixture() {
        val sample = javaClass.getResourceAsStream("/dsh-remote-noise-v1.json")!!.use {
            JSONObject(it.bufferedReader().readText()).getJSONArray("vectors").getJSONObject(0)
        }
        val keys = sample.getJSONObject("staticKeys")
        val phone = keys.getJSONObject("initiator")
        val host = keys.getJSONObject("responder")
        val ids = sample.getJSONObject("prologue")
        val hs = sample.getJSONObject("handshake")
        val prologue = relayContext(ids.getString("connectionId"), ids.getString("hostDeviceId"), ids.getString("clientDeviceId"))
        assertEquals(ids.getString("bytes"), prologue.encoded())
        RelayNoise(decodeBytes(phone.getString("privateKey")), decodeBytes(phone.getString("publicKey")),
            decodeBytes(host.getString("publicKey")), prologue).use { channel ->
            channel.handshake.fixedEphemeralKey.setPrivateKey(
                decodeBytes(sample.getJSONObject("ephemeralPrivateKeys").getString("initiator")),0)
            val one = hs.getJSONObject("message1")
            val two = hs.getJSONObject("message2")
            assertEquals(one.getString("message"), channel.start(decodeBytes(one.getString("payload"))).encoded())
            assertEquals(two.getString("payload"),channel.finish(decodeBytes(two.getString("message"))).encoded())
            val packets = sample.getJSONArray("transport")
            for (index in 0 until packets.length()) {
                val item = packets.getJSONObject(index)
                val content = decodeBytes(item.getString("plaintext"))
                val wire = decodeBytes(item.getString("ciphertext"))
                if (item.getString("sender") == "initiator") assertArrayEquals(wire,channel.seal(content))
                else assertArrayEquals(content, channel.open(wire))
            }
        }
    }

    @Test fun normalAndFragmentedPayloadsRoundTrip() {
        val sender = RelayChunks()
        val receiver = RelayChunks()
        for (length in listOf(3, 49152, 49153, 98304, 153600, 4194304)) {
            val value = ByteArray(length) { (it % 127).toByte() }
            val fragments = sender.split(value).toList()
            assertEquals((length+49151)/49152,fragments.size)
            fragments.dropLast(1).forEach { assertNull(receiver.accept(it)) }
            assertArrayEquals(value,receiver.accept(fragments.last()))
        }
        assertThrows(IllegalArgumentException::class.java) { sender.split(ByteArray(4194305)).toList() }
    }

    @Test fun cannotMixOutOfOrderFramesOrUseNoncanonicalValues() {
        val parts = RelayChunks().split(ByteArray(90000)).toList()
        assertThrows(IllegalArgumentException::class.java) { RelayChunks().accept(parts.last()) }
        val zeroId = parts.first().copyOf().apply { fill(0, 5, 9) }
        assertThrows(IllegalArgumentException::class.java) { RelayChunks().accept(zeroId) }
        val receiver = RelayChunks()
        receiver.accept(parts.first())
        assertThrows(IllegalArgumentException::class.java) { receiver.accept(parts.first()) }
        assertThrows(IllegalArgumentException::class.java) { decodeBytes("IA==") }
        assertThrows(IllegalArgumentException::class.java) { relayContext("x", "a\u0000b", "c") }
    }
}
