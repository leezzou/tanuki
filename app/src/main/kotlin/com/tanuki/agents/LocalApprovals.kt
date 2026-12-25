package com.tanuki.agents

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** 仅接受当前会话、这一次请求的回应。详情只发到本机对应会话，不进入历史或诊断。 */
internal class LocalApprovals(private val deadlineMs: Long = 45_000L) {
    private class Pending(val id: String, val answer: CompletableDeferred<Boolean>)
    private val entries = mutableMapOf<String,Pending>()
    private val cards = MutableStateFlow<Map<String, Map<String,Any>>>(emptyMap())
    val state = cards.asStateFlow()

    suspend fun ask(thread: String, title: String, target: String, detail: String,
                    active: () -> Boolean): Boolean {
        if (!active()) return false
        val pending = Pending(UUID.randomUUID().toString(),CompletableDeferred())
        synchronized(this) {
            if (entries.containsKey(thread) || !active()) return false
            entries[thread] = pending
            val card = mapOf("request" to pending.id, "title" to title, "target" to target, "detail" to detail)
            cards.update { it + (thread to card) }
        }
        return try {
            withTimeoutOrNull(deadlineMs) {
                while (active() && !pending.answer.isCompleted) {
                    withTimeoutOrNull(120L) { pending.answer.await() }
                }
                active() && pending.answer.isCompleted && pending.answer.await()
            } == true
        } finally {
            synchronized(this) {
                if (entries[thread] === pending) {
                    entries.remove(thread)
                    cards.update { it - thread }
                }
            }
        }
    }

    @Synchronized fun decide(thread: String, request: String, allow: Boolean): Boolean {
        val pending = entries[thread] ?: return false
        if (pending.id != request) return false
        return pending.answer.complete(allow)
    }
}

internal data class SelectedProject(val revision: Long, val name: String?)

/** 选择只维持到应用进程退出。关闭后再选同名项目也会让旧请求失效。 */
internal class ProjectSelections {
    private val grants = mutableMapOf<String, SelectedProject>()
    @Synchronized fun current(id: String) = grants[id] ?: SelectedProject(0,null)
    @Synchronized fun grant(id: String, revision: Long, name: String?) {
        check(current(id).revision == revision)
        grants[id] = SelectedProject(Math.addExact(revision,1), name)
    }
}
