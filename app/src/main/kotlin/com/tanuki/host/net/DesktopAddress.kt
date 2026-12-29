// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

private fun displayAddress(address: String, port: Int) =
    if (':' in address) "[$address]:$port" else "$address:$port"

internal val HostEndpoint.endpoint get() = displayAddress(address,port)

/** 地址只是路由，不能在这里输入新证书、授权或其他电脑的邀请。 */
internal class DesktopAddress private constructor(val address: String, val port: Int) {
    val text get() = displayAddress(address,port)
    override fun toString() = "DesktopAddress"

    companion object {
        private val pattern = Regex("""([0-9.]{7,15}|\[[0-9a-fA-F:.]{2,45}\]):([1-9][0-9]{0,4})""")

        fun parse(text: String): DesktopAddress {
            val (host, port) = pattern.matchEntire(text)?.destructured ?: throw HostFailure("invalid_request")
            val ip = host.removeSurrounding("[", "]")
            hostCheck(host.startsWith('[') == (':' in ip) && port.toInt() <= 65535,"invalid_request")
            try {
                NumericHost.parse(ip)
            } catch (_: Exception) {
                throw HostFailure("invalid_request")
            }
            return DesktopAddress(ip,port.toInt())
        }

        fun verified(device: HostCredential, invitation: HostInvitation): DesktopAddress {
            hostCheck(device.hostId == invitation.hostId && device.fingerprint == invitation.fingerprint,"identity")
            return parse(invitation.endpoint)
        }
    }
}
