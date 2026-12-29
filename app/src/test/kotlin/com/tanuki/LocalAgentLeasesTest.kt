package com.tanuki

import com.tanuki.runtime.LaunchSelectionRequired
import com.tanuki.runtime.LocalAgentChild
import com.tanuki.runtime.LocalAgentLeases
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test

class LocalAgentLeasesTest {
    private class FakeProcess : Process() {
        private val alive = AtomicBoolean(true)
        val stops = AtomicInteger()
        private val source = ByteArrayInputStream(byteArrayOf(1, 2, 3))
        private val target = ByteArrayOutputStream()
        override fun getInputStream() = source
        override fun getOutputStream() = target
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun isAlive() = alive.get()
        override fun exitValue() = if (isAlive) throw IllegalThreadStateException() else 0
        override fun waitFor() = exitValue()
        override fun destroy() { alive.set(false) }
        fun child(
            beforeStop: suspend () -> Unit = {},
            identify: () -> Unit = {}
        ) = LocalAgentChild(this, {
            stops.incrementAndGet()
            beforeStop()
            destroy()
        }, identify)
    }

    private class Fixture {
        val mutation = Mutex()
        val runtime = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val failures = AtomicInteger()
        val registry = LocalAgentLeases(mutation, runtime) { failures.incrementAndGet() }

        suspend fun awaitCount(expected: Int) {
            withTimeout(5000) {
                while (registry.count != expected) delay(10)
            }
        }
    }

    @Test fun aChatStartsDuringTheHealthCheckWhileMaintenanceRemainsExclusive() = runBlocking {
        val f = Fixture()
        val allowCheck = CompletableDeferred<Unit>()
        val releaseCheck = CompletableDeferred<Unit>()
        val process = FakeProcess()
        val helper = FakeProcess()
        val launch = launch(start = CoroutineStart.UNDISPATCHED) {
            f.registry.prepareService {
                allowCheck.await()
                f.registry.awaitServiceHealth { releaseCheck.await() }
            }
        }
        val admin = async { f.registry.open({}) { helper.child() } }
        val agent = async {
            f.registry.open(admit = { check(f.mutation.isLocked) }, independent = true) { process.child() }
        }
        try {
            withTimeout(4_000) { while (f.registry.requestGeneration != 2L) yield() }
            assertEquals(0, f.registry.count)
            allowCheck.complete(Unit)
            val pipe = withTimeout(4_000) { agent.await() }
            assertTrue(launch.isActive)
            assertTrue(admin.isActive)
            assertEquals(1, f.registry.count)
            releaseCheck.complete(Unit)
            launch.join()
            withTimeout(4_000) { admin.await() }.close()
            pipe.close()
            f.awaitCount(0)
        } finally {
            launch.cancelAndJoin()
            f.runtime.cancel()
        }
    }

    @Test fun failedServicePreparationRechecksTheQueuedClientWithoutResending() = runBlocking {
        val f = Fixture()
        val finish = CompletableDeferred<Unit>()
        val prepare = launch(start = CoroutineStart.UNDISPATCHED) {
            check(runCatching { f.registry.prepareService { finish.await(); error("此助手未安装") } }.isFailure)
        }
        val process = FakeProcess()
        val attempts = AtomicInteger()
        val request = async {
            f.registry.open(admit = { check(f.mutation.isLocked) }, independent = true) {
                attempts.incrementAndGet()
                process.child()
            }
        }
        val cancelled = launch {
            f.registry.open(admit = { error("请求已取消") }, independent = true) { error("不应启动") }
        }
        try {
            withTimeout(4_000) { while (f.registry.requestGeneration != 2L) yield() }
            cancelled.cancelAndJoin()
            finish.complete(Unit)
            prepare.join()
            withTimeout(4_000) { request.await() }.close()
            assertEquals(1, attempts.get())
            f.awaitCount(0)
        } finally {
            prepare.cancelAndJoin()
            f.runtime.cancel()
        }
    }

    @Test fun serviceFailureDrainsRegistrationAndRejectsAStaleWorkspace() = runBlocking {
        val f = Fixture()
        val checking = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fail = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            f.registry.prepareService {
                runCatching { f.registry.awaitServiceHealth { fail.await(); error("服务启动失败") } }
            }
        }
        val request = async {
            runCatching {
                f.registry.open(admit = {
                    checking.complete(Unit)
                    release.await()
                    throw LaunchSelectionRequired()
                }, independent = true) { error("过期的工作区不能创建进程") }
            }.exceptionOrNull()
        }
        try {
            withTimeout(4_000) { checking.await() }
            fail.complete(Unit)
            yield()
            assertTrue(job.isActive)
            assertTrue(f.mutation.isLocked)
            release.complete(Unit)
            assertTrue(request.await() is LaunchSelectionRequired)
            job.join()
            assertFalse(f.mutation.isLocked)
            assertEquals(0, f.registry.count)
        } finally {
            release.complete(Unit)
            job.cancelAndJoin()
            f.runtime.cancel()
        }
    }

    @Test fun leasesDoNotHoldEnvironmentLockAndOnlyReleaseAfterExit() = runBlocking {
        val f = Fixture()
        val one = FakeProcess()
        val two = FakeProcess()
        val finish = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val a = f.registry.open({}) { one.child(beforeStop = { entered.complete(Unit); finish.await() }) }
        val b = f.registry.open({}) { two.child() }
        try {
            assertEquals(2, f.registry.count)
            assertSame(one.inputStream, a.input)
            assertSame(one.outputStream, a.output)
            a.close()
            a.close()
            withTimeout(3000) { entered.await() }
            assertTrue("停止中的 CLI 不应阻塞 DSH 取得运行锁", f.mutation.tryLock())
            try {
                assertEquals(2, f.registry.count)
                assertThrows(IllegalStateException::class.java) { f.registry.requireIdle() }
            } finally { f.mutation.unlock() }
            finish.complete(Unit)
            f.awaitCount(1)
            assertEquals(1, one.stops.get())
            assertTrue(two.isAlive)
            assertThrows(IllegalStateException::class.java) { f.registry.requireIdle() }
        } finally {
            finish.complete(Unit)
            a.close()
            b.close()
            f.runtime.cancel()
        }
        f.awaitCount(0)
        f.registry.requireIdle()
    }

    @Test fun admissionRechecksAfterMutationBeforeSpawning() = runBlocking {
        val f = Fixture()
        val installed = AtomicBoolean(true)
        val spawned = AtomicBoolean()
        f.mutation.lock()
        val request = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                f.registry.open({
                    check(f.mutation.isLocked)
                    check(installed.get())
                }) {
                    spawned.set(true)
                    FakeProcess().child()
                }
            }
        }
        installed.set(false)
        f.mutation.unlock()
        assertTrue(request.await().isFailure)
        assertFalse(spawned.get())
        assertEquals(0, f.registry.count)
        f.runtime.cancel()
    }

    @Test fun failedSpawnAndIdentityFailureReleaseExactlyOneLease() = runBlocking {
        val f = Fixture()
        assertTrue(runCatching { f.registry.open({}) { error("未能创建") } }.isFailure)
        assertEquals(0, f.registry.count)
        val process = FakeProcess()
        assertTrue(runCatching { f.registry.open({}) { process.child { error("身份不符") } } }.isFailure)
        f.awaitCount(0)
        assertEquals(1, process.stops.get())
        assertFalse(process.isAlive)
        f.runtime.cancel()
    }

    @Test fun cancellationDuringHandshakeStillStopsGuestAndNoMutationCanSlipIn() = runBlocking {
        val f = Fixture()
        val process = FakeProcess()
        val entered = CompletableDeferred<Unit>()
        val proceed = CountDownLatch(1)
        val request = launch {
            f.registry.open({}) {
                process.child {
                    entered.complete(Unit)
                    check(proceed.await(3, TimeUnit.SECONDS))
                }
            }
        }
        withTimeout(2000) { entered.await() }
        f.mutation.withLock {
            assertEquals(1, f.registry.count)
            assertThrows(IllegalStateException::class.java) { f.registry.requireIdle() }
        }
        request.cancel()
        proceed.countDown()
        request.join()
        f.awaitCount(0)
        assertEquals(1, process.stops.get())
        f.runtime.cancel()
    }

    @Test fun cancellingWaitingOwnerDoesNotNeedASecondLineToReap() = runBlocking {
        val f = Fixture()
        val process = FakeProcess()
        val entered = CompletableDeferred<Unit>()
        val never = CountDownLatch(1)
        val request = launch {
            f.registry.open({}) {
                process.child {
                    entered.complete(Unit)
                    check(never.await(12, TimeUnit.SECONDS))
                }
            }
        }
        try {
            withTimeout(2000) { entered.await() }
            withTimeout(2000) { request.cancelAndJoin() }
            f.awaitCount(0)
            assertEquals(1,process.stops.get())
            assertFalse(process.isAlive)
        } finally {
            never.countDown()
            f.runtime.cancel()
        }
    }

    @Test fun naturalExitReleasesEvenBeforeProtocolReaderCloses() = runBlocking {
        val f = Fixture()
        val process = FakeProcess()
        val pipe = f.registry.open({}) { process.child() }
        process.destroy()
        f.awaitCount(0)
        assertArrayEquals(byteArrayOf(1, 2, 3), pipe.input.readBytes())
        pipe.close()
        assertEquals(0, process.stops.get())
        assertEquals(0, f.registry.count)
        f.runtime.cancel()
    }

    @Test fun runtimeShutdownStillReapsEveryOwnedProcess() = runBlocking {
        val f = Fixture()
        val children = List(3) { FakeProcess() }
        val pipes = children.map { process -> f.registry.open({}) { process.child() } }
        assertEquals(children.size, f.registry.count)
        f.runtime.cancel()
        f.awaitCount(0)
        pipes.forEach { it.close() }
        for (process in children) {
            assertFalse(process.isAlive)
            assertEquals(1, process.stops.get())
        }
    }

    @Test fun stopFailureRetainsLeaseUntilRetrySucceeds() = runBlocking {
        val f = Fixture()
        val process = FakeProcess()
        val pipe = f.registry.open({}) {
            process.child(beforeStop = { if (process.stops.get() == 1) error("合成停止失败") })
        }
        pipe.close()
        withTimeout(2000) { while (f.failures.get() == 0) delay(10) }
        assertTrue(process.isAlive)
        assertThrows(IllegalStateException::class.java) { f.registry.requireIdle() }
        f.awaitCount(0)
        assertEquals(2, process.stops.get())
        assertEquals(1, f.failures.get())
        f.runtime.cancel()
    }
}
