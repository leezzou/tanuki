package com.tanuki.agents

import com.tanuki.runtime.AesGcmSecretVault
import com.tanuki.runtime.RuntimeWorkspace
import com.tanuki.runtime.UntrackedRuntimeChildren
import com.tanuki.runtime.WorkspaceActivity
import com.tanuki.runtime.WorkspaceUse
import com.tanuki.runtime.WorkspaceView
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 仅用新建临时目录、合成文件和随机测试密钥。通过真实 JNI 模拟私有目录中断后的状态。 */
class ProjectRecoveryDeviceTest {
    @get:Rule val temp = TemporaryFolder(
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.filesDir
    )
    private val old = "原始 🌱\r\n"
    private val replacement = "修改\n"
    private val root by lazy { temp.newFolder("workspaces") }
    private val project by lazy { File(root,"示例").also { check(it.mkdir()) } }
    private val file by lazy { File(project,"main.kt").apply { writeText(old) } }
    private val marker = recoveryToken()
    private val source by lazy { File(temp.root,".douya-project-$marker") }
    private val receipt by lazy { File(temp.root,".douya-receipt-$marker") }
    private val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
    private fun journal() = RecoveryJournal { AesGcmSecretVault(key,it) }
    private val lock = Mutex()
    private val generation = MutableStateFlow(0L)
    private var selected = Area()
    private var activity = WorkspaceActivity()
    private var reserve: suspend (Int) -> Boolean = { true }
    private var local = true
    private var untracked = false
    private var refreshError = false
    private var changes = 0

    private inner class Area : RuntimeWorkspace {
        override fun refusal(use: WorkspaceUse) = activity.refusal(use)
        override fun projectsRoot() = root
        override fun project(name: String) = File(root,name)
        override fun projects() = listOf(project.name)
        override fun resolve(view: WorkspaceView, relative: String): Path = error("不使用其他目录")
        override fun visibleMounts(view: WorkspaceView) = emptySet<String>()
        override fun allowsPayload(view: WorkspaceView, target: Path) = false
    }

    private fun recovery(journal: RecoveryJournal = journal()) = ProjectRecovery(
        temp.root,{ selected },generation,lock,{ local },{ check(lock.isLocked); reserve(it) },
        { owner, run ->
            check(lock.holdsLock(owner))
            if (untracked) throw UntrackedRuntimeChildren()
            run()
        },
        { changes++; check(!refreshError) },journal
    )

    /** 仅关闭描述符，故意不调用原件回收与暂存收尾，等同于进程在交换前或交换后退出。 */
    private fun interrupted(exchange: Boolean) {
        val fds = mutableListOf<Int>()
        fun hold(fd: Int) = fd.also { check(it >= 0); fds.add(it) }
        val name = "douya-project-$marker".toByteArray()
        val after = replacement.toByteArray()
        try {
            val base = hold(ProjectFiles.base(temp.root.absolutePath.toByteArray()))
            val projects = hold(ProjectFiles.child(base,root.name.toByteArray(),false))
            val parent = hold(ProjectFiles.child(projects,project.name.toByteArray(),false))
            val target = hold(ProjectFiles.child(parent,file.name.toByteArray(),true))
            val stamp = checkNotNull(ProjectFiles.stamp(target))
            val revision = ProjectRevision(project.name,file.name,old,stamp.toList(),
                fds.map { checkNotNull(ProjectFiles.identity(it)).toList() })
            val draft = hold(ProjectFiles.stage(base,name,after))
            assertTrue(ProjectFiles.prepareEdit(base,name,draft,target))
            val meta = journal().seal("douya-project-$marker",revision,
                checkNotNull(ProjectFiles.identity(draft)).toList(),after)
            hold(ProjectFiles.receipt(base,name,meta))
            if (exchange) assertEquals(1,ProjectFiles.exchange(base,name,parent,file.name.toByteArray(),
                draft,target,stamp,old.toByteArray(),after))
        } finally {
            fds.asReversed().forEach { ProjectFiles.release(it) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun items(service: ProjectRecovery): List<Map<String,Any?>> {
        val result = service.list()
        assertEquals("ok",result["status"])
        return result["items"] as List<Map<String,Any?>>
    }

    private suspend fun preview(service: ProjectRecovery): Map<String,Any?> {
        val row = items(service).single()
        return service.preview(row["id"] as String).also { assertEquals("ok",it["status"]) }
    }

    private suspend fun save(service: ProjectRecovery, info: Map<String,Any?>) =
        service.save(info["ticket"] as String)["status"]

    @Test fun exchangeLeavesUniqueOriginalRecoverableOnlyAsANewCopy() = runBlocking {
        interrupted(true)
        assertEquals(replacement,file.readText())
        val evidence = receipt.readBytes()
        val service = recovery()
        val row = items(service).single()
        assertEquals("original",row["kind"])
        assertEquals(project.name,row["project"])
        assertEquals(file.name,row["path"])
        assertEquals(old.toByteArray().size,row["bytes"])
        assertFalse(row.toString().contains(marker))
        assertFalse(row.containsKey("text"))
        val info = service.preview(row["id"] as String)
        assertEquals(old,info["text"])
        val output = File(root,info["name"] as String)
        assertTrue(output.name.matches(Regex("""恢复副本-[0-9a-f]{32}\.txt""")))
        assertFalse(output.exists())
        val actual = service.save(info["ticket"] as String)
        assertEquals("saved",actual["status"])
        assertEquals(output.name,actual["name"])
        assertEquals("changed",save(service,info))
        assertEquals(1,changes)
        assertEquals(old,output.readText())
        assertEquals(replacement,file.readText())
        assertEquals(old,source.readText())
        assertArrayEquals(evidence,receipt.readBytes())
        assertEquals("original",items(recovery()).single()["kind"])
    }

    @Test fun beforeExchangePreviewIsMarkedStagedAndDismissalNeverCreatesAFile() = runBlocking {
        interrupted(false)
        val service = recovery()
        assertEquals("staged",items(service).single()["kind"])
        val info = preview(service)
        assertEquals(replacement,info["text"])
        service.dismiss()
        assertEquals("changed",save(service,info))
        assertEquals(old,file.readText())
        assertEquals(replacement,source.readText())
        assertTrue(receipt.isFile)
        assertEquals(listOf(project),root.listFiles()!!.toList())
    }

    @Test fun lostKeyMissingReceiptOrDamagedProofNeverInventAnOrigin() = runBlocking {
        interrupted(true)
        val otherKey = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        suspend fun unknown(service: ProjectRecovery) {
            val row = items(service).single()
            assertEquals(setOf("kind","id","modifiedMs","bytes"),row.keys)
            assertEquals("unknown",row["kind"])
            assertEquals(old,service.preview(row["id"] as String)["text"])
            service.dismiss()
        }
        unknown(recovery(RecoveryJournal { AesGcmSecretVault(otherKey,it) }))
        unknown(recovery(RecoveryJournal { error("不可解密") }))
        receipt.writeBytes(byteArrayOf(1,2,3))
        unknown(recovery())
        assertTrue(receipt.renameTo(File(temp.root,"不符合格式的收据")))
        val service = recovery()
        unknown(service)
        val info = preview(service)
        assertEquals("saved",save(service,info))
        assertEquals(old,File(root,info["name"] as String).readText())
        assertEquals(replacement,file.readText())
        assertEquals(old,source.readText())
    }

    @Test fun onlyExactPrivateNamesAndBoundedSingleLinkUtf8TextCanBeOpened() = runBlocking {
        fun privateFile() = File(temp.root,".douya-project-${recoveryToken()}")
        val unrelated = File(temp.root,"unrelated").apply { writeText("outside") }
        File(temp.root,".douya-project-" + "A".repeat(32)).writeText("ignored")
        File(temp.root,".douya-project-" + marker.dropLast(1)).writeText("ignored")
        File(temp.root,".douya-project-$marker.txt").writeText("ignored")
        File(root,source.name).writeText("ignored")
        privateFile().mkdir()
        privateFile().writeBytes(byteArrayOf(0xc1.toByte(),0x80.toByte()))
        privateFile().writeText("a\u0000b")
        privateFile().writeText("a\u202eb")
        privateFile().writeText("x".repeat(ProjectRules.LIMIT + 1))
        Files.createSymbolicLink(privateFile().toPath(),unrelated.toPath())
        // Android 通常阻止创建硬链接，Linux 宿主可实际覆盖该分支。
        try { Files.createLink(privateFile().toPath(),unrelated.toPath()) }
        catch (_: java.io.IOException) { }
        source.writeText("x".repeat(ProjectRules.LIMIT))
        val service = recovery()
        val row = items(service).single()
        assertEquals("unknown",row["kind"])
        assertEquals(ProjectRules.LIMIT,row["bytes"])
        assertEquals("changed",service.preview("../unrelated")["status"])
        assertEquals("changed",service.preview(marker)["status"])
        assertEquals("changed",service.save(marker)["status"])
        assertEquals(source.readText(),preview(service)["text"])
        Files.createSymbolicLink(receipt.toPath(),unrelated.toPath())
        assertTrue(items(service).isEmpty())
        assertEquals("outside",unrelated.readText())
    }

    @Test fun changedSourceProofOrDirectoryInvalidatesPreviewBeforeAndAfterConfirmation() = runBlocking {
        interrupted(true)
        val service = recovery()
        val id = items(service).single()["id"] as String
        val body = source.readBytes()
        assertTrue(source.renameTo(File(temp.root,"old-1")))
        source.writeBytes(body)
        assertEquals("changed",service.preview(id)["status"])
        assertEquals("unknown",items(service).single()["kind"])
        val approval = preview(service)
        source.writeText("替换 🌱\r\n")
        assertEquals("changed",save(service,approval))
        val before = preview(service)
        receipt.appendText("!")
        assertEquals("changed",save(service,before))
        val moved = preview(service)
        assertTrue(root.renameTo(File(temp.root,"detached")))
        assertTrue(root.mkdir())
        assertEquals("changed",save(service,moved))
        assertTrue(root.listFiles()!!.isEmpty())
        assertEquals(0,changes)
    }

    @Test fun movedProjectIsNotMistakenForAnotherProjectWithTheSameName() = runBlocking {
        interrupted(true)
        val service = recovery()
        val info = preview(service)
        val moved = File(root,"moved")
        assertTrue(project.renameTo(moved))
        assertTrue(project.mkdir())
        file.writeText("unrelated")
        assertEquals("changed",save(service,info))
        val row = items(service).single()
        assertEquals("unknown",row["kind"])
        assertFalse(row.containsKey("path"))
        assertFalse(row.containsKey("project"))
        assertEquals("saved",save(service,preview(service)))
        assertEquals("unrelated",file.readText())
        assertEquals(replacement,File(moved,file.name).readText())
        assertEquals(old,source.readText())
    }

    @Test fun preexistingDestinationAndLinksAreNeverReplacedOrRemoved() = runBlocking {
        interrupted(true)
        val service = recovery()
        val info = preview(service)
        val occupied = File(root,info["name"] as String).apply { writeText("other") }
        assertEquals("changed",save(service,info))
        assertEquals("other",occupied.readText())
        val redirected = preview(service)
        val link = File(root,redirected["name"] as String)
        Files.createSymbolicLink(link.toPath(),occupied.toPath())
        assertEquals("changed",save(service,redirected))
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("other",occupied.readText())
        assertEquals(old,source.readText())
        assertEquals(replacement,file.readText())
        assertEquals(0,changes)
    }

    @Test fun everyDenialConsumesTicketAndQuiescenceIsRechecked() = runBlocking {
        interrupted(true)
        val service = recovery()
        suspend fun deny(expected: String, act: () -> Unit) {
            val info = preview(service)
            act()
            assertEquals(expected,save(service,info))
            local = true
            activity = WorkspaceActivity()
            untracked = false
            reserve = { true }
            assertEquals("changed",save(service,info))
        }
        deny("changed") { local = false }
        deny("changed") { generation.value++ }
        deny("changed") { selected = Area() }
        deny("busy") { activity = WorkspaceActivity(clients = true) }
        deny("busy") { reserve = { activity = WorkspaceActivity(service = true); true } }
        deny("busy") { activity = WorkspaceActivity(stopped = true) }
        deny("untracked_children") { untracked = true }
        deny("insufficient_storage") { reserve = { false } }
        val busy = preview(service)
        lock.withLock { assertEquals("busy",save(service,busy)) }
        assertEquals("changed",save(service,busy))
        val id = items(service).single()["id"] as String
        val invalid = service.preview(id)
        assertEquals("changed",service.preview("")["status"])
        assertEquals("changed",save(service,invalid))
        service.dismiss()
        assertEquals("changed",service.preview(id)["status"])
        val first = preview(service)
        val next = preview(service)
        assertEquals("changed",save(service,first))
        assertEquals("saved",save(service,next))
        assertEquals(1,changes)
        assertEquals(replacement,file.readText())
        assertEquals(old,source.readText())
    }

    @Test fun interruptingSpaceCheckOrDismissingCannotLeaveReusableApproval() = runBlocking {
        interrupted(false)
        val service = recovery()
        for (cancel in listOf(false,true)) {
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            reserve = { entered.complete(Unit); resume.await(); true }
            val info = preview(service)
            val task = async { save(service,info) }
            withTimeout(3000) { entered.await() }
            if (cancel) task.cancelAndJoin() else {
                service.dismiss()
                resume.complete(Unit)
                assertEquals("changed",task.await())
            }
            assertFalse(lock.isLocked)
            assertEquals("changed",save(service,info))
        }
        assertEquals(0,changes)
        assertEquals(old,file.readText())
    }

    @Test fun onlyOneConcurrentSaveCanWinAndARefreshErrorIsNeverRetried() = runBlocking {
        interrupted(true)
        val service = recovery()
        val info = preview(service)
        refreshError = true
        val first = async { save(service,info) }
        val second = async { save(service,info) }
        assertEquals(setOf("uncertain","changed"),setOf(first.await(),second.await()))
        assertEquals("changed",save(service,info))
        assertEquals(1,changes)
        assertEquals(old,File(root,info["name"] as String).readText())
        assertEquals(replacement,file.readText())
        assertEquals(old,source.readText())
        assertTrue(receipt.isFile)
    }

    @Test fun listIsBoundedAndALaterListingInvalidatesOldIdentifiers() = runBlocking {
        repeat(65) { File(temp.root,".douya-project-${recoveryToken()}").writeText("x") }
        val service = recovery()
        val rows = items(service)
        assertEquals(64,rows.size)
        assertEquals(true,service.list()["truncated"])
        assertEquals("changed",service.preview(rows.first()["id"] as String)["status"])
        assertEquals(65,temp.root.listFiles()!!.count { it.name.startsWith(".douya-project-") })
    }
}
