package com.tanuki.agents

import com.tanuki.runtime.RuntimeWorkspace
import com.tanuki.runtime.WorkspaceActivity
import com.tanuki.runtime.WorkspaceUse
import com.tanuki.runtime.WorkspaceView
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 只用临时项目、合成助手会话和真实工作区 JNI，不访问用户目录、账号或 CLI。 */
class ProjectEditDeviceTest {
    @get:Rule val temp = TemporaryFolder(
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.filesDir
    )

    private val root by lazy { temp.newFolder("workspaces") }
    private val project by lazy { File(root,"例子").also { check(it.mkdir()) } }
    private val file by lazy { File(project,"main.py").apply { writeText("original-旧🌱\r\n") } }
    private val thread = "synthetic-thread"
    private val program = "CODEX"
    private val grants by lazy { ProjectSelections().apply { grant(program,0,project.name) } }
    private val lock = Mutex()
    private val generation = MutableStateFlow(0L)
    private val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var changes = 0
    private var exclusiveAllowed = true
    private var activity = WorkspaceActivity()
    private var selected = Area()
    private var reserve: suspend (Int) -> Boolean = { true }

    private inner class Area : RuntimeWorkspace {
        override fun refusal(use: WorkspaceUse) = activity.refusal(use)
        override fun projectsRoot() = root
        override fun project(name: String) = File(root,name)
        override fun projects() = listOf(project.name)
        override fun resolve(view: WorkspaceView, relative: String): Path = error("不使用外部路径")
        override fun visibleMounts(view: WorkspaceView) = emptySet<String>()
        override fun allowsPayload(view: WorkspaceView, target: Path) = false
    }

    private val tools = ProjectTools({ selected }, { grants.current(it) },lock,generation,lifetime,
        { check(lock.isLocked); reserve(it) },
        { owner, apply -> check(lock.holdsLock(owner) && exclusiveAllowed); apply() },
        { changes++ })

    private fun begin(owner: String = thread): ProjectTurn =
        checkNotNull(tools.begin(owner,program,grants.current(program)))

    private suspend fun read(turn: ProjectTurn, target: File = file, allow: Boolean = true) =
        tools.invoke("workspace_read","read",JSONObject().put("path",target.relativeTo(project).path),
            project.name,{ true },turn) {
            assertFalse(lock.isLocked)
            assertNull(it.text)
            allow
        }

    private suspend fun version(turn: ProjectTurn, target: File = file): String =
        read(turn,target).getJSONObject("result").getString("version")

    private suspend fun propose(turn: ProjectTurn, token: String, text: String = "new-code\n",
                                path: String = file.name, grant: String = project.name): JSONObject =
        tools.invoke("workspace_write","propose_edit",
            JSONObject().put("path",path).put("expectedVersion",token).put("text",text),
            grant,{ true },turn) { error("生成草稿不能通过新建审批直接写文件") }

    private suspend fun pending(turn: ProjectTurn = begin(), text: String = "new-code\n"): ProjectDraft {
        val response = propose(turn,version(turn),text)
        check(response.getBoolean("ok")) { response.optJSONObject("error").toString() }
        tools.finish(turn)
        return tools.state.value.getValue(thread)
    }

    private fun denied(reply: JSONObject) {
        assertFalse(reply.getBoolean("ok"))
        assertFalse(reply.has("result"))
        assertFalse(reply.toString().contains("original-"))
    }

    @After fun clean() {
        lifetime.cancel()
        tools.clear()
        assertFalse(lock.isLocked)
        assertTrue(temp.root.listFiles()!!.none { it.name.startsWith(".douya-project-") })
    }

    @Test fun sameTurnReadIsRequiredAndTheReplyNeverContainsSourceOrApprovalId() = runBlocking {
        val turn = begin()
        val old = file.readText()
        denied(read(turn,allow = false))
        denied(propose(turn,"a".repeat(32)))
        val key = version(turn)
        assertTrue(key.matches(Regex("[a-f0-9]{32}")))
        val other = File(project,"same.py").apply { writeText(old) }
        denied(propose(turn,key,path = other.name))
        denied(propose(turn,key,grant = "elsewhere"))
        denied(propose(begin("different"),key))
        denied(propose(turn,key,text = old))
        val response = propose(turn,key)
        val draft = tools.state.value.getValue(thread)
        val result = response.getJSONObject("result")
        assertEquals("pending_review",result.getString("status"))
        assertFalse(result.getBoolean("applied"))
        assertEquals(setOf("project","path","status","applied","bytes"),result.keys().asSequence().toSet())
        assertFalse(listOf("original-","new-code",key,draft.id).any { it in response.toString() })
        assertFalse("original-" in draft.toString())
        assertEquals(old,draft.original)
        assertEquals("new-code\n",draft.text)
        assertEquals(program,draft.program)
        assertEquals(old,file.readText())
        denied(propose(turn,key))
        denied(propose(turn,version(turn),"other"))
        assertSame(draft,tools.state.value[thread])
        assertFalse(tools.dismiss("different",draft.id))
        assertFalse(tools.dismiss(thread,"forged"))
        assertEquals("draft_expired",tools.commit("different",draft.id) { true })
        assertEquals("draft_expired",tools.commit(thread,"forged") { true })
        assertTrue(tools.dismiss(thread,draft.id))
        assertEquals("draft_expired",tools.commit(thread,draft.id) { true })
        assertEquals(old,file.readText())
        assertEquals(0,changes)
    }

    @Test fun priorTurnStaleReadsAndRevokedScopesCannotMakeProposals() = runBlocking {
        val old = begin()
        val first = version(old)
        val latest = version(old)
        denied(propose(old,first))
        tools.finish(old)
        val current = begin()
        denied(propose(current,latest))
        denied(propose(old,latest))
        val key = version(current)
        grants.grant(program,1,null)
        grants.grant(program,2,project.name)
        denied(propose(current,key))
        val next = begin()
        val nextKey = version(next)
        selected = Area()
        denied(propose(next,nextKey))
        assertTrue(tools.state.value.isEmpty())
    }

    @Test fun onlyUserCommitAfterAllWritersExitChangesTheExactApprovedFile() = runBlocking {
        val old = file.readText()
        val next = "🌱".repeat(4096)
        activity = WorkspaceActivity(clients = true)
        val draft = pending(text = next)
        for (busy in listOf(WorkspaceActivity(clients = true),WorkspaceActivity(service = true),
            WorkspaceActivity(child = true),WorkspaceActivity(busy = true))) {
            activity = busy
            assertNotNull(tools.blocked(thread,draft.id))
            assertEquals("project_busy",tools.commit(thread,draft.id) { true })
            assertEquals(old,file.readText())
        }
        activity = WorkspaceActivity()
        lock.withLock {
            assertNotNull(tools.blocked(thread,draft.id))
            assertEquals("project_busy",tools.commit(thread,draft.id) { true })
        }
        exclusiveAllowed = false
        assertEquals("project_busy",tools.commit(thread,draft.id) { true })
        exclusiveAllowed = true
        assertNull(tools.blocked(thread,draft.id))
        assertEquals(old,file.readText())
        assertEquals("applied",tools.commit(thread,draft.id) { true })
        assertEquals(next,file.readText())
        assertEquals(1,changes)
        assertTrue(tools.state.value.isEmpty())
        assertEquals("draft_expired",tools.commit(thread,draft.id) { true })
    }

    @Test fun changedBytesOrReplacedInodeAreRejectedEvenOnTheSamePath() = runBlocking {
        val turn = begin()
        val key = version(turn)
        file.writeText("changed")
        denied(propose(turn,key))
        val draft = pending(turn)
        val time = file.lastModified()
        file.writeText("another")
        file.setLastModified(time)
        assertEquals("project_changed",tools.commit(thread,draft.id) { true })
        assertEquals("another",file.readText())
        val other = pending()
        val saved = File(project,"moved.py")
        check(file.renameTo(saved))
        file.writeText(saved.readText())
        assertEquals("project_changed",tools.commit(thread,other.id) { true })
        assertEquals("another",file.readText())
        assertEquals("another",saved.readText())
        assertEquals(0,changes)
    }

    @Test fun symlinkAndReplacedParentNeverReceiveACommit() = runBlocking {
        val draft = pending()
        val outside = temp.newFile("outside").apply { writeText("untouched") }
        val saved = File(project,"old.py")
        check(file.renameTo(saved))
        Files.createSymbolicLink(file.toPath(),outside.toPath())
        assertEquals("project_changed",tools.commit(thread,draft.id) { true })
        assertEquals("untouched",outside.readText())
        assertTrue(Files.isSymbolicLink(file.toPath()))
        denied(read(begin()))
        Files.delete(file.toPath())
        check(saved.renameTo(file))
        val other = pending()
        val moved = File(root,"renamed")
        check(project.renameTo(moved))
        check(project.mkdir())
        // 即使文件移回同一相对路径，已批准的上级目录也不再相同。
        check(File(moved,file.name).renameTo(file))
        assertEquals("project_changed",tools.commit(thread,other.id) { true })
        assertEquals(other.original,file.readText())
        assertEquals(0,changes)
    }

    @Test fun duplicateUserConfirmationsAndChangesDuringReservationAreFailClosed() = runBlocking {
        val draft = pending()
        val inside = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        reserve = { inside.complete(Unit); resume.await(); true }
        val first = async { tools.commit(thread,draft.id) { true } }
        withTimeout(3000) { inside.await() }
        assertEquals("project_busy",tools.commit(thread,draft.id) { true })
        file.writeText("external-change")
        resume.complete(Unit)
        assertEquals("project_changed",first.await())
        assertEquals("external-change",file.readText())
        assertEquals("draft_expired",tools.commit(thread,draft.id) { true })
        val next = pending()
        reserve = { tools.revokeProgram(program); true }
        assertEquals("draft_expired",tools.commit(thread,next.id) { true })
        assertEquals("external-change",file.readText())
        assertEquals(0,changes)
    }

    @Test fun aLateWriteAtTheFinalAuthorizationCannotBeOverwritten() = runBlocking {
        val draft = pending()
        var changedAtPublish = false
        val status = tools.commit(thread,draft.id) {
            // 变更刻意放在暂存刷盘后、发布系统调用前，必须由 JNI 最终复核拦截。
            if (temp.root.list().orEmpty().any { it.startsWith(".douya-project-") }) {
                file.writeText("late-change")
                changedAtPublish = true
            }
            true
        }
        assertTrue(changedAtPublish)
        assertEquals("project_changed",status)
        assertEquals("late-change",file.readText())
        assertEquals(0,changes)
        val revoked = pending()
        assertEquals("draft_expired",tools.commit(thread,revoked.id) {
            if (temp.root.list().orEmpty().any { it.startsWith(".douya-project-") }) tools.revoke(thread)
            true
        })
        assertEquals("late-change",file.readText())
        assertEquals(0,changes)
    }

    @Test fun readOnlyFilesHardLinksAndNonFilesAreNotReplaced() = runBlocking {
        val old = file.readText()
        check(file.setWritable(false,false))
        try {
            val draft = pending()
            assertEquals("edit_unavailable",tools.commit(thread,draft.id) { true })
            assertEquals(old,file.readText())
        } finally {
            check(file.setWritable(true,true))
        }
        val linked = pending()
        val alias = File(project,"alias.py")
        // Android 可能在系统调用层拒绝硬链接。在允许创建的文件系统验证提交也必须拒绝。
        try {
            Files.createLink(alias.toPath(),file.toPath())
            assertEquals("project_changed",tools.commit(thread,linked.id) { true })
            assertEquals(old,alias.readText())
            assertTrue(Files.isSameFile(file.toPath(),alias.toPath()))
            check(alias.delete())
        } catch (_: java.nio.file.AccessDeniedException) {
            assertFalse(alias.exists())
            tools.dismiss(thread,linked.id)
        }
        val target = pending()
        val moved = File(project,"previous.py")
        check(file.renameTo(moved))
        check(file.mkdir())
        assertEquals("project_changed",tools.commit(thread,target.id) { true })
        assertTrue(file.isDirectory)
        assertEquals(old,moved.readText())
        assertEquals(0,changes)
    }

    @Test fun sameVersionMayOnlyProposeOnceAndStaleTokensAreBounded() = runBlocking {
        val turn = begin()
        val key = version(turn)
        repeat(8) { i ->
            val source = File(project,"fixture$i.txt").apply { writeText("x") }
            version(turn,source)
        }
        denied(propose(turn,key))
        assertEquals(8,turn.reads.size)
        val next = version(turn)
        val first = async { propose(turn,next,"first") }
        val second = async { propose(turn,next,"second") }
        assertEquals(1,listOf(first.await(),second.await()).count { it.getBoolean("ok") })
        assertEquals(1,tools.state.value.size)
        tools.finish(turn)
        assertTrue(turn.reads.isEmpty())
        assertEquals(0,changes)
    }

    @Test fun movingAwayAndBackToTheSameBackendPurgesReadsAndDrafts() = runBlocking {
        val turn = begin("another")
        val token = version(turn)
        val first = pending()
        generation.value++
        generation.value++
        assertTrue(tools.state.value.isEmpty())
        denied(propose(turn,token))
        assertEquals("draft_expired",tools.commit(thread,first.id) { true })
        val current = pending()
        assertSame(current,tools.state.value[thread])
        assertEquals("applied",tools.commit(thread,current.id) { true })
    }

    @Test fun noStorageNoPermissionAndBackendChangesNeverWriteOrRetry() = runBlocking {
        val old = file.readText()
        val draft = pending()
        reserve = { false }
        assertEquals("insufficient_storage",tools.commit(thread,draft.id) { true })
        reserve = { true }
        assertEquals("draft_expired",tools.commit(thread,draft.id) { true })
        assertEquals("draft_expired",tools.commit(thread,pending().id) { false })
        val other = pending()
        selected = Area()
        assertEquals("draft_expired",tools.commit(thread,other.id) { true })
        val stale = pending()
        grants.grant(program,1,null)
        grants.grant(program,2,project.name)
        assertEquals("draft_expired",tools.commit(thread,stale.id) { true })
        val revoked = pending()
        tools.revoke(thread)
        assertEquals("draft_expired",tools.commit(thread,revoked.id) { true })
        val reset = pending()
        tools.clear()
        assertEquals("draft_expired",tools.commit(thread,reset.id) { true })
        assertTrue(tools.state.value.isEmpty())
        assertEquals(old,file.readText())
        assertEquals(0,changes)
    }
}
