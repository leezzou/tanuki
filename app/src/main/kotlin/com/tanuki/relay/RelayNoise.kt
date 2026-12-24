package com.tanuki.relay

import com.southernstorm.noise.protocol.CipherStatePair
import com.southernstorm.noise.protocol.HandshakeState
import java.io.Closeable
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64

internal fun ByteArray.encoded(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
internal fun decodeBytes(raw: String): ByteArray = Base64.getUrlDecoder().decode(raw).also {
    require(it.encoded() == raw)
}

internal fun relayContext(connection: String, host: String, client: String): ByteArray {
    require(listOf(connection, host, client).all { it.length in 1..256 && it.none(Char::isISOControl) })
    return "DSH-REMOTE\u0000v=1\u0000connection=$connection\u0000host=$host\u0000client=$client".toByteArray()
}

/** 委托 Noise-Java 管理握手、双方独立的密钥与计数器。每条连接独占一个实例。 */
internal class RelayNoise(secret: ByteArray, identity: ByteArray, peer: ByteArray, context: ByteArray) : Closeable {
    internal val handshake = HandshakeState("Noise_IK_25519_ChaChaPoly_SHA256", HandshakeState.INITIATOR)
    private var keys: CipherStatePair? = null

    init {
        try {
            require(secret.size == 32 && identity.size == 32 && peer.size == 32)
            val local = handshake.localKeyPair
            local.setPrivateKey(secret, 0)
            check(MessageDigest.isEqual(ByteArray(32).also { local.getPublicKey(it, 0) }, identity))
            handshake.remotePublicKey.setPublicKey(peer, 0)
            require(!handshake.remotePublicKey.isNullPublicKey)
            handshake.setPrologue(context, 0, context.size)
        } catch (e: Exception) {
            handshake.destroy()
            throw e
        }
    }

    fun start(payload: ByteArray = byteArrayOf()): ByteArray {
        handshake.start()
        val bytes = ByteArray(256 + payload.size)
        return bytes.copyOf(handshake.writeMessage(bytes, 0, payload, 0, payload.size))
    }

    fun finish(message: ByteArray): ByteArray {
        require(message.size in 48..65535)
        val bytes = ByteArray(message.size)
        val len = handshake.readMessage(message, 0, message.size, bytes, 0)
        check(handshake.action == HandshakeState.SPLIT)
        keys = handshake.split()
        handshake.destroy()
        return bytes.copyOf(len)
    }

    fun seal(plain: ByteArray): ByteArray {
        require(plain.size in 1..65519)
        val sender = checkNotNull(keys).sender
        return ByteArray(plain.size + sender.macLength).also {
            check(sender.encryptWithAd(null, plain, 0, it, 0, plain.size) == it.size)
        }
    }

    fun open(packet: ByteArray): ByteArray {
        val receiver = checkNotNull(keys).receiver
        require(packet.size in receiver.macLength + 1..65535)
        return ByteArray(packet.size - receiver.macLength).also {
            check(receiver.decryptWithAd(null, packet, 0, it, 0, packet.size) == it.size)
        }
    }

    override fun close() {
        keys?.destroy()
        keys = null
        handshake.destroy()
    }
}

/** DSH Remote v1 分片线格式。一次最多八条未完消息，收到错误直接断开，不尝试拼接未知内容。 */
internal class RelayChunks {
    private companion object {
        const val MAGIC = 0x44534846
        const val BLOCK = 48 * 1024
        const val HEADER = 17
        const val MAX = 4 * 1024 * 1024
    }
    private var nextId = 0
    private val active = mutableMapOf<Int, ByteBuffer>()

    fun split(input: ByteArray): Sequence<ByteArray> = sequence {
        require(input.size in 1..MAX)
        if (input.size <= BLOCK) {
            yield(input)
        } else {
            nextId = if (nextId == -1) 1 else nextId + 1
            val id = nextId
            val count = (input.size + BLOCK - 1) / BLOCK
            for (n in 0 until count) {
                val offset = BLOCK * n
                val length = minOf(BLOCK, input.size - offset)
                yield(ByteBuffer.allocate(HEADER + length).putInt(MAGIC).put(1).putInt(id)
                    .putShort(n.toShort()).putShort(count.toShort()).putInt(input.size)
                    .put(input, offset, length).array())
            }
        }
    }

    fun accept(bytes: ByteArray): ByteArray? {
        val packet = ByteBuffer.wrap(bytes)
        if (bytes.size < 4 || packet.int != MAGIC) {
            require(bytes.size in 1..BLOCK)
            return bytes
        }
        require(bytes.size > HEADER && packet.get().toInt() == 1)
        val id = packet.int
        require(id != 0)
        val index = packet.short.toInt()
        val count = packet.short.toInt()
        val total = packet.int
        require(total in BLOCK + 1..MAX && count == (total + BLOCK - 1) / BLOCK)
        require(index in 0 until count && packet.remaining() == minOf(BLOCK, total - index * BLOCK))
        val storage = active.getOrPut(id) {
            require(index == 0 && active.size < 8)
            ByteBuffer.allocate(total)
        }
        require(storage.capacity() == total && storage.position() == index * BLOCK)
        storage.put(packet)
        if (storage.hasRemaining()) return null
        active.remove(id)
        return storage.array()
    }
}
