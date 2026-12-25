package com.tanuki.relay

import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.util.Collections

/**
 * 独立实现 DSH Go 官方桌面网关 v1，协议出处 https://github.com/ccch1mneyyy/dsh-Go
 * docs/design/desktop.md 及 packages/dsh_remote/lib/src/gateway/pair_link.dart。
 * 仅沿用公开字段和线协议，不加载对端代码。扫描和展示阶段不发起任何网络请求。
 */
internal class DesktopLink private constructor(
    val name: String, internal val key: String, val addresses: List<String>,
    val hasRelay: Boolean, internal val nameSpecified: Boolean, private var secret: ByteArray?
) : Closeable {
    val fingerprint = PairCrypto.fingerprint(PairCrypto.decode(key))

    @Synchronized internal fun takeSecret(): ByteArray {
        val bytes = secret ?: throw PairProblem("配对码已关闭，请重新扫码")
        secret = null
        return bytes
    }

    @Synchronized override fun close() {
        secret?.fill(0)
        secret = null
    }

    companion object {
        private val fields = setOf("v","k","s","n","a","r")

        fun parse(text: String): DesktopLink? {
            val raw = text.trim()
            if (!raw.startsWith("dshgo:",ignoreCase = true)) return null
            try {
                require(raw.length in 1..4096 && raw.toByteArray().size <= 4096)
                val uri = URI(raw)
                require(uri.rawAuthority.equals("pair",ignoreCase = true) && uri.rawPath.isNullOrEmpty() &&
                    uri.rawFragment == null)
                val values = mutableMapOf<String,String>()
                for (part in requireNotNull(uri.rawQuery).split('&')) {
                    val field = part.substringBefore('=')
                    require('=' in part && field in fields && field !in values)
                    val value = URLDecoder.decode(part.substringAfter('='),"UTF-8")
                    require('\ufffd' !in value && value.none { it.isISOControl() })
                    values[field] = value
                }
                require(values["v"] == "1")
                val key = values.getValue("k")
                PairCrypto.publicKey(key)
                val supplied = values["n"]?.takeIf(String::isNotBlank)
                val name = desktopName(supplied ?: "DSH Go 电脑")
                val relay = values["r"]
                if (relay != null) {
                    val address = URI(relay)
                    require(address.scheme in setOf("https","http") && !address.host.isNullOrEmpty() &&
                        address.userInfo == null && address.rawFragment == null && address.rawQuery == null)
                }
                // 桌面版按网卡列出 IPv4。只保留明确列出的内网地址，不解析域名或尝试中继。
                val all = values["a"].orEmpty().split(',')
                require(all.size <= 32)
                val targets = all.filter { desktopAddress(it) != null }.distinct()
                pairRequire(targets.isNotEmpty(),"没有可用的局域网地址，请让电脑和手机连接同一 Wi-Fi 后重新扫码")
                require(targets.size <= 12)
                val secret = decodeBytes(values.getValue("s"))
                require(secret.size == 16)
                return DesktopLink(name,key,Collections.unmodifiableList(targets),relay != null,supplied != null,secret)
            } catch (e: PairProblem) {
                throw e
            } catch (_: Exception) {
                throw PairProblem("电脑配对码格式无效，请在 DSH Go 桌面版重新获取")
            }
        }
    }
}

internal fun desktopName(value: String) = value.also {
    require(it.isNotBlank() && it.length <= 128 && it.toByteArray().size <= 384 &&
        it.toByteArray().toString(Charsets.UTF_8) == it && '\ufffd' !in it &&
        it.none { c -> c.isISOControl() || c == '\u2028' || c == '\u2029' ||
            Character.getType(c) == Character.FORMAT.toInt() })
}

/** 只接受规范十进制的 RFC 1918 地址，不使用系统 DNS、HTTP 代理、环回或外网地址。 */
internal fun desktopAddress(value: String): InetSocketAddress? {
    if (value.length !in 9..21) return null
    val ip = value.substringBefore(':').split('.')
    val port = value.substringAfter(':',"").toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
    if (ip.size != 4) return null
    val octets = ip.map { part -> part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null }
    if (value != octets.joinToString(".") + ":" + port ||
        !(octets[0] == 10 || octets[0] == 172 && octets[1] in 16..31 ||
            octets[0] == 192 && octets[1] == 168) || octets[3] == 0 || octets[3] == 255) return null
    return InetSocketAddress(InetAddress.getByAddress(ByteArray(4) { octets[it].toByte() }),port)
}
