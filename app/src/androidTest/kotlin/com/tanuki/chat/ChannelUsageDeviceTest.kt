// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.AndroidKeystoreVault
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 工作区验证包专用。只创建本次测试的存储和回环服务，使用 APK 自带的协议转换器。 */
class ChannelUsageDeviceTest {
    @Test fun isolatedLedger() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("usageFixture") == "isolated")
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName == "com.tanuki.modern.rewrite.workspacecheck")
        val nonce = UUID.randomUUID().toString()
        val alias = "douya-channel-usage-$nonce"
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        check(!keys.containsAlias(alias))
        val directory = File(target.noBackupFilesDir, alias)
        check(directory.mkdir())
        val isolated = object : ContextWrapper(target) {
            override fun getNoBackupFilesDir() = directory
        }
        try {
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { listener ->
                runBlocking(Dispatchers.IO) {
                    withTimeout(90_000L) { Fixture(isolated, alias, listener, nonce).exercise() }
                }
            }
            check(keys.containsAlias(alias))
        } finally {
            try {
                if (keys.containsAlias(alias)) keys.deleteEntry(alias)
                check(!keys.containsAlias(alias))
            } finally {
                check(directory.deleteRecursively())
            }
        }
    }

    private class Fixture(
        private val context: Context, private val alias: String, private val server: ServerSocket, nonce: String
    ) {
        private val route = "/$nonce/v1"
        private val base = "http://127.0.0.1:${server.localPort}$route"
        private val secret = "fixture-key-$nonce"
        private val prompt = "fixture-prompt-$nonce"
        private val answer = "fixture-reply-$nonce"
        private val failureText = "fixture-error-$nonce"
        private val one = "fixture/one"
        private val two = "fixture/two"
        private val codex = AgentProgram.CODEX
        private val claude = AgentProgram.CLAUDE
        private val passes = KeyPasses({ "isolated" })
        private fun vault() = AndroidKeystoreVault(AgentFiles(context), alias)
        private val accounts = AccountProfiles(vault())
        private val probes = ModelProbes(accounts, { error("合成密钥不得启动账号服务") })
        private fun create() = accounts.saveFromEditor(mapOf(
            "name" to "合成计量渠道", "provider" to "openai", "baseUrl" to base, "apiKey" to secret,
            "models" to listOf(one, two), "model" to one,
            "agents" to emptyList<String>(), "visible" to emptyList<String>()
        ), false)

        private val id = create()
        private val revision = accounts.get(id).getString("revision")
        private fun report() = ChannelUsageLedger(vault()).summary(id, revision, 30)

        private suspend fun probe(refusal: Boolean = false): Boolean {
            val pick = ModelProbePick.read(mapOf(
                "id" to "", "lookup" to "fixture", "scope" to "phone", "profileId" to id,
                "revision" to revision, "editRevision" to ChannelAccess.editRevision(accounts.get(id)),
                "model" to one, "agent" to "", "confirmed" to true
            ))
            val result = probes.test(pick) { true }
            if (refusal) {
                check(result["message"] == "模型拒绝回答测试请求。可以改用其他模型。")
                check(answer !in result.toString() && failureText !in result.toString())
            }
            return result["ok"] == true
        }

        private fun grant(program: AgentProgram): KeyPasses.Grant {
            val binding = checkNotNull(accounts.binding(program))
            val ticket = passes.issue(binding, accounts.get(id), accounts, null, null).getString("ticket")
            return checkNotNull(passes.redeem(ticket))
        }

        private suspend fun infer(program: AgentProgram, code: Int, sse: Boolean) {
            val request = grant(program)
            val isCodex = program == codex
            val from = if (isCodex) "responses" else "messages"
            val model = if (isCodex) one else two
            val part = JSONObject().put("type", if (isCodex) "input_text" else "text").put("text", prompt)
            val line = JSONObject().put("role", "user").put("content", JSONArray().put(part))
            val data = JSONObject().put("model", model).put("stream", true)
                .put(if (isCodex) "input" else "messages", JSONArray().put(line))
            if (isCodex) data.put("store", false) else data.put("max_tokens", 64)
            val body = ByteArrayOutputStream()
            val markers = mutableListOf<Pair<Int, Boolean>>()
            ActiveModelRequests.run(request.choice) {
                val cap = request.outputCap()
                check(cap == if (isCodex) 37 else 128)
                val wire = MagpieCodec.prepare(request.mode, model, from, true, data.toString().toByteArray(), cap)
                check(wire.protocol == "chat")
                request.stream(request.checked(), wire, { status, events -> markers.add(status to events) }, body)
            }
            check(markers == listOf(code to sse))
            check(if (code == 200) answer in body.toString("UTF-8") else body.size() == 0)
        }

        // 只有四个预定请求。服务断言目的地址、模型、协议和合成授权，不输出头或正文。
        private fun respond(socket: Socket, index: Int) {
            socket.soTimeout = 4_000
            val input = DataInputStream(socket.getInputStream())
            val raw = StringBuilder()
            while (!raw.endsWith("\r\n\r\n")) {
                val next = input.read()
                check(next >= 0 && raw.length < 8192)
                raw.append(next.toChar())
            }
            val headers = raw.lines()
            check(headers.first() == "POST $route/chat/completions HTTP/1.1")
            check(headers.single { it.startsWith("Authorization:") } == "Authorization: Bearer $secret")
            val length = headers.single { it.startsWith("Content-Length:") }.substringAfter(':').trim().toInt()
            check(length in 1..32768)
            val source = String(ByteArray(length).also(input::readFully), Charsets.UTF_8)
            val received = JSONObject(source)
            check(received.getString("model") == if (index == 2) two else one)
            // 从实际 HTTP 正文核对独立测试和两类助手。第二个模型有更低的 CLI 原始限制。
            val field = listOf("max_tokens", "max_completion_tokens").single { received.has(it) }
            check(received.getInt(field) == if (index == 2) 64 else 37)
            check(secret !in source && (index <= 0 || prompt in source))
            val streaming = index <= 0 || index == 2
            val code = if (index == 3) 429 else 200
            val content = if (streaming) "text/event-stream" else "application/json"
            val counts = """{"prompt_tokens":4,"completion_tokens":2,"total_tokens":6}"""
            val reply = when {
                code != 200 -> """{"error":{"message":"$failureText"}}"""
                index == -1 -> """data: {"choices":[{"delta":{"content":"$answer","refusal":"$failureText"},"finish_reason":"stop"}]}

data: [DONE]

"""
                streaming -> """data: {"choices":[{"delta":{"content":"$answer"},"finish_reason":"stop"}]}

data: {"choices":[],"usage":$counts}

data: [DONE]

"""
                else -> """{"choices":[{"message":{"role":"assistant","content":"$answer"},"finish_reason":"stop"}],"usage":$counts}"""
            }
            val header = "HTTP/1.1 $code Fixture\r\nContent-Type: $content\r\nContent-Length: ${reply.toByteArray().size}\r\n\r\n"
            socket.getOutputStream().write((header + reply).toByteArray())
        }

        suspend fun exercise() = coroutineScope {
            server.soTimeout = 25_000
            val endpoint = async(Dispatchers.IO) { for (index in -1..3) server.accept().use { respond(it, index) } }
            try {
                check(report()["requests"] == 0L)
                val row = accounts.get(id)
                for ((model, limit) in listOf(one to 37, two to 128)) {
                    val read = accounts.specs.read(row, model, "fixture")
                    accounts.specs.set(row, model, "fixture", ChannelAccess.editRevision(row),
                        read["specRevision"] as String, mapOf("outputCap" to limit))
                    check(AccountProfiles(vault()).specs.outputCap(row, model) == limit)
                }
                check(!probe(refusal = true))
                check(report()["health"] == "REFUSAL" && report()["healthTest"] == true)
                check(probe())
                check(report()["health"] == "SUCCESS" && report()["healthTest"] == true)
                accounts.changeAccess(id, mapOf("visible" to listOf(codex.name, claude.name)))
                accounts.assign(codex, id, one)
                accounts.assign(claude, id, two)
                infer(codex, 200, false)
                infer(claude, 200, true)
                infer(codex, 429, false)
                endpoint.await()
            } finally {
                if (!endpoint.isCompleted) server.close()
            }

            val saved = report()
            check(saved["requests"] == 5L && saved["tests"] == 2L && saved["success"] == 3L)
            check(saved["failed"] == 2L && saved["totalMissing"] == 2L && saved["totalTokens"] == 18L)
            check(saved["inputTokens"] == 12L && saved["outputTokens"] == 6L)
            check(saved["damaged"] == false && saved["truncated"] == false && saved["overflow"] == false)
            check(saved["health"] == "RATE_LIMIT" && saved["healthStatus"] == 429 && saved["healthTest"] == false)
            val groups = (saved["groups"] as List<*>).map { it as Map<*, *> }
            check(groups.size == 3)
            fun group(client: String, model: String) = groups.single { it["client"] == client && it["model"] == model }
            check(group("PROBE", one)["test"] == true && group(codex.name, one)["requests"] == 2L)
            check(group(claude.name, two)["totalTokens"] == 6L)
            val restored = AccountProfiles(vault())
            check(restored.binding(codex)?.model == one && restored.binding(claude)?.model == two)
            val revoked = grant(claude)
            accounts.changeAccess(id, mapOf("visible" to listOf(codex.name)))
            check(runCatching { revoked.checked() }.exceptionOrNull() is IllegalStateException)
            val paused = grant(codex)
            paused.checked()
            accounts.changeAccess(id, mapOf("enabled" to false))
            check(runCatching { paused.checked() }.exceptionOrNull() is IllegalStateException && !probe())
            check(report() == saved)
            server.soTimeout = 250
            try {
                server.accept().close()
                error("存在未预期请求")
            } catch (_: SocketTimeoutException) {
                // 本人停用和助手撤权都没有向回环服务新建请求。
            }

            val files = AgentFiles(context)
            val key = files.names("channel_usage_").single()
            val plain = Base64.getDecoder().decode(checkNotNull(vault().get(key))).toString(Charsets.ISO_8859_1)
            val markers = listOf(secret, prompt, answer, failureText, route, base, revision, id)
            check(markers.none { it in plain || it in saved.toString() })
            for (name in listOf("profiles", key)) {
                val encrypted = checkNotNull(files.getString(name))
                check((markers + one + two).none { it in encrypted })
            }

            accounts.remove(id, ChannelAccess.editRevision(accounts.get(id)))
            check(files.names("channel_usage_").isEmpty())
            val replacement = create()
            val current = accounts.get(replacement).getString("revision")
            check(replacement != id && current != revision)
            check(accounts.get(replacement).getString("name") == "合成计量渠道")
            // 原渠道已删除和当前连接版本不匹配，两种迟到回执都不能建立账本。
            val late = ChannelUsage(UsageOutcome.SUCCESS, 200, false)
            accounts.recordUsage(id, revision, one, codex.name, late)
            accounts.recordUsage(replacement, revision, one, codex.name, late)
            check(report()["requests"] == 0L && files.names("channel_usage_").isEmpty())
            check(ChannelUsageLedger(vault()).summary(replacement, current, 30)["requests"] == 0L)
            windows(replacement, current)
        }

        // 历史样本只用于检查 UTC 日界和时间范围。设备时钟不变，样本不参与上游五次调用。
        private fun windows(channel: String, version: String) {
            val day = 86_400_000L
            val today = 20_000L * day
            for (age in listOf(30L, 29L, 7L, 6L, 1L, 0L)) {
                val at = today - age * day + if (age == 0L) 0L else day - 1L
                ChannelUsageLedger(vault()) { at }.record(channel, version, one, codex.name,
                    ChannelUsage(UsageOutcome.SUCCESS, 200, false, 1, 1, 2))
            }
            for ((days, expected) in mapOf(1 to 1L, 7 to 3L, 30 to 5L)) {
                val row = ChannelUsageLedger(vault()) { today }.summary(channel, version, days)
                check(row["days"] == days && row["requests"] == expected && row["totalTokens"] == expected * 2L)
                check(row["truncated"] == false && row["damaged"] == false)
            }
        }
    }
}
