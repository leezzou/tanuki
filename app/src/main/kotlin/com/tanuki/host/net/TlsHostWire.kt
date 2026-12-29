// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import com.tanuki.relay.desktopIo
import com.tanuki.runtime.RelayTlsPin
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal class TlsHostWire : HostWire, NearbyWire {
    override suspend fun verifyNearby(device: HostCredential, permit: NearbyPermit): JSONObject {
        hostCheck(device.endpoint == permit.address.text && device.fingerprint == permit.previous.fingerprint, "stale")
        permit.verify()
        return hostExchange(device, HostCall("host.info"), permit)
    }

    override suspend fun pair(invite: HostInvitation, phoneName: String) = invite.pair(phoneName)

    override suspend fun request(device: HostCredential, call: HostCall) = hostExchange(device, call)
}

/** 配对响应在传输层直接转换为凭据。上层拿不到带设备密钥的响应对象。 */
internal suspend fun redeemHostInvitation(target: HostInvitation, call: HostCall): HostCredential =
    HostCredential.fromPair(target, hostExchange(target, call))

// 电脑端逐个核验各 CLI 版本。已有多款助手时，清单请求沿用长轮询的读取预算。
internal fun HostCall.readTimeoutMs(): Int = when (method) {
    "host.agents", "sessions.list", "session.events", "terminal.read" -> 35_000
    else -> 15_000
}

/** 每次只在已配对的地址做一次交换。取消直接关闭原始 TCP，解除握手、读写或长轮询阻塞。 */
private suspend fun hostExchange(
    target: HostEndpoint, call: HostCall, nearby: NearbyPermit? = null,
): JSONObject {
    val readMs = call.readTimeoutMs()
    val raw = AtomicReference<Socket?>()
    val stopped = AtomicBoolean()
    return try {
        withTimeoutOrNull(10_000L + readMs) {
            desktopIo(abort = {
                stopped.set(true)
                runCatching { raw.getAndSet(null)?.close() }
            }) {
                val request = HostProtocol.request(target, call)
                val body = request.bytes
                val address = InetSocketAddress(NumericHost.parse(target.address), target.port)
                val socket = Socket(Proxy.NO_PROXY)
                try {
                    raw.set(socket)
                    hostCheck(!stopped.get(), "offline")
                    // 只绑定本次经用户确认的核验套接字，不改变进程或其他连接的默认网络。
                    nearby?.bind(socket)
                    socket.connect(address, 7500)
                    socket.soTimeout = 10_000
                    val context = SSLContext.getInstance("TLS")
                    context.init(null, arrayOf(PinnedCertificate(target.fingerprint)), null)
                    val layered = context.socketFactory.createSocket(socket, target.address, target.port, true)
                    (layered as SSLSocket).use { tls ->
                        val protocols = tls.enabledProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }
                        hostCheck(protocols.isNotEmpty(), "identity")
                        tls.enabledProtocols = protocols.toTypedArray()
                        tls.startHandshake()
                        hostCheck(tls.session.protocol in protocols, "identity")
                        tls.soTimeout = readMs
                        nearby?.verify()
                        writeRequest(target, body, tls)
                        val response = HostResponse(DataInputStream(BufferedInputStream(tls.inputStream)))
                        response.read(target, request.call)
                    }
                } finally {
                    body.fill(0)
                    raw.set(null)
                    runCatching { socket.close() }
                }
            }
        } ?: throw HostFailure("offline")
    } catch (error: CancellationException) {
        throw error
    } catch (error: HostFailure) {
        // use() 可能附加关闭时的底层异常，不能让它随业务错误离开传输层。
        throw HostFailure(error.code)
    } catch (error: SSLHandshakeException) {
        // 远端在发送证书前断线属于网络故障，不能让界面误报电脑身份已变化。
        val causes = generateSequence(error.cause) { it.cause }.take(8)
        val disconnected = causes.none { it is CertificateException } && causes.any {
            it is EOFException || it is SocketException || it is SocketTimeoutException
        }
        throw HostFailure(if (disconnected) "offline" else "identity")
    } catch (_: SSLPeerUnverifiedException) {
        throw HostFailure("identity")
    } catch (_: CertificateException) {
        throw HostFailure("identity")
    } catch (_: IOException) {
        throw HostFailure("offline")
    } catch (_: Exception) {
        throw HostFailure("protocol")
    }
}

/** 只接受邀请中的叶证书指纹，同时校验证书有效期。没有系统 CA 或明文回退。 */
private class PinnedCertificate(fingerprint: String) : X509TrustManager {
    private val pin = "sha256-$fingerprint"

    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException()
        leaf.checkValidity()
        if (!RelayTlsPin.matches(pin, leaf.encoded)) throw CertificateException()
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
        throw CertificateException()
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private fun writeRequest(target: HostEndpoint, body: ByteArray, tls: SSLSocket) {
    val address = if (':' in target.address) "[${target.address}]" else target.address
    val header = "POST /v1 HTTP/1.1\r\nHost: $address:${target.port}\r\n" +
        "Connection: close\r\nAccept: application/json\r\nAccept-Encoding: identity\r\n" +
        "Content-Type: application/json; charset=utf-8\r\nContent-Length: ${body.size}\r\n"
    val out = BufferedOutputStream(tls.outputStream)
    out.write(header.toByteArray(Charsets.US_ASCII))
    if (target is HostCredential) target.writeAuthorization(out)
    out.write(byteArrayOf(13, 10))
    out.write(body)
    out.flush()
}

/** 电脑端只发送明确长度的 JSON。拒绝重定向、混合分帧、压缩和重复长度。 */
private class HostResponse(private val input: DataInputStream) {
    private var consumed = 0

    private fun line(): String = buildString {
        while (true) {
            hostCheck(++consumed <= 16_384 && length <= 8192)
            val value = input.readUnsignedByte()
            if (value == 13) {
                hostCheck(input.readUnsignedByte() == 10)
                consumed++
                break
            }
            hostCheck(value == 9 || value in 32..126)
            append(value.toChar())
        }
    }

    fun read(target: HostEndpoint, call: HostCall): JSONObject {
        val parts = line().split(' ', limit = 3)
        hostCheck(parts.size >= 2 && parts[0] == "HTTP/1.1" && parts[1].length == 3)
        val status = parts[1].toIntOrNull() ?: throw HostFailure("protocol")
        hostCheck(status == 200 || status in hostStatuses.values)
        var length: Int? = null
        var json = false
        var count = 0
        while (true) {
            val field = line()
            if (field.isEmpty()) break
            hostCheck(++count <= 128 && ':' in field)
            val name = field.substringBefore(':')
            hostCheck(name.isNotEmpty() && name.all { it.isLetterOrDigit() || it == '-' })
            val value = field.substringAfter(':').trim()
            when (name.lowercase()) {
                "content-type" -> {
                    hostCheck(!json && jsonType.matches(value))
                    json = true
                }
                "content-length" -> {
                    hostCheck(length == null && value.isNotEmpty() && value.all { it in '0'..'9' })
                    length = value.toIntOrNull() ?: throw HostFailure("protocol")
                    hostCheck(length in 1..HostProtocol.MAX_RESPONSE)
                }
                "transfer-encoding", "content-encoding" -> throw HostFailure("protocol")
            }
        }
        hostCheck(json)
        val body = ByteArray(length ?: throw HostFailure("protocol"))
        return try {
            input.readFully(body)
            HostProtocol.response(target, call, status, body)
        } finally {
            body.fill(0)
        }
    }

    private companion object {
        val jsonType = Regex("""application/json(?:;\s*charset=utf-8)?""", RegexOption.IGNORE_CASE)
    }
}
