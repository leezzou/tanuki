package com.tanuki.chat

import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** 仅用户点按后暂停当前空闲连接。切换会话使在途审批失效，切回来也不能恢复。 */
internal class ProjectReviewGate {
    private val generation = AtomicLong()
    private val applying = AtomicBoolean()
    val busy get() = applying.get()

    private data class Preview(val thread: String, val draft: String, val token: String)
    private var preview: Preview? = null

    @Synchronized fun issue(thread: String, draft: String): String {
        check(!busy)
        val token = UUID.randomUUID().toString()
        preview = Preview(thread, draft, token)
        return token
    }

    @Synchronized fun matches(thread: String, draft: String, token: String?) =
        !token.isNullOrEmpty() && preview == Preview(thread, draft, token)

    @Synchronized fun invalidate() {
        preview = null
        generation.incrementAndGet()
    }

    suspend fun apply(
        pause: suspend () -> Boolean,
        write: suspend (() -> Boolean) -> String,
        restore: () -> Unit,
    ): String {
        if (!applying.compareAndSet(false,true)) return "project_busy"
        val issued = generation.get()
        try {
            if (!pause()) return "project_busy"
            if (issued != generation.get()) return "draft_expired"
            return write { issued == generation.get() }
        } finally {
            try {
                withContext(NonCancellable) { restore() }
            } finally {
                applying.set(false)
            }
        }
    }
}
