// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** 只供 JVM 夹具和上层假端口测试使用，所有标识都与用户的配对无关。 */
internal object HostWireFixture {
    const val HOST = "12121212-3456-4111-8111-121212121212"
    const val DEVICE = "13131313-3456-4111-8111-131313131313"
    const val REVISION = "14141414-3456-4111-8111-141414141414"
    const val SESSION = "15151515-3456-4111-8111-151515151515"
    val pin = opaque(1)
    val invite = opaque(2)
    val secret = opaque(3)
    val workspace = opaque(4)

    private fun opaque(seed: Int): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + seed).toByte() })

    fun link(address: String = "127.0.0.1", port: Int = 48428, fingerprint: String = pin) =
        "douya-host://$address:$port/v1/$HOST#$fingerprint.$invite"

    fun credential(
        hostId: String = HOST,
        deviceId: String = DEVICE,
        port: Int = 48428,
        fingerprint: String = pin,
        agents: List<String> = listOf("CODEX", "CLAUDE"),
        permissions: List<String> = listOf("chat"),
    ) = HostCredential(
        deviceId = deviceId,
        hostId = hostId,
        address = "127.0.0.1",
        port = port,
        fingerprint = fingerprint,
        label = "测试电脑",
        platform = "linux",
        workspaceId = workspace,
        cwd = "/synthetic/workspace",
        revision = REVISION,
        agents = agents,
        permissions = permissions,
        secret = secret,
    )

    fun paired() = JSONObject()
        .put("version", 1).put("hostId", HOST).put("name", "测试电脑")
        .put("platform", "linux").put("arch", "x64").put("workspaceId", workspace)
        .put("cwd", "/synthetic/workspace").put("revision", REVISION)
        .put("deviceId", DEVICE).put("secret", secret).put("agents", JSONArray().put("CODEX"))
        .put("permissions", JSONArray().put("chat")).put("capabilities", JSONArray().put("chat"))
        .put("inheritsExtensions", false).put("uptimeSeconds", 2).put("memoryBytes", 10)

    fun reply(call: HostCall, result: JSONObject = JSONObject()) = JSONObject()
        .put("v", 1).put("hostId", HOST).put("id", call.id).put("agentId", call.agentId)
        .put("sessionId", call.sessionId).put("taskId", call.taskId).put("seq", call.seq).put("result", result)

    fun summary(seq: Long = 0, task: String = "") = JSONObject()
        .put("agentId", "CODEX").put("sessionId", SESSION).put("taskId", task)
        .put("workspaceId", workspace).put("seq", seq).put("floor", 0).put("updatedAt", 10)
        .put("state", if (task.isEmpty()) "idle" else "running")
        .put("closed", false).put("requiresNewSession", false).put("title", "测试会话").put("model", "")

    fun checkRedacted(text: String) {
        assertTrue(listOf(pin, invite, secret, "douya-host://", "sensitive-fixture").none { it in text })
    }

    suspend fun failure(code: String, block: suspend () -> Unit) {
        try {
            block()
            throw AssertionError("预期失败")
        } catch (error: HostFailure) {
            assertEquals(code, error.code)
            assertTrue(error.cause == null && error.suppressed.isEmpty())
            checkRedacted(error.toString())
        }
    }
}
