package com.tanuki.relay

import java.util.concurrent.atomic.AtomicReference

/** 名称或地址可以重复。只有原公钥一致时才允许进入更新地址流程。 */
internal sealed interface DesktopPairReview {
    data object NewComputer : DesktopPairReview
    data object DifferentComputer : DesktopPairReview
}

/**
 * DSH Go docs/design/desktop.md 的地址变更规则：新地址只是线索，原设备身份握手后才可采用。
 * 网关 v1 链接不含签发时间。这里仅限制本机核对窗口，不将口令有效期当成已有授权。
 */
internal class DesktopAddressReview(
    val original: DesktopEntry,
    val target: DesktopEntry,
    private val opened: Long,
    private val elapsed: () -> Long,
    private val verify: suspend (DesktopAddressReview) -> DesktopEntry
) : DesktopPairReview {
    private val consent = DesktopPairConsent()

    suspend fun confirm(): DesktopEntry = consent.once {
        checkCurrent()
        verify(this)
    }

    fun cancel(): Boolean = consent.cancel()

    internal fun checkCurrent() {
        consent.checkCurrent()
        pairRequire(elapsed() - opened in 0L until 300_000L,"本次核对已过期，请重新扫码")
    }

    internal fun beginCommit() {
        checkCurrent()
        consent.beginCommit()
    }
}

/** 首次配对和地址变更共用一次性确认。写入临时文件之后、替换前才提交。 */
internal class DesktopPairConsent {
    private enum class State { READY, CHECKING, COMMITTING, CLOSED }
    private val state = AtomicReference(State.READY)

    suspend fun <T> once(block: suspend () -> T): T {
        pairRequire(state.compareAndSet(State.READY,State.CHECKING),"本次核对已结束，请重新扫码")
        return try {
            checkCurrent()
            block()
        } finally {
            state.set(State.CLOSED)
        }
    }

    /** 取消与最后一次原子替换只能有一方成功，不能先告知取消再保存本机配对。 */
    fun cancel(): Boolean {
        while (true) {
            when (val current = state.get()) {
                State.COMMITTING -> return false
                State.CLOSED -> return true
                else -> if (state.compareAndSet(current,State.CLOSED)) return true
            }
        }
    }

    internal fun checkCurrent() {
        pairRequire(state.get() == State.CHECKING,"已取消配对确认")
    }

    internal fun beginCommit() {
        checkCurrent()
        pairRequire(state.compareAndSet(State.CHECKING,State.COMMITTING),"已取消配对确认")
    }
}
