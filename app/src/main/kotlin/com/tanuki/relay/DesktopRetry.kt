package com.tanuki.relay

/**
 * 仅在当前电脑页内存留存。用户点重新连接时登记一次，配对、会话和投递记录都没变才可恢复。
 * 即使重连失败也不自动重复申请，不持久化文字，更不会提交给电脑。
 */
internal class DesktopRetry {
    private var owner: DesktopAgentBookmark? = null
    private var draft: String? = null
    private var requested = false
    private var candidate: String? = null

    fun request(previous: DesktopAgentBookmark, value: String?, beforeSend: DesktopAgentBookmark? = null) {
        pairRequire(value == null || value.length <= 65536, "草稿过长，请先复制需要的文字")
        owner = previous
        draft = value?.takeIf { it.isNotEmpty() }
        // 只有本次发送确实新登记了一个消息号，才允许按它核销未编辑的草稿。
        candidate = previous.submissions.lastOrNull()?.takeIf {
            beforeSend != null && previous.sameOwner(beforeSend) &&
                previous.submissions.dropLast(1) == beforeSend.submissions
        }
        requested = true
    }

    private fun matches(next: DesktopAgentBookmark?): Boolean {
        val old = owner ?: return false
        if (next == null || !next.sameOwner(old) || next.submissions != old.submissions) {
            clear()
            return false
        }
        return true
    }

    fun consumeRequest(previous: DesktopAgentBookmark?): Boolean {
        if (!requested || !matches(previous)) return false
        requested = false
        return true
    }

    fun restored(previous: DesktopAgentBookmark?, confirmed: Pair<String,String>? = null): String? {
        if (requested || !matches(previous)) return null
        val delivered = confirmed != null && candidate == confirmed.first && draft == confirmed.second
        val result = if (delivered) null else draft
        clear()
        return result
    }

    fun clear() {
        owner = null
        candidate = null
        draft = null
        requested = false
    }
}
