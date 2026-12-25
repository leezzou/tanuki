package com.tanuki.runtime

internal sealed interface SupervisorFrame {
    data class Owner(val pid: Int) : SupervisorFrame
    data class Ready(val pid: Int) : SupervisorFrame
    data object Denied : SupervisorFrame
}

/**
 * supervisor 在 exec 前写入首行。管理客户端在把参数交给客体前写入第二行。
 * 只消费这两个位置，格式不符也立即失效，后续 Agent 输出不能重新建立控制通道。
 * 这里不授予进程控制权。快速拒绝时宿主 PID 可能已消失，发信号仍必须核对存活和出生时间。
 */
internal class SupervisorProtocol(private val parent: Int, private val uid: Int) {
    private enum class Stage { OWNER, STATUS, CLOSED }
    private var stage = Stage.OWNER

    /** 仅当真实 supervisor 已报到但仍在等第二行时，探测超时才结束本轮授权。 */
    fun abandonPendingRequest(): Boolean {
        if (stage != Stage.STATUS) return false
        stage = Stage.CLOSED
        return true
    }

    fun accept(line: String): SupervisorFrame? {
        val expected = stage
        stage = Stage.CLOSED
        if (expected == Stage.CLOSED || line.length > 255) return null
        if (expected == Stage.OWNER) {
            val fields = identity.matchEntire(line)?.groupValues ?: return null
            val pid = fields[1].toIntOrNull() ?: return null
            if (pid <= 1 || fields[2].toIntOrNull() != parent || fields[3].toIntOrNull() != uid ||
                fields[4].toIntOrNull() != uid || fields[5].toIntOrNull() == null || fields[6].toIntOrNull() != pid)
                return null
            stage = Stage.STATUS
            return SupervisorFrame.Owner(pid)
        }
        if (line == "DOUYA_ROOT_V1 denied" || line == "DOUYA_ROOT_V1 disconnect") return SupervisorFrame.Denied
        return ready.matchEntire(line)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 1 }?.let {
            SupervisorFrame.Ready(it)
        }
    }

    private companion object {
        val identity = Regex("""TANUKI_IDENTITY pid=([0-9]+) ppid=([0-9]+) uid=([0-9]+) euid=([0-9]+) gid=([0-9]+) pgid=([0-9]+)""")
        val ready = Regex("""DOUYA_ROOT_V1 ready ([0-9]+)""")
    }
}
