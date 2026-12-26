package com.tanuki.browser

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 进程内只有一个库读取者。读取期间不发布空库，界面重建或工具取消时也不写回占位状态。
 * 创建及接管在调用方的主线程连续完成，只有元数据读取和解析切到 IO。
 */
internal class BrowserStartup<L, C : Any>(
    private val load: () -> L,
    private val create: (L) -> C,
    private val closed: (C) -> Boolean,
) {
    private val gate = Mutex()
    @Volatile var current: C? = null
        private set

    suspend fun acquire(valid: () -> Boolean): C? = gate.withLock {
        currentCoroutineContext().ensureActive()
        if (!valid()) return@withLock null
        current?.takeUnless(closed)?.let { return@withLock it }
        val library = withContext(Dispatchers.IO) { load() }
        currentCoroutineContext().ensureActive()
        if (!valid()) return@withLock null
        create(library).also { current = it }
    }
}

/** 等待期间不能把原会话的链接或悬浮窗请求带进新会话。 */
internal suspend fun Job.awaitBrowserAction(selection: () -> Int, current: () -> Boolean) {
    val generation = selection()
    check(current())
    join()
    currentCoroutineContext().ensureActive()
    check(!isCancelled && current() && selection() == generation)
}
