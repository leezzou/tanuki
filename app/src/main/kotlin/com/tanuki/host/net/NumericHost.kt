// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import java.net.Inet6Address
import java.net.InetAddress

/** 只解析地址字面量。避免解析失败后回退到 DNS，也不接受缩写或八进制写法的 IPv4。 */
internal object NumericHost {
    private val v4Part = Regex("0|[1-9][0-9]{0,2}")
    private val v6Part = Regex("[0-9a-fA-F]{1,4}")

    fun parse(literal: String): InetAddress {
        hostCheck(literal.length in 2..45, "invalid_request")
        val address = if (':' in literal) {
            Inet6Address.getByAddress(null, ipv6(literal), -1)
        } else {
            InetAddress.getByAddress(ipv4(literal))
        }
        hostCheck(!address.isAnyLocalAddress && !address.isMulticastAddress, "invalid_request")
        return address
    }

    private fun ipv4(text: String): ByteArray {
        val parts = text.split('.')
        hostCheck(parts.size == 4, "invalid_request")
        return ByteArray(4) { i ->
            val part = parts[i]
            hostCheck(v4Part.matches(part) && part.toInt() <= 255, "invalid_request")
            part.toInt().toByte()
        }
    }

    private fun ipv6(literal: String): ByteArray {
        // 末尾的十进制 IPv4 固定占两个 16 位组。
        val text = if ('.' in literal) {
            val tail = ipv4(literal.substringAfterLast(':'))
            fun group(i: Int) = (((tail[i].toInt() and 255) shl 8) or (tail[i + 1].toInt() and 255)).toString(16)
            literal.substringBeforeLast(':') + ":" + group(0) + ":" + group(2)
        } else literal
        val halves = text.split("::")
        hostCheck(halves.size <= 2, "invalid_request")
        fun groups(part: String): List<Int> = if (part.isEmpty()) emptyList() else part.split(':').map {
            hostCheck(v6Part.matches(it), "invalid_request")
            it.toInt(16)
        }
        val left = groups(halves[0])
        val right = groups(halves.getOrNull(1).orEmpty())
        val omitted = 8 - left.size - right.size
        hostCheck(if (halves.size == 1) omitted == 0 else omitted > 0, "invalid_request")
        val words = left + List(omitted) { 0 } + right
        return ByteArray(16) { i ->
            val word = words[i / 2]
            (if (i % 2 == 0) word ushr 8 else word).toByte()
        }
    }
}
