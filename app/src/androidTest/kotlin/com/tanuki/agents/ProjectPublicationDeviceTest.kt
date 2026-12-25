package com.tanuki.agents

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 仅在临时非共享目录中调用正式 JNI。模拟原子发布成功后到结果回传前的变更。 */
class ProjectPublicationDeviceTest {
    @get:Rule val temp = TemporaryFolder(
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.filesDir
    )

    @Test fun uncertainResultsDoNotOverwriteOrLeakAnyContents(): Unit = runBlocking {
        val workspace = temp.newFolder("workspaces")
        val project = File(workspace,"demo").apply { check(mkdir()) }
        for (scenario in listOf("refresh","revoke","changed","replaced","success")) {
            val target = File(project,"$scenario.txt")
            val old = "演示内容 🌱"
            val other = "第三方修改"
            var approvals = 0
            var notifications = 0
            var active = true
            val broker = ProjectBroker(workspace, Mutex(), { true }, { true }) {
                notifications++
                assertEquals(old,target.readText())
                when (scenario) {
                    "refresh" -> error("合成异常")
                    "revoke" -> active = false
                    "changed" -> target.writeText(other)
                    "replaced" -> {
                        check(target.renameTo(File(project,"previous")))
                        target.writeText(other)
                    }
                    else -> Unit
                }
            }
            suspend fun create() = broker.invoke("workspace_write","create",
                JSONObject().put("text",old).put("path",target.name), project.name, { active }) {
                    approvals++
                    it.text == old && it.path == target.name && it.project == project.name
                }
            val reply = create()
            if (scenario == "success") {
                assertTrue(reply.getBoolean("ok") && reply.getJSONObject("result").getBoolean("created"))
            } else {
                assertFalse(reply.getBoolean("ok"))
                assertEquals(2,reply.length())
                val error = reply.getJSONObject("error")
                assertEquals(1,error.length())
                assertEquals("create_uncertain",error.getString("code"))
            }
            active = true
            assertFalse(create().getBoolean("ok"))
            assertEquals(1,approvals)
            assertEquals(1,notifications)
            assertEquals(if (scenario in listOf("changed","replaced")) other else old,target.readText())
            assertTrue(temp.root.listFiles()!!.none { it.name.startsWith(".douya-project-") })
        }
    }
}
