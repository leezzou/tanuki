package com.tanuki.chat

import com.tanuki.ui.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionDetailsTest {
    @Test fun goalsAndProgressFollowOnlySelectedSession() {
        val state = DshNativeState(selectedId = "work", goal = GoalDockState("完成引导", GoalDockStatus.BLOCKED, "等待确认"),
            todos = TodoDockState(listOf(
                TodoDockItem("internal", "欢迎页", TodoDockItemStatus.COMPLETED),
                TodoDockItem("second", "选择 Agent", TodoDockItemStatus.IN_PROGRESS),
                TodoDockItem("third", "核对登录")
            )))
        fun project(s: DshNativeState) = dshFrame(s, DshComposerState(), DshApprovalState(), emptyList(), 0)
        val frame = project(state)
        assertEquals("受阻", frame["goalStatus"])
        assertEquals("等待确认", frame["goalDetail"])
        val items = frame["tasks"] as List<*>
        assertEquals(3, items.size)
        assertEquals(mapOf("text" to "欢迎页", "status" to "COMPLETED"), items[0])
        val next = project(DshNativeState(selectedId = "other"))
        assertEquals("", next["goal"])
        assertEquals(emptyList<Any>(), next["tasks"])
    }

    private class Fixture {
        var active = "read-only"
        var valid = true
        var wrong = false
        val writes = mutableListOf<String>()
        val permissions = SessionPermissions { method, args ->
            when (method) {
                "permissionPresets/catalog" -> JSONObject("""{"options":[{"value":"read-only","name":"Read"},{"value":"workspace-write","name":"Write"},{"value":"danger-full-access","name":"Danger"},{"value":"unsupported","name":"Vendor"}]}""")
                "session/projections" -> {
                    assertEquals("work", args.getJSONObject("request").getString("sessionId"))
                    JSONObject().put("values", JSONObject().put("permissions", JSONObject().put("currentValue", active)))
                }
                "permissionPresets/set" -> {
                    val request = args.getJSONObject("request")
                    assertEquals("work", request.getString("sessionId"))
                    val preset = request.getString("preset")
                    writes += preset
                    if (!wrong) active = preset
                    JSONObject().put("currentValue", active)
                }
                else -> error(method)
            }
        }
        suspend fun write(preset: String, confirm: Boolean = false, previous: String = "read-only") =
            permissions.select("work", previous, preset, confirm) { valid }
    }

    @Test fun noAutomaticOrUnknownPermissionChanges() = runBlocking {
        val f = Fixture()
        val view = f.permissions.read("work")
        assertEquals("read-only", view["current"])
        assertEquals(listOf("read-only", "workspace-write", "danger-full-access"), view["choices"])
        for (bad in listOf("custom", "auto", "unsupported", "danger-full-access", "read-only", "write\n/permission")) {
            assertTrue(runCatching { f.write(bad) }.isFailure)
        }
        assertTrue(f.writes.isEmpty())
        assertEquals("workspace-write", f.write("workspace-write"))
        assertEquals(listOf("workspace-write"), f.writes)
    }

    @Test fun permissionRequiresCurrentSelectionAndServerConfirmation() = runBlocking {
        val f = Fixture()
        f.valid = false
        assertTrue(runCatching { f.write("workspace-write") }.isFailure)
        f.valid = true
        assertTrue(runCatching { f.write("workspace-write", previous = "auto") }.isFailure)
        assertTrue(f.writes.isEmpty())
        f.wrong = true
        assertTrue(runCatching { f.write("workspace-write") }.isFailure)
        f.wrong = false
        assertEquals("danger-full-access", f.write("danger-full-access", confirm = true))
        assertFalse(relayChatAction("hubPermissions"))
        assertFalse(relayChatAction("hubSelectPermission"))
    }
}
