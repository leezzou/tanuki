package com.tanuki

import com.tanuki.browser.BrowserStartup
import com.tanuki.browser.awaitBrowserAction
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BrowserStartupTest {
    private class Controller(val library: String, var closed: Boolean = false)
    private class Load {
        val reading = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val count = AtomicInteger()
        val caller = Thread.currentThread()
        var created = 0
        val startup = BrowserStartup(
            load = {
                assertNotSame(caller, Thread.currentThread())
                count.incrementAndGet()
                reading.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                "existing"
            },
            create = { data ->
                assertSame(caller, Thread.currentThread())
                created++
                Controller(data)
            },
            closed = { it.closed }
        )
    }

    @Test fun passiveWindowOnlyObservesSuccessfulAcquisitions() = runBlocking {
        withTimeout(10_000) {
            val f = Load()
            val window = async(start = CoroutineStart.UNDISPATCHED) { f.startup.available.filterNotNull().first() }
            assertEquals(0, f.count.get())
            assertNull(f.startup.acquire { false })
            val tool = async { f.startup.acquire { true } }
            f.reading.await()
            assertFalse(window.isCompleted)
            f.release.countDown()
            val original = requireNotNull(tool.await())
            assertSame(original, window.await())
            assertSame(original, f.startup.available.value)
            original.closed = true
            val next = requireNotNull(f.startup.acquire { true })
            assertNotSame(original, next)
            assertSame(next, f.startup.available.value)
            assertEquals(2, f.count.get())
        }
    }

    @Test fun concurrentColdStartDoesNotPublishEmptyLibraryOrDuplicateController() = runBlocking {
        withTimeout(10_000) {
            val f = Load()
            val first = async { f.startup.acquire { true } }
            f.reading.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) { f.startup.acquire { true } }
            assertNull(f.startup.current)
            assertEquals(0, f.created)
            f.release.countDown()
            val browser = requireNotNull(first.await())
            assertSame(browser, second.await())
            assertSame(browser, f.startup.current)
            assertEquals("existing", browser.library)
            assertEquals(1, f.count.get())
            assertEquals(1, f.created)
            assertNull(f.startup.acquire { false })
            browser.closed = true
            assertNotSame(browser, f.startup.acquire { true })
            assertEquals(2, f.created)
        }
    }

    @Test fun rotationDuringReadDoesNotPublishFromDestroyedActivity() = runBlocking {
        withTimeout(10_000) {
            val f = Load()
            val old = launch { f.startup.acquire { true } }
            f.reading.await()
            old.cancel()
            val fresh = async { f.startup.acquire { true } }
            f.release.countDown()
            old.join()
            assertSame(requireNotNull(fresh.await()), f.startup.current)
            assertEquals(1, f.created)
        }
    }

    @Test fun revokedToolCannotPublishAfterReading() = runBlocking {
        withTimeout(10_000) {
            val f = Load()
            var authorized = true
            val task = async { f.startup.acquire { authorized } }
            f.reading.await()
            authorized = false
            f.release.countDown()
            assertNull(task.await())
            assertNull(f.startup.current)
            assertEquals(0, f.created)
            assertNotNull(f.startup.acquire { true })
        }
    }

    @Test fun failedStartAllowsRetry() = runBlocking {
        var failed = false
        val startup = BrowserStartup(
            load = { if (!failed) error("read") else "recovered" },
            create = { Controller(it) }, closed = { it.closed }
        )
        assertTrue(runCatching { startup.acquire { true } }.isFailure)
        assertNull(startup.current)
        failed = true
        assertEquals("recovered", startup.acquire { true }?.library)
    }

    @Test fun coldLinkWaitsAndRejectsChangedSessionHostOrDestroyedWindow() = runBlocking {
        withTimeout(10_000) {
            for (event in listOf("ready", "session", "host", "destroyed", "cancelled")) {
                val startup = Job()
                var current = true
                var generation = 0
                var opened = 0
                val link = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching {
                        startup.awaitBrowserAction({ generation }) { current }
                        opened++
                    }.isSuccess
                }
                assertEquals(0, opened)
                when (event) {
                    "session" -> generation += 2
                    "host" -> current = false
                    "destroyed" -> link.cancel()
                    "cancelled" -> startup.cancel()
                }
                startup.complete()
                if (event == "destroyed") link.join() else assertEquals(event == "ready", link.await())
                assertEquals(if (event == "ready") 1 else 0, opened)
            }
        }
    }
}
