package com.tanuki.chat

import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ActiveModelRequestsTest {
    @Test
    fun disconnectWhileWaitingForFirstTokenInterruptsTransportExactlyOnce() = runBlocking {
        withTimeout(5000) {
            val input = PipedInputStream()
            val peer = PipedOutputStream(input)
            val started = CompletableDeferred<Unit>()
            val stopped = CountDownLatch(1)
            val closes = AtomicInteger()
            val request = async(Dispatchers.IO) {
                runCatching {
                    ActiveModelRequests.watchPeer(input, peer::close) {
                        coroutineScope {
                            streamTransport {
                                closes.incrementAndGet()
                                stopped.countDown()
                            }.use {
                                started.complete(Unit)
                                check(stopped.await(3, TimeUnit.SECONDS))
                                ensureActive()
                            }
                        }
                    }
                }
            }
            started.await()
            peer.close()
            assertTrue(request.await().exceptionOrNull() is CancellationException)
            assertEquals(1, closes.get())
        }
    }

    @Test
    fun normalCompletionWakesMonitoringWithoutCancellingTheNextRequest() = runBlocking {
        withTimeout(5000) {
            repeat(8) {
                val input = PipedInputStream()
                val peer = PipedOutputStream(input)
                var closed = 0
                ActiveModelRequests.watchPeer(input, peer::close) {
                    coroutineScope {
                        streamTransport { closed++ }.use { ensureActive() }
                    }
                }
                assertEquals(1, closed)
                ensureActive()
            }
        }
    }
}
