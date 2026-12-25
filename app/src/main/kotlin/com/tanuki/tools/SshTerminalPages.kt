package com.tanuki.tools

import com.tanuki.runtime.SshPty
import kotlinx.coroutines.CoroutineScope

internal class SshTerminalUnavailable : Exception()

/** 每个页面有独立的标签、历史和输入队列。绑定表只在主线程使用，后台写入只检查只读身份。 */
internal class SshTerminalPages(
    private val scope: CoroutineScope,
    private val owner: (String) -> Int?,
    private val open: suspend (Int, Int, Int, () -> Boolean) -> SshPty,
    private val onEnd: (Page, Boolean) -> Unit
) {
    inner class Page(val id: String, val sshScope: String, private val connectionId: Int) {
        @Volatile private var closed = false
        fun current() = !closed && owner(sshScope) == connectionId
        val tabs = LocalTerminals(scope, ::current) { cols, rows -> open(connectionId, cols, rows, ::current) }

        fun event(ticket: String, frame: Map<String, Any?>): Map<String, Any?>? =
            if (current()) frame + identity(ticket) else null

        // 断线后仅允许一次无内容的失效通知。绝不向其他页面转发快照、按键或错误原文。
        fun disconnected(ticket: String) = identity(ticket) + ("type" to "disconnected")

        private fun identity(ticket: String) =
            mapOf("attachment" to ticket, "page" to id, "sshScope" to sshScope)

        fun close(lost: Boolean) {
            if (closed) return
            closed = true
            try { onEnd(this, lost) } finally { tabs.closeAll() }
        }
    }

    private val pages = mutableMapOf<String, Page>()

    // 提前判定调用归属，拒绝跨模式参数。未经授权的请求不会触发手机环境或 DSH 的任何操作。
    fun requestScope(id: String, session: String, sshScope: String?, local: Boolean, otherPage: Boolean): String? {
        if (session != "ssh" && sshScope == null && id !in pages) return null
        if (session != "ssh" || sshScope.isNullOrBlank() || local || otherPage) throw SshTerminalUnavailable()
        return sshScope
    }

    fun bind(id: String, sshScope: String, register: Boolean): Page {
        if (sshScope.isBlank() || sshScope.length > 96) throw SshTerminalUnavailable()
        val previous = pages[id]
        if (previous != null) {
            if (previous.sshScope != sshScope || !previous.current()) throw SshTerminalUnavailable()
            return previous
        }
        if (!register) throw SshTerminalUnavailable()
        val connection = owner(sshScope) ?: throw SshTerminalUnavailable()
        return Page(id, sshScope, connection).also { pages[id] = it }
    }

    fun dispose(id: String, sshScope: String) {
        val page = pages[id] ?: return
        if (page.sshScope != sshScope) throw SshTerminalUnavailable()
        pages.remove(id)
        page.close(false)
    }

    fun prune() {
        pages.values.filterNot { it.current() }.forEach {
            pages.remove(it.id)
            it.close(true)
        }
    }

    fun close() {
        val all = pages.values.toList()
        pages.clear()
        all.forEach { it.close(false) }
    }
}
