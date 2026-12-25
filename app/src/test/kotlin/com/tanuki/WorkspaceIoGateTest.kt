package com.tanuki

import com.tanuki.storage.WorkspaceIoGate
import com.tanuki.runtime.EnvironmentState
import com.tanuki.runtime.ServiceState
import com.tanuki.runtime.Snapshot
import com.tanuki.storage.environmentBlocksFileWrites
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test

class WorkspaceIoGateTest {
    @Test fun `空闲写入持锁不自拒绝且常驻服务不是安装状态`() = runBlocking {
        val idle = Snapshot(environment = EnvironmentState.READY)
        val running = idle.copy(service = ServiceState.RUNNING)
        assertFalse(environmentBlocksFileWrites(running, false))
        assertTrue(environmentBlocksFileWrites(idle, true))
        assertTrue(environmentBlocksFileWrites(idle.copy(operation = "component-node"), false))
        val mutation = Mutex()
        val gate = WorkspaceIoGate(mutation) { check(!environmentBlocksFileWrites(idle, false)) }
        gate.withAccess(true) { assertTrue(mutation.isLocked) }
        assertFalse(mutation.isLocked)
    }

    @Test fun `安装占用事务时读取列表与预览无需等安装结束`() = runBlocking {
        val mutation = Mutex(locked = true)
        val gate = WorkspaceIoGate(mutation) { error("只读浏览不应执行写入检查") }
        try {
            assertEquals(listOf("项目"), withTimeout(2_000) { gate.withAccess(false) { listOf("项目") } })
            assertEquals("预览内容", withTimeout(2_000) { gate.withAccess(false) { "预览内容" } })
        } finally { mutation.unlock() }
    }

    @Test fun `安装时写入立即给出原因而不挂起整页`() = runBlocking {
        val mutation = Mutex(locked = true)
        val reason = "环境操作进行中，请稍后写入"
        val gate = WorkspaceIoGate(mutation) { error(reason) }
        var written = false
        try {
            val error = runCatching { withTimeout(2_000) { gate.withAccess(true) { written = true } } }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertEquals(reason, error?.message)
            assertFalse(written)
        } finally { mutation.unlock() }
    }

    @Test fun `等待写入锁时新启动本机进程只阻止修改不阻止预览`() = runBlocking {
        supervisorScope {
            val mutation = Mutex(locked = true)
            var localClients = false
            var writes = 0
            var checks = 0
            val gate = WorkspaceIoGate(mutation) {
                checks++
                check(!localClients) { com.tanuki.ui.FileAccessPresentation.writeNotice(false, true) }
            }
            val queued = async(start = CoroutineStart.UNDISPATCHED) { gate.withAccess(true) { writes++ } }
            localClients = true
            assertEquals("项目", withTimeout(2000) { gate.withAccess(false) { "项目" } })
            assertEquals(1, checks)
            mutation.unlock()
            val blocked = runCatching { queued.await() }.exceptionOrNull()
            assertTrue(blocked is IllegalStateException)
            assertTrue(blocked?.message?.contains("终端") == true)
            assertFalse(blocked?.message?.contains("DSH") == true)
            assertEquals(2, checks)
            assertEquals(0, writes)
            assertEquals("预览", gate.withAccess(false) { "预览" })
            localClients = false
            gate.withAccess(true) { writes++ }
            assertEquals(1, writes)
        }
    }

    @Test fun `读取占用文件锁时也要复核写入准入`() = runBlocking {
        supervisorScope {
            val mutation = Mutex()
            var occupied = false
            var committed = false
            val gate = WorkspaceIoGate(mutation) { check(!occupied) }
            val release = CompletableDeferred<Unit>()
            val read = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.withAccess(false) { release.await() }
            }
            val write = async(start = CoroutineStart.UNDISPATCHED) {
                gate.withAccess(true) { committed = true }
            }
            occupied = true
            release.complete(Unit)
            read.join()
            assertTrue(runCatching { write.await() }.exceptionOrNull() is IllegalStateException)
            assertFalse(committed)
            assertFalse(mutation.isLocked)
        }
    }

    @Test fun `等待写入锁期间新开始的安装仍会阻止落盘`() = runBlocking {
        supervisorScope {
            val mutation = Mutex(locked = true)
            var installing = false
            var written = false
            val gate = WorkspaceIoGate(mutation) { check(!installing) { "请等待安装完成" } }
            val write = async(start = CoroutineStart.UNDISPATCHED) { gate.withAccess(true) { written = true } }
            installing = true
            mutation.unlock()
            assertTrue(runCatching { write.await() }.exceptionOrNull() is IllegalStateException)
            assertFalse(written)
        }
    }
}
