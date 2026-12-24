package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class AgentReconnectTest {
    @Test fun cancelledOwnerCannotClearOrPublishToReplacement() = runBlocking {
        val thread = AgentThread(AgentProgram.CODEX)
        val closing = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val previous = launch(start = CoroutineStart.UNDISPATCHED) {
            val owner = coroutineContext.job
            try { awaitCancellation() } finally {
                withContext(NonCancellable) {
                    closing.complete(Unit)
                    finish.await()
                    assertFalse(thread.finishConnection(owner, "旧连接失败"))
                }
            }
        }
        thread.job = previous
        previous.cancel()
        closing.await()
        assertFalse(previous.isActive)
        assertFalse(previous.isCompleted)
        val current = Job()
        thread.job = current
        thread.live = true
        thread.loading = false
        thread.running = true
        thread.stream.append("新回复")
        finish.complete(Unit)
        previous.join()
        assertTrue(thread.live && thread.running)
        assertEquals("新回复", thread.stream.toString())
        assertEquals("", thread.error)
        assertTrue(thread.finishConnection(current, null))
        assertFalse(thread.live || thread.running)
        assertTrue(thread.stream.isEmpty())
        assertTrue(thread.error.isNotBlank())
        current.complete()
        Unit
    }
}
