package com.tanuki.chat

import com.tanuki.tools.TeamPromptDenied
import com.tanuki.tools.ToolsApi
import com.tanuki.web.DshConnectionState
import com.tanuki.web.DshLiveEvent
import com.tanuki.web.DshModelSelection
import com.tanuki.web.DshTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 只用合成投影。实际委派经过 ToolsApi 的父子核验与投递分支，不启动 DSH。 */
class DshTeamGrantTest {
    private val profiles = AccountProfiles(InMemoryPlanVault())
    private val channel = mapOf(
        "provider" to "openai", "name" to "测试", "apiKey" to "fixture-a",
        "model" to "first", "models" to listOf("first", "second"),
        "agents" to emptyList<String>(), "visible" to listOf("DSH")
    )
    private val id = profiles.save(channel).also { profiles.linked(it, true) }
    private fun route(provider: String, model: String) = JSONObject().put("provider", provider).put("model", model)
    private var lead = route("douya-$id", "first")
    private var member: JSONObject? = route("host", "own-model")
    private var current = true
    private var sequence = 9L
    private var read: (String) -> Unit = {}
    private var memberEcho = "member"
    private var leadEcho = "lead"
    private var accepted = true
    private val writes = mutableListOf<String>()
    private val host = object : DshTransport {
        override val connection = MutableStateFlow(DshConnectionState.CONNECTED)
        override fun live(sessionId: String) = emptyFlow<DshLiveEvent>()
        override fun reset() = Unit
        override suspend fun call(method: String, args: JSONObject): Any {
            if (method == "session/projections") {
                val session = args.getJSONObject("request").getString("sessionId")
                check(session == "lead" || session == "member")
                val next = if (session == "lead") lead else member
                val catalog = JSONArray().put(JSONObject().put("id", "member").put("mode", "continuable"))
                val values = JSONObject().put("subagentCatalog", catalog)
                    .put("modelSelection", JSONObject().put("next", next).put("lastUsed", lead))
                read(session)
                return JSONObject().put("kind", "sequenced").put("asOfSeq", sequence)
                    .put("sessionId", if (session == "lead") leadEcho else memberEcho).put("values", values)
            }
            writes += method
            return when (method) {
                "session/prompt" -> JSONObject().put("accepted", accepted)
                "subagents/prompt" -> JSONObject().put("messageId", "approved")
                else -> error("不应代为选模或写入设置")
            }
        }
    }

    private suspend fun prompt(child: String? = null) {
        ToolsApi(host::call).prompt("lead", child, if (child == null) "queue" else "steer", "委派") {
            parent, target, submit ->
            host.submitLocalTeam(profiles, parent, target, { current }, submit)
        }
    }

    private suspend fun denied(child: String? = null) {
        val before = writes.toList()
        val failure = runCatching { prompt(child) }.exceptionOrNull()
        assertTrue(failure is TeamPromptDenied && failure.child == (child != null))
        assertEquals(before, writes)
    }

    private fun receipt(session: String = "lead") =
        DshModelAck(session, DshModelSelection("douya-$id", "first"), id, profiles.get(id).getString("revision"))

    @Test fun 主会话换模失败时委派和续聊都不能使用仍可用的旧渠道() = runBlocking {
        val pick = receipt().copy(selection = DshModelSelection("douya-$id", "second"))
        profiles.waiting.begin(pick)
        denied()
        denied("member")
        profiles.waiting.confirm(pick, sequence)
        denied()
        denied("member")
        assertTrue(writes.isEmpty())
    }

    @Test fun 团队不抢占离线预选也不消费主会话首发回执() = runBlocking {
        val pick = receipt()
        profiles.waiting.remember(id, "first", pick.revision!!)
        denied("member")
        denied()
        assertEquals("", profiles.waiting.inspect("lead")?.owner)
        profiles.waiting.begin(pick)
        profiles.waiting.confirm(pick, sequence)
        val before = profiles.waiting.receipt("lead")
        denied("member")
        member = route("douya-$id", "second")
        prompt("member")
        prompt()
        assertEquals(listOf("subagents/prompt", "session/prompt"), writes)
        assertEquals("lead", profiles.waiting.inspect("lead")?.owner)
        assertEquals(before, profiles.waiting.receipt("lead"))
        sequence--
        denied("member")
    }

    @Test fun 无绑定主机可发但子模型缺失或回显会话错误时不借用父模型() = runBlocking {
        lead = route("host", "private")
        prompt()
        prompt("member")
        member = null
        denied("member")
        member = route("host", "private")
        memberEcho = "lead"
        denied("member")
        memberEcho = "member"
        member = route("douya-missing", "private")
        denied("member")
        member = route("host", "private").put("provider", false)
        denied("member")
        assertEquals(listOf("session/prompt", "subagents/prompt"), writes)
    }

    @Test fun 成员的失败回执和模型限制不影响主会话但阻止续聊() = runBlocking {
        lead = route("douya-$id", "second")
        member = route("douya-$id", "first")
        val pick = receipt("member")
        profiles.waiting.begin(pick)
        denied("member")
        prompt()
        profiles.waiting.confirm(pick, sequence)
        prompt("member")
        val changed = profiles.changeAccess(id, mapOf("modelAccess" to mapOf("DSH" to listOf("second"))))
        // 主、子共用同一渠道。等待主机确认时两边都要暂停，确认后仅允许仍有使用权的主模型。
        denied("member")
        denied()
        assertTrue(profiles.scopeApplied(changed))
        denied("member")
        prompt()
        assertEquals(listOf("session/prompt", "subagents/prompt", "session/prompt"), writes)
        assertNotNull(profiles.waiting.receipt("member"))
    }

    @Test fun 两个已授权的渠道也不能在主对话换号后向旧成员计费() = runBlocking {
        val old = profiles.save(channel + mapOf("name" to "旧渠道", "apiKey" to "fixture-old"))
        check(old != id)
        profiles.linked(old, true)
        member = route("douya-$old", "first")
        denied("member")
        lead = route("douya-$old", "second")
        prompt("member")
        assertEquals(listOf("subagents/prompt"), writes)
    }

    @Test fun 重新选择后同地址换密钥也要重新授权() = runBlocking {
        val pick = receipt()
        profiles.waiting.begin(pick)
        profiles.waiting.confirm(pick, sequence)
        profiles.save(channel + mapOf("apiKey" to "fixture-b", "id" to id))
        assertTrue(profiles.scopeApplied(profiles.get(id)))
        denied()
        denied("member")
    }

    @Test fun 读取成员期间主助手撤权或切换主机都不发送() = runBlocking {
        read = { if (it == "member") current = false }
        denied("member")
        current = true
        member = route("douya-$id", "second")
        read = { if (it == "member") profiles.changeAccess(id, mapOf("enabled" to false)) }
        denied("member")
        denied()
        assertTrue(writes.isEmpty())
    }

    @Test fun 取消授权检查不能吞掉取消或重发() = runBlocking {
        read = { if (it == "member") throw CancellationException() }
        assertTrue(runCatching { prompt("member") }.exceptionOrNull() is CancellationException)
        assertTrue(writes.isEmpty())
    }

    @Test fun 父会话回显不符不能查询成员更不能投递() = runBlocking {
        val sessions = mutableListOf<String>()
        leadEcho = "other"
        read = { sessions += it }
        assertTrue(runCatching { prompt("member") }.isFailure)
        assertEquals(listOf("lead"), sessions)
        assertTrue(writes.isEmpty())
    }

    @Test fun 已核准但投递失败不能误报授权或自动重试() = runBlocking {
        accepted = false
        val failure = runCatching { prompt() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException && failure !is TeamPromptDenied)
        assertEquals(listOf("session/prompt"), writes)
    }
}
