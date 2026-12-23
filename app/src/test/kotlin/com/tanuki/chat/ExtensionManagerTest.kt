package com.tanuki.chat

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExtensionManagerTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun mcpUsesHostRevisionAndDoesNotReturnPrivateConfiguration() = runBlocking {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val profile = JSONObject("""{
          "writable":true,"namespaces":[{"ns":"mcp-manager","revision":17,
            "value":{"servers":{"shared":{"transport":"streamable-http","url":"https://private.invalid/","headers":{"X-Auth":"hidden-value"}},"mine":{"command":"hidden-command"}}},
            "user":{"servers":{"shared":{},"mine":{}}},"base":{"servers":{"shared":{}}}
          }]}""")
        val manager = HubExtensions({ method, args ->
            calls.add(method to args)
            when (method) {
                "settings/describe" -> profile
                "skills/list" -> JSONObject("""{"skills":[{"name":"test","description":"示例","path":"hidden-path"}]}""")
                "mcpManager/probe" -> JSONObject("""{"ok":true,"durationMs":5,"toolNames":["hidden-tool"]}""")
                else -> JSONObject()
            }
        }, null) { true }
        val listed = manager.handle("hubExtList", emptyMap<String, Any>(), "selected") as Map<*, *>
        assertNull(listed["managed"])
        assertFalse(listed.toString().contains("hidden"))
        assertFalse(listed.toString().contains("private.invalid"))
        assertEquals("selected", calls.last().second.getJSONObject("request").getString("sessionId"))
        val request = mapOf("name" to "mine", "revision" to 17)
        suspend fun edit(args: Map<String, Any>) = manager.handle("hubExtServer", request + args, "selected")
        for (bad in listOf(
            mapOf("op" to "remove", "name" to "shared"),
            mapOf("op" to "remove", "revision" to 16),
            mapOf("op" to "create", "name" to "MINE", "command" to "bad", "args" to emptyList<String>()),
            mapOf("op" to "create", "name" to "__proto__"),
            mapOf("op" to "create", "name" to "new", "http" to true, "url" to "https://user@test.invalid"),
        )) assertTrue(runCatching { edit(bad) }.isFailure)
        assertFalse(calls.any { it.first == "settings/mutate" })
        edit(mapOf("op" to "enabled", "enabled" to false))
        assertEquals("settings/mutate", calls.last().first)
        val change = calls.last().second
        assertEquals("mcp-manager", change.getString("ns"))
        assertEquals(17, change.getInt("expectedRevision"))
        val delta = change.getJSONArray("ops").getJSONObject(0)
        assertEquals("""["servers","mine","enabled"]""", delta.getJSONArray("path").toString())
        assertFalse(delta.getBoolean("value"))
        edit(mapOf("op" to "create", "name" to "demo", "command" to "demo", "args" to listOf("a b", "--json")))
        val server = calls.last().second.getJSONArray("ops").getJSONObject(0).getJSONObject("value")
        assertEquals("stdio", server.getString("transport"))
        assertEquals("a b", server.getJSONArray("args").getString(0))
        assertFalse(server.getBoolean("enabled"))
        val probe = edit(mapOf("op" to "probe")) as Map<*, *>
        assertEquals(1, probe["count"])
        assertFalse(probe.toString().contains("hidden-tool"))
        edit(mapOf("op" to "restart"))
        assertEquals("mcpManager/restart", calls.last().first)
        edit(mapOf("op" to "remove"))
        assertEquals("unset", calls.last().second.getJSONArray("ops").getJSONObject(0).getString("op"))
        profile.put("writable", false)
        assertTrue(runCatching { edit(mapOf("op" to "remove")) }.isFailure)
    }

    @Test fun onlyUnchangedLocalSkillsCanBeRemoved() {
        val data = tmp.newFolder("dsh").toPath()
        val local = LocalSkillFiles(data, tmp.root.toPath().resolve("records")) { SkillDirectory(it) }
        assertTrue(local.owned().isEmpty())
        assertFalse(Files.exists(data.resolve("skills")))
        for (name in listOf("..", ".", "sub/name", "../escape", "/tmp", "bad\nname"))
            assertTrue(runCatching { local.add(name, "说明", "内容") }.isFailure)
        assertTrue(runCatching { local.add("test", "说明\n---", "内容") }.isFailure)
        local.add("mine", "说明", "说明内容")
        assertEquals(listOf("mine"), local.owned())
        assertTrue(runCatching { local.add("mine", "重复", "拒绝") }.isFailure)
        local.remove("mine")
        assertTrue(local.owned().isEmpty())
        val folder = data.resolve("skills")
        Files.createDirectory(folder.resolve("manual"))
        val manual = Files.write(folder.resolve("manual/SKILL.md"), "已有内容".toByteArray())
        assertTrue(runCatching { local.remove("manual") }.isFailure)
        assertTrue(runCatching { local.add("manual", "说明", "不可覆盖") }.isFailure)
        local.add("changed", "说明", "内容")
        Files.write(folder.resolve("changed/SKILL.md"), "已手动编辑".toByteArray())
        assertTrue(runCatching { local.remove("changed") }.isFailure)
        local.add("extra", "说明", "内容")
        Files.createFile(folder.resolve("extra/notes"))
        assertTrue(runCatching { local.remove("extra") }.isFailure)
        local.add("link", "说明", "内容")
        val link = folder.resolve("link/SKILL.md")
        Files.delete(link)
        Files.createSymbolicLink(link, manual)
        assertTrue(runCatching { local.remove("link") }.isFailure)
        assertEquals("已有内容", Files.readAllLines(manual).single())
        assertTrue(local.owned().isEmpty())
    }

    @Test fun linkedSkillRootAndRemoteWritesAreRejected() = runBlocking {
        val data = tmp.newFolder("dsh").toPath()
        val other = tmp.newFolder("external").toPath()
        Files.createSymbolicLink(data.resolve("skills"), other)
        val local = LocalSkillFiles(data, tmp.root.toPath().resolve("records")) { SkillDirectory(it) }
        assertTrue(runCatching { local.add("bad", "说明", "内容") }.isFailure)
        assertFalse(Files.exists(other.resolve("bad")))
        val remote = HubExtensions({ _, _ -> error("不应调用") }, null) { true }
        assertTrue(runCatching {
            remote.handle("hubExtSkill", mapOf("op" to "create", "name" to "bad",
                "description" to "说明", "body" to "内容"), "selected")
        }.isFailure)
    }
}
