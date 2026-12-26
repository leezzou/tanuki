package com.tanuki.runtime

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

/** UI 只接收批次号。任务结束后解绑，即使显示文字和时间相同也不能取消下一次操作。 */
internal class OperationBatches {
    private val next = AtomicLong()
    private val jobs = ConcurrentHashMap<Long, Job>()

    fun register(job: Job): Long {
        val batch = next.incrementAndGet()
        jobs[batch] = job
        job.invokeOnCompletion { jobs.remove(batch) }
        return batch
    }

    /** 提交与取消只允许一方移除登记。即使界面仍显示备份阶段，也不能中断已开始的版本切换。 */
    fun beginCommit(expected: Long, owner: Job) {
        if (!jobs.remove(expected, owner)) throw CancellationException("本次操作已取消")
        owner.ensureActive()
    }

    fun cancel(expected: Long, current: Snapshot): Boolean {
        if (expected <= 0 || current.cancelBatch != expected) return false
        // 只取本次点击对应的协程。版本查询和环境操作可以同时进行，不能一并取消。
        val job = jobs.remove(expected) ?: return false
        if (!job.isActive) return false
        job.cancel()
        return true
    }
}

internal val Snapshot.cancelBatch: Long
    get() = when {
        !operationActive || service == ServiceState.STARTING || service == ServiceState.STOPPING ||
            update == UpdateState.SWITCHING || update == UpdateState.RESTORING -> 0L
        operation != null -> operationBatch
        versionActivity != null || update == UpdateState.CHECKING || update == UpdateState.STAGING ||
            update == UpdateState.TESTING || update == UpdateState.BACKUP -> updateBatch
        else -> 0L
    }
