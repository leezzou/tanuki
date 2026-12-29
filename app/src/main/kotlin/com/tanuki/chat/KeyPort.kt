package com.tanuki.chat

import android.net.LocalSocket
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 仅按照保存的地址确定协议能力，地址和密钥均不发给 CLI 所在的 Linux 环境。 */
internal fun keyMode(row: JSONObject): String {
    val provider = row.getString("provider")
    val base = checkedServiceUrl(row.optString("baseUrl").ifEmpty { ModelChannel.defaults.getValue(provider) })
    val normalized = URI(ModelChannel.enteredBase(provider, base))
    val official = normalized.scheme == "https" && normalized.port in setOf(-1, 443) &&
        normalized.rawPath in setOf("", "/v1")
    return when (provider) {
        "deepseek" -> if (official && normalized.host.equals("api.deepseek.com", true)) "deepseek" else "chat"
        "openai" -> when {
            official && normalized.host.equals("api.openai.com", true) -> "openai"
            normalized.rawPath.endsWith("/v1/responses") -> "responses"
            else -> "chat"
        }
        "openrouter", "mistral", "groq" -> "chat"
        "anthropic" -> "messages"
        "google" -> "gemini"
        "magpie" -> "magpie"
        else -> error("未知渠道")
    }
}

/** 内存中绑定一次请求。排队时不复制凭据，取票后和实际发出前分别检查权限。 */
internal class KeyPasses(
    private val address: () -> String,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    class Grant(
        val binding: ChannelBinding,
        val mode: String,
        private val store: AccountProfiles,
        private val original: CliHistoryAccess?,
        private val owner: (() -> Boolean)?,
        val expires: Long
    ) {
        val choice = PlanSelection(binding.id, binding.revision, binding.model, binding.agent.name)

        suspend fun stream(
            row: JSONObject, wire: MagpieCodec.Wire, started: (Int, Boolean) -> Unit, output: OutputStream
        ) = store.streamMeasuredKey(choice, row, wire, started, output)

        suspend fun outputCap(): Int? = withContext(agentStorageIo) {
            store.specs.outputCap(checked(), binding.model)
        }

        suspend fun checked(): JSONObject = withContext(agentStorageIo) {
            check(owner?.invoke() != false)
            val row = binding.requireAvailable(store)
            check(!row.optBoolean("account") && keyMode(row) == mode)
            if (original != null) check(CliHistoryAccess.read(binding, row) == original)
            row
        }
    }

    private val pending = mutableMapOf<String, Grant>()

    @Synchronized fun issue(
        binding: ChannelBinding, row: JSONObject, store: AccountProfiles,
        original: CliHistoryAccess?, owner: (() -> Boolean)?
    ): JSONObject {
        val time = now()
        pending.entries.removeAll { it.value.expires <= time }
        check(pending.size < 128 && !binding.direct && !binding.account && !binding.plan &&
            !row.optBoolean("account") && binding.issue(row).isEmpty() && owner?.invoke() != false)
        val noAuth = row.optBoolean("noAuth")
        check(noAuth || row.getString("apiKey").isNotBlank())
        val mode = keyMode(row)
        val ticket = UUID.randomUUID().toString()
        val route = JSONObject().put("provider", row.getString("provider")).put("mode", mode)
            .put("core", 1).put("ticket", ticket).put("address", address())
            .put("noAuth", noAuth).put("reasoningRevision", binding.revision)
        pending[ticket] = Grant(binding, mode, store, original, owner, time + 15_000)
        return route
    }

    @Synchronized fun redeem(ticket: String): Grant? =
        pending.remove(ticket)?.takeIf { it.expires > now() }
}

/** 复用现有同 UID 抽象套接字。协议行不接收 URL、账号、模型名或额外 HTTP 头。 */
internal object KeyPort {
    val passes = KeyPasses({ ChannelHost.address })

    fun serve(socket: LocalSocket, header: String, input: InputStream) {
        var started = false
        val output = socket.outputStream
        fun status(line: String) {
            check(!started)
            started = true
            output.write((line + "\n").toByteArray())
            output.flush()
        }
        var failure = "403L"
        try {
            val fields = header.split(' ')
            require(fields.size in 5..6 && fields[0] == "key")
            val grant = checkNotNull(passes.redeem(fields[1]))
            val protocol = fields[2]
            failure = "422L"
            require(protocol in MagpieCodec.protocols)
            val stream = fields[3].toBooleanStrict()
            val budget = RebuiltBudget.read(fields, 5)
            val size = fields.last().toInt()
            require(size in 1..MagpieCodec.MAX)
            val payload = ByteArray(size)
            var offset = 0
            while (offset < size) {
                check(System.nanoTime() / 1_000_000 < grant.expires)
                val n = input.read(payload, offset, size - offset)
                check(n > 0)
                offset += n
            }
            check(System.nanoTime() / 1_000_000 < grant.expires)
            socket.soTimeout = 0
            runBlocking(Dispatchers.IO) {
                ActiveModelRequests.watchPeer(input, {
                    runCatching { socket.shutdownInput() }.onFailure { socket.close() }
                }) {
                    ActiveModelRequests.run(grant.choice) {
                        failure = "403L"
                        val cap = grant.outputCap()
                        budget?.checkLimit(cap)
                        failure = "422L"
                        val wire = MagpieCodec.prepare(grant.mode, grant.binding.model, protocol, stream, payload, cap)
                        failure = "403L"
                        val row = grant.checked()
                        currentCoroutineContext().ensureActive()
                        failure = "502L"
                        output.write(43)
                        output.flush()
                        grant.stream(row, wire,
                            { code, sse -> status("$code " + wire.protocol + if (sse) " sse" else " json") }, output)
                    }
                }
            }
        } catch (_: MagpieCodec.OutputCapConflict) {
            if (!started) status("422C")
        } catch (_: ModelSpecStore.Unavailable) {
            if (!started) status("409C")
        } catch (_: Exception) {
            // 收到首字后只能结束流，不写第二个状态头，不回显网络异常或服务端正文。
            if (!started) status(failure)
        }
    }
}
