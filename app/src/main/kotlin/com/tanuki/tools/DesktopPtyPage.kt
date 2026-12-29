// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.tools

import com.tanuki.host.net.DesktopPty
import com.tanuki.host.net.HostFailure
import com.tanuki.host.net.PtyProtocol
import com.tanuki.host.net.PtySnapshot
import com.tanuki.host.net.hostCheck
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 页面身份固定在已配对电脑。切页或离开前台仅分离读写，关闭进程需要显式操作。
 * 由工具桥在主线程调用。网络请求通过 DesktopPty 发送，远端只接受当前代次。
 */
internal class DesktopPtyPage(
    private val scope: CoroutineScope, val id: String, val ticket: String,
    private val api: DesktopPty, private val visible: () -> Boolean,
    private val event: (Map<String,Any?>) -> Unit,
) {
    private val rows = mutableMapOf<String,PtySnapshot>()
    private var link: Link? = null
    private var closed = false
    private var operation = 0L
    private var creating = false
    private val closing = mutableSetOf<String>()
    private val writer = Mutex()
    private var queued = 0
    private var units = 0

    private inner class Link(
        val attachment: String, var current: PtySnapshot,
    ) {
        var reader: Job? = null
        val release = Channel<Long>(1)
        var sequence = 0L
        var waiting = 0L
        var writable = false
        var reading = false
        override fun toString() = "DesktopPtyLink"
        fun valid() = link === this && alive()
        fun publish(vararg fields: Pair<String,Any?>) {
            if (valid()) event(mapOf("attachment" to attachment,"desktopScope" to ticket,
                "page" to id,*fields))
        }
        fun snapshot(enabled: Boolean = false, screen: String = "") {
            writable = enabled
            publish("type" to "snapshot","screen" to screen,"info" to current.info(),"writable" to enabled)
        }
        fun status(enabled: Boolean) {
            writable = enabled
            publish("type" to "state","info" to current.info(),"writable" to enabled)
        }

        private suspend fun awaitApproval() {
            snapshot()
            withTimeout(125_000) {
                while (current.state == "pending" && valid()) {
                    delay(900)
                    hostCheck(valid(),"stale")
                    val found = api.list().singleOrNull { it.same(current) } ?: throw HostFailure("not_found")
                    hostCheck(valid() && found.epoch == current.epoch,"stale")
                    current = found
                    rows[found.id] = found
                }
            }
        }

        suspend fun watch() {
            try {
                if (current.state == "pending") awaitApproval()
                hostCheck(valid(),"stale")
                if (!current.readable) {
                    status(false)
                    fail(when (current.state) {
                        "denied" -> "电脑拒绝了这次终端申请"
                        "expired" -> "终端申请已过期，请重新申请"
                        "closed" -> "电脑终端已关闭"
                        else -> "电脑未能打开终端"
                    })
                    return
                }
                val attached = api.attach(current)
                if (!valid()) return
                current = attached
                rows[current.id] = attached
                reading = true
                snapshot(current.state == "running")
                var after = 0L
                while (valid()) {
                    val read = api.read(current,after)
                    if (!valid()) return
                    val fresh = read.snapshot
                    val prior = current
                    // 在途读取可能早于一次成功写入。输入序号由写回执推进，不能被旧读取覆盖。
                    hostCheck(fresh.ack <= current.ack + 1,"stale")
                    if (fresh.ack == current.ack) {
                        current = fresh
                        rows[fresh.id] = fresh
                    }
                    val terminalEnded = fresh.state != "running"
                    if (read.lost) snapshot(!terminalEnded,"\r\n[较早的终端输出已超出电脑缓存]\r\n")
                    if (read.text.isNotEmpty()) output(read.text)
                    if (!valid()) return
                    after = read.next
                    if (terminalEnded) {
                        current = fresh
                        rows[fresh.id] = fresh
                        status(false)
                        if (!read.more) break
                    } else if (current.cols != prior.cols || current.rows != prior.rows) status(true)
                }
            } catch (_: TimeoutCancellationException) {
                fail(if (waiting > 0) "终端显示等待超时，请重新连接查看输出"
                    else if (current.state == "pending") "电脑未在时限内批准，请刷新终端列表"
                    else "电脑连接超时，请刷新终端列表")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { fail(desktopPtyError(e)) }
        }

        private suspend fun output(text: String) {
            val key = ++sequence
            waiting = key
            publish("type" to "output","displaySequence" to key,"data" to text)
            withTimeout(30_000) { hostCheck(release.receive() == key) }
        }

        fun fail(reason: String) {
            if (link !== this) return
            writable = false
            publish("type" to "disconnected","message" to reason)
            detach()
        }
    }

    private fun alive() = !closed && scope.isActive && visible() && api.valid()
    private fun PtySnapshot.info(): Map<String,Any?> = mapOf(
        "id" to id,"state" to state,"title" to "终端 " + id.take(8),"cols" to cols,
        "rows" to rows,"cwd" to api.cwd,"exitCode" to null,
    )
    private fun checkPage() = hostCheck(alive(),"stale")
    private fun lookup(value: Any?) = rows[value as? String] ?: throw HostFailure("stale")
    private fun active(value: Any?) = link?.takeIf { it.attachment == value && it.valid() }
        ?: throw HostFailure("stale")
    private fun detach() {
        val old = link
        link = null
        operation++
        old?.reader?.cancel()
        old?.release?.cancel()
    }
    fun close() {
        closed = true
        detach()
        rows.clear()
    }
    fun suspendDisplay() { detach() }

    suspend fun handle(method: String, fields: Map<*,*>): Any? {
        if (method == "suspend") {
            if (link?.attachment == fields["attachment"]) detach()
            return null
        }
        if (method == "displayConsumed") {
            val key = (fields["displaySequence"] as? Number)?.toLong()
            val attached = link
            if (attached != null && attached.attachment == fields["attachment"] && key != null &&
                key > 0 && attached.waiting == key && attached.valid()) {
                attached.waiting = 0
                attached.release.trySend(key)
            }
            return null
        }
        checkPage()
        fun size(key: String) = fields[key] as? Int ?: throw HostFailure("invalid_request")
        when (method) {
            "terminals" -> {
                val stamp = ++operation
                val next = api.list()
                checkPage()
                hostCheck(stamp == operation,"stale")
                val active = link
                if (active != null && active.reading && next.none {
                    it.same(active.current) && it.epoch == active.current.epoch && it.readable
                }) active.fail("终端已关闭或在其他页面接管，请刷新列表")
                rows.clear()
                next.forEach { rows[it.id] = it }
                return next.filter { it.readable || it.state == "pending" }
                    .sortedBy { it.created }.map { it.info() }
            }
            "create" -> {
                hostCheck(!creating,"busy")
                creating = true
                try {
                    val stamp = ++operation
                    val row = api.create(size("cols"),size("rows"))
                    checkPage()
                    hostCheck(stamp == operation,"stale")
                    rows[row.id] = row
                    return row.info()
                } finally { creating = false }
            }
            "attach" -> {
                val row = lookup(fields["id"])
                val serial = fields["attachment"] as? String ?: throw HostFailure("invalid_request")
                hostCheck(serial.length in 1..160 && serial.startsWith("$id-") &&
                    row.id !in closing && (row.readable || row.state == "pending"),"stale")
                detach()
                val next = Link(serial,row)
                link = next
                next.reader = scope.launch { yield(); next.watch() }
            }
            "close" -> {
                val row = lookup(fields["id"])
                val current = active(fields["attachment"])
                val pending = fields["pending"] as? Boolean ?: throw HostFailure("invalid_request")
                hostCheck(current.current.same(row) && current.current.epoch == row.epoch,"stale")
                hostCheck(if (pending) row.state == "pending" && row.epoch == 0L && !current.reading
                    else row.readable && current.reading && row.epoch > 0L,"stale")
                hostCheck(closing.add(row.id),"busy")
                try {
                    if (link?.current?.id == row.id) detach()
                    operation++
                    api.close(row)
                    rows.remove(row.id)
                } finally { closing.remove(row.id) }
            }
            "write","resize" -> {
                val attached = active(fields["attachment"])
                // 待批时的迟到按键不进入队列，也不能终止仍等待电脑确认的申请。
                hostCheck(attached.writable && attached.current.state == "running","stale")
                val text = if (method == "write") fields["data"] as? String
                    ?: throw HostFailure("invalid_request") else null
                val delta = text?.length ?: 0
                hostCheck(queued < 96 && delta <= 262144 - units,"capacity")
                queued++
                units += delta
                try {
                    writer.withLock {
                        hostCheck(attached.valid() && attached.writable,"stale")
                        if (text == null) {
                            val cols = size("cols")
                            val rows = size("rows")
                            if (cols != attached.current.cols || rows != attached.current.rows)
                                mutate(attached) { api.resize(it,cols,rows) }
                        } else {
                            for (chunk in PtyProtocol.inputs(text)) {
                                mutate(attached) { api.write(it,chunk) }
                            }
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    // 网络可能已把这次键盘输入交给终端。丢弃队列，要求重新查看，禁止补发。
                    attached.fail("终端输入未确认，请重新连接并检查屏幕。未自动重发。")
                    throw e
                } finally {
                    queued--
                    units -= delta
                }
            }
            else -> throw HostFailure("invalid_request")
        }
        return null
    }

    private suspend fun mutate(owner: Link, update: suspend (PtySnapshot) -> PtySnapshot) {
        hostCheck(owner.valid() && owner.writable && owner.current.state == "running","stale")
        val previous = owner.current
        val next = update(previous)
        hostCheck(owner.valid() && owner.current.state == "running","stale")
        owner.current = next
        rows[next.id] = next
        if (next.state != previous.state || next.cols != previous.cols || next.rows != previous.rows) {
            owner.status(next.state == "running")
        }
    }
}

internal fun desktopPtyError(e: Exception) = when ((e as? HostFailure)?.code) {
    "stale","identity" -> "连接或终端已更换，请在原电脑刷新列表"
    "busy" -> "终端正在处理另一项操作，请稍后刷新"
    "capacity" -> "已达到电脑端输入或窗口限制，请先检查电脑上的终端"
    "not_found","conflict" -> "终端已结束或状态已改变，请刷新列表"
    "forbidden" -> "电脑已关闭终端权限，请在电脑上核对授权"
    "unavailable","unsupported" -> "请在电脑窗口启用终端并核对原生组件"
    "offline","cancelled" -> "电脑连接中断，恢复网络后请确认上次输入"
    else -> "未能完成终端操作，请在原电脑核对状态"
}
