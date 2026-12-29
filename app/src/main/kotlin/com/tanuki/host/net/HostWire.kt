// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import com.tanuki.runtime.RelayTlsPin
import com.tanuki.runtime.SecretVault
import java.io.OutputStream
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal interface HostWire {
    suspend fun pair(invite: HostInvitation, phoneName: String): HostCredential
    suspend fun request(device: HostCredential, call: HostCall): JSONObject
}

internal val hostStatuses = mapOf(
    "invalid_request" to 400, "forbidden" to 403, "not_found" to 404,
    "conflict" to 409, "busy" to 409, "stale" to 410, "capacity" to 429,
    "cancelled" to 409, "unavailable" to 503, "unsupported" to 422, "internal" to 500,
)

/** 仅保留固定错误码，不能透传底层异常中的地址、原文或授权信息。 */
internal class HostFailure(code: String) : Exception(
    if (code in hostStatuses || code in setOf("offline", "identity", "protocol", "storage")) code else "protocol"
) {
    val code = message!!
}

internal fun hostCheck(condition: Boolean, code: String = "protocol") {
    if (!condition) throw HostFailure(code)
}

internal class HostCall(
    val method: String,
    val params: JSONObject = JSONObject(),
    val agentId: String = "",
    val sessionId: String = "",
    val taskId: String = "",
    val seq: Long = 0L,
    val id: String = UUID.randomUUID().toString(),
    // 仅用于请求出站前的本地校验，不能写入 JSON。
    val ptyPermit: PtyPermit? = null,
) {
    override fun toString() = "HostCall"
}

internal sealed interface HostEndpoint {
    val hostId: String
    val address: String
    val port: Int
    val fingerprint: String
}

internal val hostIdPattern = Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
internal val hostFieldPattern = Regex("[a-zA-Z0-9._-]{1,128}")
private val opaque = Regex("[a-zA-Z0-9_-]{43}")
private val hidden = Regex("[\\p{Cc}\\p{Cf}\\p{Cs}\\p{Zl}\\p{Zp}]")
private val agentsV1 = setOf("CODEX", "CLAUDE", "GEMINI", "OPENCODE", "ANTIGRAVITY", "QWEN", "GOOSE", "PI")
private val permissionsV1 = setOf("chat", "files.read", "files.write", "terminal", "install")

private fun validLabel(label: String) =
    label.length in 1..64 && label.isNotBlank() && !hidden.containsMatchIn(label)

private fun HostEndpoint.validateEndpoint(code: String) {
    hostCheck(hostIdPattern.matches(hostId) && port in 1..65535 && opaque.matches(fingerprint) &&
        RelayTlsPin.decode("sha256-$fingerprint") != null, code)
    try {
        NumericHost.parse(address)
    } catch (_: Exception) {
        throw HostFailure(code)
    }
}

internal class HostInvitation private constructor(
    override val hostId: String,
    override val address: String,
    override val port: Int,
    override val fingerprint: String,
    invite: String,
) : HostEndpoint {
    private val invitation = AtomicReference<String?>(invite)

    internal suspend fun pair(phoneName: String): HostCredential {
        currentCoroutineContext().ensureActive()
        hostCheck(validLabel(phoneName), "invalid_request")
        // 即便配对回包丢失也不能再次投递这个请求。由电脑重新签发邀请。
        val once = invitation.getAndSet(null) ?: throw HostFailure("stale")
        val call = HostCall("host.pair", JSONObject().put("name", phoneName.trim()).put("invite", once))
        return redeemHostInvitation(this, call)
    }

    override fun toString() = "HostInvitation"

    companion object {
        private val pattern = Regex(
            """douya-host://([0-9.]{7,15}|\[[0-9a-fA-F:.]{2,45}\]):([1-9][0-9]{0,4})/v1/""" +
                """([a-f0-9-]{36})#([A-Za-z0-9_-]{43})\.([A-Za-z0-9_-]{43})"""
        )

        fun parse(uri: String): HostInvitation {
            hostCheck(uri.length <= 256, "invalid_request")
            val match = pattern.matchEntire(uri) ?: throw HostFailure("invalid_request")
            val (host, port, id, fingerprint, invite) = match.destructured
            hostCheck(host.startsWith("[") == (':' in host), "invalid_request")
            return HostInvitation(id, host.removeSurrounding("[", "]"), port.toInt(), fingerprint, invite)
                .also { it.validateEndpoint("invalid_request") }
        }
    }
}

internal fun JSONObject.hostString(field: String): String =
    opt(field) as? String ?: throw HostFailure("protocol")

internal fun JSONObject.hostNumber(field: String): Long {
    val number = opt(field)
    hostCheck(number is Int || number is Long)
    return (number as Number).toLong().also { hostCheck(it in 0..9_007_199_254_740_991L) }
}

private fun JSONObject.names(field: String, known: Set<String>): List<String> {
    val array = optJSONArray(field) ?: throw HostFailure("protocol")
    hostCheck(array.length() in 1..known.size)
    return List(array.length()) { index -> array.opt(index) as? String ?: throw HostFailure("protocol") }
}

/** 凭据的密钥没有读取属性，不参与默认打印、复制或解构。 */
internal class HostCredential(
    val deviceId: String,
    override val hostId: String,
    override val address: String,
    override val port: Int,
    override val fingerprint: String,
    val label: String,
    val platform: String,
    val workspaceId: String,
    val cwd: String,
    val revision: String,
    agents: List<String>,
    permissions: List<String>,
    private val secret: String,
) : HostEndpoint {
    val agents: List<String> = Collections.unmodifiableList(agents.toList())
    val permissions: List<String> = Collections.unmodifiableList(permissions.toList())

    init {
        validateEndpoint("protocol")
        hostCheck(hostIdPattern.matches(deviceId) && opaque.matches(secret) && validLabel(label))
        hostCheck(hostFieldPattern.matches(workspaceId) && hostFieldPattern.matches(revision))
        hostCheck(platform in setOf("linux", "darwin", "win32"))
        hostCheck(cwd.isNotEmpty() && cwd.length <= 4096 && cwd.toByteArray().size <= 4096 &&
            !hidden.containsMatchIn(cwd))
        hostCheck(if (platform == "win32") {
            cwd.startsWith("\\\\") || Regex("""[A-Za-z]:[\\/]""").matches(cwd.take(3))
        } else cwd.startsWith('/'))
        hostCheck(this.agents.isNotEmpty() && this.agents.all { it in agentsV1 } &&
            this.agents.distinct().size == this.agents.size)
        hostCheck("chat" in this.permissions && this.permissions.all { it in permissionsV1 } &&
            this.permissions.distinct().size == this.permissions.size)
    }

    // 已配对电脑换网时仅允许改 IP 和端口。主机和手机身份、证书和授权保持原值。
    internal fun atAddress(target: DesktopAddress) = HostCredential(
        deviceId, hostId, target.address, target.port, fingerprint, label, platform, workspaceId, cwd,
        revision, agents, permissions, secret,
    )

    internal fun sameBinding(other: HostCredential): Boolean =
        hostId == other.hostId && deviceId == other.deviceId && fingerprint == other.fingerprint &&
            address == other.address && port == other.port && platform == other.platform &&
            workspaceId == other.workspaceId && cwd == other.cwd && revision == other.revision &&
            agents == other.agents && permissions == other.permissions && secret == other.secret

    internal fun writeAuthorization(out: OutputStream) {
        out.write("Authorization: Bearer $deviceId.$secret\r\n".toByteArray(Charsets.US_ASCII))
    }

    override fun toString() = "HostCredential"

    companion object {
        private fun decode(value: JSONObject, address: String, port: Int, fingerprint: String) =
            HostCredential(
                deviceId = value.hostString("deviceId"), hostId = value.hostString("hostId"),
                address = address, port = port, fingerprint = fingerprint,
                label = value.hostString("name"), platform = value.hostString("platform"),
                workspaceId = value.hostString("workspaceId"), cwd = value.hostString("cwd"),
                revision = value.hostString("revision"), agents = value.names("agents", agentsV1),
                permissions = value.names("permissions", permissionsV1), secret = value.hostString("secret"),
            )

        internal fun fromPair(target: HostInvitation, result: JSONObject): HostCredential {
            hostCheck(result.hostString("hostId") == target.hostId, "identity")
            hostCheck(result.hostNumber("version") == 1L)
            return decode(result, target.address, target.port, target.fingerprint)
        }

        internal fun stored(record: JSONObject): HostCredential {
            val port = record.hostNumber("port")
            hostCheck(port in 1..65535)
            return decode(record, record.hostString("address"), port.toInt(), record.hostString("fingerprint"))
        }

        internal fun seal(
            devices: List<HostCredential>, vault: SecretVault, routes: Map<String, List<String>> = emptyMap(),
        ) {
            val records = JSONArray()
            for (device in devices) with(device) {
                records.put(JSONObject().put("deviceId", deviceId).put("hostId", hostId)
                    .put("address", address).put("port", port).put("fingerprint", fingerprint)
                    .put("name", label).put("platform", platform).put("workspaceId", workspaceId)
                    .put("cwd", cwd).put("revision", revision).put("agents", JSONArray(agents))
                    .put("permissions", JSONArray(permissions)).put("secret", secret)
                    .apply { routes[deviceId]?.let { put("savedRoutes", JSONArray(it)) } })
            }
            val payload = JSONObject().put("version", 1).put("hosts", records).toString()
            hostCheck(payload.toByteArray().size <= 1024 * 1024, "storage")
            vault.put("devices", payload)
            hostCheck(vault.get("devices") == payload, "storage")
        }
    }
}
