// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

/** 仅用内存合成账号。模拟发送标记和真实 SSE 字节，不连接远端。 */
class UsageRoutingTest {
    private var failWrites = false
    private val memory = InMemoryPlanVault()
    private val vault = object : SecretVault by memory {
        override fun put(name: String, value: String) {
            if (failWrites) throw IOException("合成存储失败")
            memory.put(name, value)
        }
    }
    private val profiles = AccountProfiles(vault)
    private val id = "plan-" + "d".repeat(32)
    private val model = "model-one"
    private val choice: PlanSelection
    private val answer = """data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":3,"output_tokens":2}}}

""".toByteArray()

    init {
        PlanRegistration("oaiapp_test", "synthetic").withTokens(syntheticGrant(), 1000, false).write(vault, id)
        profiles.plan(id, mapOf(model to "One"), renewed = true)
        profiles.changeAccess(id, mapOf("visible" to listOf(ChannelAccess.DSH)))
        choice = PlanSelection(id, profiles.get(id).getString("revision"), model, ChannelAccess.DSH)
    }

    // 启用 JVM 断言时，协程会为恢复异步堆栈复制异常，并将原始异常保存在 cause。
    private fun assertOriginal(expected: Throwable, actual: Throwable?) {
        if (actual === expected) return
        assertEquals(expected.javaClass, actual?.javaClass)
        assertEquals(expected.message, actual?.message)
        assertSame(expected, actual?.cause)
    }

    private fun summary() = ChannelUsageLedger(vault).summary(id, choice.revision, 1)
    private suspend fun send(action: suspend (() -> Unit, OutputStream) -> Unit) =
        profiles.streamMeasuredHosted(choice, "responses", {}, ByteArrayOutputStream(), stream = action)

    @Test fun dshReceivesOneUnmodifiedStreamAndRestrictedCallIsExcluded() = runBlocking {
        var attempts = 0
        val api = object : PlanApi {
            override fun exchange(form: Map<String, String>) = error("无续期")
            override fun keys() = error("无密钥")
            override fun list(token: String) = error("无目录")
            override fun revoke(form: Map<String, String>) = error("无注销")
            override suspend fun stream(token: String, payload: ByteArray, started: () -> Unit, output: OutputStream) {
                attempts++
                started()
                output.write(answer)
            }
        }
        val broker = PlanBroker(vault, api, { 1001L })
        val output = ByteArrayOutputStream()
        val body = ModelProbes.prompt(model, true)
        assertTrue(runCatching { broker.stream(choice.copy(agent = "CODEX"), body, {}, output) }.isFailure)
        assertEquals(0L, summary()["requests"])
        broker.stream(choice, body, {}, output)
        assertArrayEquals(answer, output.toByteArray())
        val result = summary()
        assertEquals(1, attempts)
        assertEquals(1L, result["success"])
        assertEquals(5L, result["totalTokens"])
        assertEquals(0L, result["tests"])
        assertEquals("DSH", ((result["groups"] as List<*>).single() as Map<*, *>)["client"])
    }

    @Test fun refusalTakesPrecedenceInProbesAndRemainsDistinctFromPermissions() = runBlocking {
        val output = ProbeReply()
        val privateText = "fixture-refusal"
        profiles.streamMeasuredHosted(choice, "responses", {}, output) { started, body ->
            started()
            body.write((
                """data: {"type":"response.output_text.delta","delta":"x"}""" + "\n\n" +
                    """data: {"type":"response.completed","response":{"status":"completed","output":[{"role":"assistant","content":[{"type":"refusal","refusal":"$privateText"}]}]}}""" +
                    "\n\ndata: [DONE]\n\n"
                ).toByteArray())
        }
        assertEquals(ProbeReply.State.REFUSAL, output.check("responses", true))
        assertEquals("REFUSAL", summary()["health"])
        assertTrue(privateText !in summary().toString())
        output.clear()
        assertEquals(ProbeReply.State.EMPTY, output.check("responses", true))
    }

    @Test fun preflightNetworkHttpWrongMimeAndStreamBreakAreDistinct() = runBlocking {
        val failure = IOException("合成异常，仅传递给原调用者")
        assertOriginal(failure, runCatching { send { _, _ -> throw failure } }.exceptionOrNull())
        assertEquals(0L, summary()["requests"])
        assertOriginal(failure, runCatching { send { _, _ ->
            currentCoroutineContext()[UsageDispatch]!!.sent = true
            throw failure
        } }.exceptionOrNull())
        assertEquals("NETWORK", summary()["lastOutcome"])
        val limit = PlanApiFailure(403, limited = true)
        assertOriginal(limit, runCatching { send { _, _ -> throw limit } }.exceptionOrNull())
        assertEquals("RATE_LIMIT", summary()["lastOutcome"])
        assertEquals(403, summary()["lastStatus"])
        val mime = PlanApiFailure(502)
        assertOriginal(mime, runCatching { send { _, _ ->
            currentCoroutineContext()[UsageDispatch]!!.status = 200
            throw mime
        } }.exceptionOrNull())
        assertEquals("PROTOCOL", summary()["lastOutcome"])
        assertEquals(200, summary()["lastStatus"])
        assertOriginal(failure, runCatching { send { ready, _ -> ready(); throw failure } }.exceptionOrNull())
        assertEquals("INTERRUPTED", summary()["lastOutcome"])
        assertEquals(4L, summary()["failed"])
    }

    @Test fun timeoutDoesNotHideUnderExplicitCancellation() = runBlocking {
        val cancel = CancellationException("合成取消")
        assertOriginal(cancel, runCatching { send { ready, _ -> ready(); throw cancel } }.exceptionOrNull())
        assertEquals(1L, summary()["cancelled"])
        withTimeoutOrNull(300) { send { ready, _ -> ready(); awaitCancellation() } }
        assertEquals(1L, summary()["cancelled"])
        assertEquals(1L, summary()["failed"])
        assertEquals("INTERRUPTED", summary()["health"])
    }

    @Test fun storageFailureCannotBreakOrRepeatTheOriginalRequest() = runBlocking {
        val sink = ByteArrayOutputStream()
        failWrites = true
        var attempts = 0
        profiles.streamMeasuredHosted(choice, "responses", {}, sink) { ready, output ->
            attempts++
            ready()
            output.write(answer)
        }
        assertEquals(1, attempts)
        assertArrayEquals(answer, sink.toByteArray())
        val original = IOException("原始传输失败")
        assertOriginal(original, runCatching { send { ready, _ -> ready(); throw original } }.exceptionOrNull())
        assertEquals(0L, summary()["requests"])
    }
}
