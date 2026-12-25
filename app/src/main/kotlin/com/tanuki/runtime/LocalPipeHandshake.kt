package com.tanuki.runtime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 只消费 SupervisorProtocol 校验过的控制帧。普通进程等监护者，特权进程还要等普通用户客体。
 * 握手与标准输出分离，ready 后紧跟的协议数据由调用方完整读取。结束或超时后不再接受迟到的帧。
 */
internal class LocalPipeHandshake(private val privileged: Boolean) {
    private val owner = CountDownLatch(1)
    private val done = CountDownLatch(1)
    private var accepted = false

    @Synchronized fun observe(frame: SupervisorFrame?) {
        if (done.count == 0L) return
        if (owner.count != 0L) {
            if (frame !is SupervisorFrame.Owner) return end()
            owner.countDown()
            if (privileged) return
            accepted = true
        } else {
            accepted = frame is SupervisorFrame.Ready
        }
        done.countDown()
    }

    @Synchronized fun end() {
        owner.countDown()
        done.countDown()
    }

    /** 在 IO 调度器内可中断地等待，不持有环境锁。仅已核验监护者的待授权状态可被超时撤销。 */
    fun await(identified: () -> Boolean, pendingTimeout: () -> Unit, ownerMs: Long = 3000, guestMs: Long = 12000) {
        try {
            val answered = owner.await(ownerMs, TimeUnit.MILLISECONDS) && done.await(guestMs, TimeUnit.MILLISECONDS)
            if (!answered) {
                end()
                if (privileged) pendingTimeout()
            }
            if (!answered || !accepted || !identified()) {
                if (privileged) throw LaunchSelectionRequired()
                error("无法确认本机 Agent 进程身份")
            }
        } finally { end() }
    }
}
